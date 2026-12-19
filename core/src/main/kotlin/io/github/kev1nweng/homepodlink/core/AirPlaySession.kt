package io.github.kev1nweng.homepodlink.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.net.SocketFactory
import kotlin.concurrent.thread

private const val MAX_BODY = 16 * 1024 * 1024

/** 一条 TCP 连接，可在中途切换为 HAP 加密。 */
internal class Channel(socket: Socket) : Closeable {
    private val socket = socket.apply { tcpNoDelay = true }
    private val rawIn = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val rawOut = socket.getOutputStream()
    @Volatile private var hap: HapSession? = null
    val localAddress: String get() = socket.localAddress.hostAddress.orEmpty()
    var readTimeoutMs: Int by socket::soTimeout

    fun encrypt(keys: SecureKeys) { hap = HapSession(keys) }

    @Synchronized fun send(data: ByteArray) {
        rawOut.write(hap?.encrypt(data) ?: data)
        rawOut.flush()
    }

    /** 解密后的字节流。只能由一个线程读取。 */
    val input: InputStream = object : InputStream() {
        private var buf = ByteArray(0)
        private var pos = 0
        private fun fill(): Boolean {
            val session = hap ?: return false
            while (pos >= buf.size) {
                val length = ByteArray(2)
                val first = rawIn.read()
                if (first < 0) return false
                length[0] = first.toByte(); length[1] = rawIn.readByte()
                val n = (length[0].toInt() and 0xff) or ((length[1].toInt() and 0xff) shl 8)
                val block = ByteArray(n + 16).also(rawIn::readFully)
                buf = session.decryptFrame(length, block); pos = 0
            }
            return true
        }
        override fun read(): Int =
            if (hap == null) rawIn.read() else if (fill()) buf[pos++].toInt() and 0xff else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (hap == null) return rawIn.read(b, off, len)
            if (!fill()) return -1
            val n = minOf(len, buf.size - pos)
            buf.copyInto(b, off, pos, pos + n); pos += n
            return n
        }
    }

    override fun close() { runCatching { socket.close() } }
}

internal class HttpMessage(val firstLine: String, val headers: Map<String, String>, val body: ByteArray) {
    val status: Int get() = firstLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0

    companion object {
        /** 返回 null 表示对端在消息边界上正常关闭。 */
        fun read(input: InputStream): HttpMessage? {
            fun line(): String? {
                val out = ByteArrayOutputStream()
                while (true) {
                    val c = input.read()
                    if (c < 0) { if (out.size() == 0) return null; throw EOFException() }
                    if (c == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                    out.write(c)
                    if (out.size() > 16384) throw IOException("header too long")
                }
            }
            val first = line() ?: return null
            val headers = HashMap<String, String>()
            while (true) {
                val l = line() ?: throw EOFException()
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val n = headers["content-length"]?.toIntOrNull() ?: 0
            if (n !in 0..MAX_BODY) throw IOException("bad content length $n")
            val body = ByteArray(n).also { DataInputStream(input).readFully(it) }
            return HttpMessage(first, headers, body)
        }
    }
}

class PairingRejectedException(message: String) : IOException(message)

/** AirPlay 2 的公共部分：控制连接、临时配对、加密的 RTSP 请求和事件通道。 */
internal abstract class AirPlayConnection(
    protected val host: String,
    private val port: Int,
    private val socketFactory: SocketFactory,
    private val onClosed: (Throwable?) -> Unit,
) : Closeable {
    private val channels = ArrayList<Channel>()
    private lateinit var control: Channel
    private lateinit var sharedSecret: ByteArray
    @Volatile protected var closed = false
        private set
    private var cseq = 0
    protected val localAddress get() = control.localAddress
    protected val sessionId = random.nextInt().toLong() and 0xffffffffL
    private val dacpId = "%016X".format(random.nextLong())
    private val activeRemote = random.nextInt().toLong() and 0xffffffffL

    protected fun openControl() {
        control = open(port).apply { readTimeoutMs = 6000 }
        pair()
        control.encrypt(keys("Control-Salt", "Control-Write-Encryption-Key", "Control-Read-Encryption-Key"))
    }

    protected fun startFeedback() = worker("feedback") {
        while (!closed) { Thread.sleep(FEEDBACK_MS); if (!closed) rtsp("POST", "/feedback") }
    }

    /** HomePod 经事件通道发来的请求体，例如在机身上轻点暂停。 */
    protected open fun onEvent(body: ByteArray) {}

    /** 任一工作线程结束都意味着会话已不可用。 */
    protected fun worker(name: String, block: () -> Unit) = thread(name = "homepod-$name", isDaemon = true) {
        try { block(); finish(null) } catch (e: Throwable) { finish(e) }
    }

    private fun finish(error: Throwable?) {
        synchronized(this) { if (closed) return; closed = true }
        channels.toList().forEach(Channel::close)
        onClosed(error)
    }

    override fun close() {
        synchronized(this) { closed = true }
        synchronized(channels) { channels.toList() }.forEach(Channel::close)
    }

    protected fun open(port: Int): Channel {
        val socket = socketFactory.createSocket()
        try { socket.connect(InetSocketAddress(host, port), 4000) } catch (e: Throwable) { socket.close(); throw e }
        return Channel(socket).also { c ->
            synchronized(channels) { channels += c }
            if (closed) { c.close(); throw IOException("closed") }
        }
    }

    protected fun keys(salt: String, output: String, input: String) =
        SecureKeys(hkdfSha512(salt, output, sharedSecret), hkdfSha512(salt, input, sharedSecret))

    private fun pair() {
        fun post(path: String, body: ByteArray = ByteArray(0)): HttpMessage {
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = "AirPlay/320.20"
            headers["Connection"] = "keep-alive"
            headers["X-Apple-HKP"] = "4"
            headers["Content-Type"] = "application/octet-stream"
            return exchange("POST", path, "HTTP/1.1", headers, body)
        }
        fun step(body: ByteArray): Map<Int, ByteArray> {
            val response = post("/pair-setup", body)
            if (response.status != 200) throw PairingRejectedException("HomePod 拒绝配对（${response.status}）")
            val tlv = Tlv8.decode(response.body)
            tlv[Tlv8.ERROR]?.let { throw PairingRejectedException("HomePod 拒绝配对（错误 ${it.firstOrNull()}）") }
            return tlv
        }
        post("/pair-pin-start")
        val m2 = step(Tlv8.encode(Tlv8.METHOD to byteArrayOf(0), Tlv8.STATE to byteArrayOf(1), Tlv8.FLAGS to byteArrayOf(0x10)))
        val srp = SrpClient(
            m2[Tlv8.SALT] ?: throw PairingRejectedException("缺少配对参数"),
            m2[Tlv8.PUBLIC_KEY] ?: throw PairingRejectedException("缺少配对参数"),
            TRANSIENT_PIN,
        )
        val m4 = step(Tlv8.encode(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to srp.publicKey, Tlv8.PROOF to srp.proof))
        if (!srp.expectedServerProof().contentEquals(m4[Tlv8.PROOF])) throw PairingRejectedException("设备校验失败")
        sharedSecret = srp.sessionKey
    }

    protected fun openEventChannel(eventPort: Int) {
        val channel = open(eventPort)
        // 事件通道由接收端发起请求，读写密钥因此对调。
        channel.encrypt(keys("Events-Salt", "Events-Read-Encryption-Key", "Events-Write-Encryption-Key"))
        worker("event") {
            while (!closed) {
                val request = HttpMessage.read(channel.input) ?: break
                val extra = listOf("Server" to "server", "CSeq" to "cseq")
                    .mapNotNull { (name, key) -> request.headers[key]?.let { "$name: $it\r\n" } }.joinToString("")
                if (request.body.isNotEmpty()) runCatching { onEvent(request.body) }
                channel.send("RTSP/1.0 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n$extra\r\n".toByteArray())
            }
        }
    }

    protected fun setup(body: Map<String, Any>): Map<*, *> =
        BinaryPlist.decode(rtsp("SETUP", body = BinaryPlist.encode(body)).body) as? Map<*, *>
            ?: throw IOException("unexpected SETUP reply")

    protected fun rtsp(
        method: String, uri: String? = null, body: ByteArray = ByteArray(0),
        contentType: String = "application/x-apple-binary-plist", extra: Map<String, String> = emptyMap(),
    ): HttpMessage {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = "AirPlay/550.10"
        headers["DACP-ID"] = dacpId
        headers["Active-Remote"] = activeRemote.toString()
        headers["Client-Instance"] = dacpId
        if (body.isNotEmpty()) headers["Content-Type"] = contentType
        headers += extra
        val response = synchronized(control) {
            headers["CSeq"] = (cseq++).toString()
            exchange(method, uri ?: "rtsp://${control.localAddress}/$sessionId", "RTSP/1.0", headers, body)
        }
        if (response.status != 200) throw IOException("$method failed: ${response.firstLine}")
        return response
    }

    private fun exchange(method: String, uri: String, protocol: String, headers: Map<String, String>, body: ByteArray): HttpMessage {
        val head = buildString {
            append("$method $uri $protocol\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (body.isNotEmpty()) append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }
        control.send(head.toByteArray() + body)
        return HttpMessage.read(control.input) ?: throw EOFException("control channel closed")
    }

    protected companion object {
        private const val FEEDBACK_MS = 2000L
        private const val TRANSIENT_PIN = "3939"
        /** 仅用于标识本客户端的固定假地址，不使用手机的真实 MAC。 */
        const val DEVICE_ID = "FF:48:50:4C:4E:4B"
    }
}

internal fun uuid() = UUID.randomUUID().toString().uppercase()

/**
 * 仅用于远程控制的会话：事件通道 → RECORD → 数据通道（承载 MRP）。
 * 不发送音频，因此不会打断 HomePod 正在播放的内容。
 */
internal class AirPlaySession(
    host: String,
    port: Int,
    private val clientName: String,
    socketFactory: SocketFactory,
    private val onMessage: (ByteArray) -> Unit,
    onClosed: (Throwable?) -> Unit,
) : AirPlayConnection(host, port, socketFactory, onClosed) {
    private lateinit var data: Channel
    private val dataSeq = 0x100000000L + (random.nextInt().toLong() and 0xffffffffL)

    fun connect() {
        openControl()
        setupEventChannel()
        rtsp("RECORD")
        setupDataChannel()
    }

    /** 在各通道就绪后启动读取和保活线程。 */
    fun start() {
        worker("data") { readData() }
        startFeedback()
    }

    private fun setupEventChannel() {
        val reply = setup(
            linkedMapOf(
                "isRemoteControlOnly" to true,
                "osName" to "iPhone OS",
                "sourceVersion" to "550.10",
                "timingProtocol" to "None",
                "model" to "iPhone10,6",
                "deviceID" to DEVICE_ID,
                "osVersion" to "14.7.1",
                "osBuildVersion" to "18G82",
                "macAddress" to DEVICE_ID,
                "sessionUUID" to uuid(),
                "name" to clientName,
            ),
        )
        val eventPort = (reply["eventPort"] as? Long)?.toInt() ?: throw IOException("no event port")
        openEventChannel(eventPort)
    }

    private fun setupDataChannel() {
        val seed = random.nextLong() and Long.MAX_VALUE
        val reply = setup(
            mapOf(
                "streams" to listOf(
                    linkedMapOf(
                        "controlType" to 2,
                        "channelID" to uuid(),
                        "seed" to seed,
                        "clientUUID" to uuid(),
                        "type" to 130,
                        "wantsDedicatedSocket" to true,
                        "clientTypeUUID" to "1910A70F-DBC0-4242-AF95-115DB30604E1",
                    ),
                ),
            ),
        )
        val stream = (reply["streams"] as? List<*>)?.firstOrNull() as? Map<*, *>
        val dataPort = (stream?.get("dataPort") as? Long)?.toInt() ?: throw IOException("no data port")
        data = open(dataPort)
        data.encrypt(keys("DataStream-Salt$seed", "DataStream-Output-Encryption-Key", "DataStream-Input-Encryption-Key"))
    }

    // ---- 数据通道：32 字节大端头 + plist{params:{data: 长度前缀的 protobuf…}} ----

    fun send(message: ByteArray) {
        val framed = ByteArrayOutputStream().apply { Pb.writeVarint(this, message.size.toLong()); write(message) }
        val payload = BinaryPlist.encode(mapOf("params" to mapOf("data" to framed.toByteArray())))
        data.send(frame("sync", "comm", dataSeq, payload))
    }

    private fun frame(type: String, command: String, seq: Long, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(HEADER + payload.size)
            .put(type.toByteArray().copyOf(12)).put(command.toByteArray().copyOf(4))
            .putLong(seq).putInt(0).put(payload).array()

    private fun readData() {
        val input = DataInputStream(data.input)
        while (!closed) {
            val header = ByteArray(HEADER).also(input::readFully)
            val buffer = ByteBuffer.wrap(header)
            val size = buffer.getInt(0)
            if (size !in HEADER..MAX_BODY) throw IOException("bad data frame size $size")
            val payload = ByteArray(size - HEADER).also(input::readFully)
            if (String(header, 4, 4, Charsets.US_ASCII) == "sync") data.send(frame("rply", "", buffer.getLong(20), ByteArray(0)))
            if (payload.isEmpty()) continue
            val params = (BinaryPlist.decode(payload) as? Map<*, *>)?.get("params") as? Map<*, *>
            (params?.get("data") as? ByteArray)?.let(::splitMessages)
        }
    }

    private fun splitMessages(bytes: ByteArray) {
        // 以 0x08 开头说明没有长度前缀（ConfigureConnection 消息会这样）。
        if (bytes.isNotEmpty() && bytes[0] == 8.toByte()) return onMessage(bytes)
        var i = 0
        while (i < bytes.size) {
            var length = 0; var shift = 0
            do {
                if (i >= bytes.size || shift > 28) return
                val b = bytes[i++].toInt()
                length = length or ((b and 0x7f) shl shift); shift += 7
            } while (b and 0x80 != 0)
            if (length <= 0 || length > bytes.size - i) return
            onMessage(bytes.copyOfRange(i, i + length))
            i += length
        }
    }

    private companion object { const val HEADER = 32 }
}
