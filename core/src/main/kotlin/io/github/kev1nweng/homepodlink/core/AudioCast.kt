package io.github.kev1nweng.homepodlink.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.SocketFactory

/**
 * 把 44.1 kHz / 16 位 / 立体声 PCM 实时推送到 HomePod（AirPlay 2 realtime，未压缩 L16）。
 * 某一帧在交给 [write] 之后大约 [latencyMs] 加上缓冲时间从 HomePod 发声。
 */
class AudioCast(
    host: String,
    port: Int,
    private val clientName: String,
    latencyMs: Int = DEFAULT_LATENCY_MS,
    socketFactory: SocketFactory = SocketFactory.getDefault(),
    /** 让 UDP 走与控制连接相同的网络（Android 上绑定到 Wi-Fi）。 */
    private val bindSocket: (DatagramSocket) -> Unit = {},
    private val listener: Listener,
) : Closeable {
    interface Listener {
        /** 用户在 HomePod 上的操作。 */
        fun onRemoteCommand(command: Command) {}
        fun onStopped(error: Throwable?) {}
        /** 推流线程启动时调用，可用于提高线程优先级。 */
        fun onSenderThread() {}
    }

    class Stats(val packets: Long, val silentFrames: Long, val droppedFrames: Long, val resent: Long, val lateMaxMs: Long, val bufferedMs: Int)

    /** 播放中修改会立即通知 HomePod 重新对齐，可能有一次极短的跳变。 */
    @Volatile var latencyMs = latencyMs
        set(value) { field = value; session.resync = true }

    private val session = Session(host, port, socketFactory)
    private val ring = PcmRing(RATE) // 1 秒

    val stats get() = Stats(session.packets, ring.silentFrames, ring.droppedFrames, session.resent, session.lateMaxNs / 1_000_000, ring.size * 1000 / RATE)

    /** [volume] 为 0 到 1，会在任何声音发出之前设定。 */
    fun start(volume: Float) = try { session.begin(volume) } catch (e: Throwable) { close(); throw e }

    /** 写入小端 16 位立体声 PCM；不会阻塞，积压过多时丢弃最旧的数据以控制延迟。 */
    fun write(pcm: ByteArray, offset: Int, length: Int) = ring.write(pcm, offset, length)

    fun setVolume(volume: Float) = session.volume(volume)

    fun setMetadata(title: String?, artist: String?, album: String?) = session.metadata(title, artist, album)

    fun setArtwork(jpeg: ByteArray) = session.artwork(jpeg)

    fun setProgress(positionMs: Long, durationMs: Long) = session.progress(positionMs, durationMs)

    override fun close() = session.close()

    private inner class Session(host: String, port: Int, factory: SocketFactory) :
        AirPlayConnection(host, port, factory, { listener.onStopped(it) }) {
        private val address = InetAddress.getByName(host)
        private val timing = udp()
        private val sync = udp()
        private val audio = udp()
        private var remoteControlPort = 0
        private var remoteDataPort = 0
        private val key = ByteArray(32).also(random::nextBytes)
        private val latency get() = (latencyMs.toLong() * RATE / 1000).toInt()
        @Volatile var resync = false

        // 时间轴：第 n 帧对应 epochNs + n / RATE；HomePod 在此基础上延后 latency 帧播放。
        private val epochNano = System.nanoTime()
        private val epochNtp = ntp(System.currentTimeMillis() * 1_000_000L)
        private val rtpBase = random.nextInt(1 shl 30)
        private val firstSeq = random.nextInt(1 shl 16)
        @Volatile private var startFrame = 0L
        @Volatile var packets = 0L
        @Volatile var resent = 0L
        @Volatile var lateMaxNs = 0L
        private val backlog = arrayOfNulls<ByteArray>(BACKLOG)

        private fun udp() = DatagramSocket(null).apply { bindSocket(this); bind(InetSocketAddress(0)) }

        private fun ntpAt(nano: Long): Long {
            val ns = nano - epochNano
            val seconds = Math.floorDiv(ns, 1_000_000_000L)
            return epochNtp + (seconds shl 32) + ((Math.floorMod(ns, 1_000_000_000L) shl 32) / 1_000_000_000L)
        }

        fun begin(volume: Float) {
            openControl()
            worker("timing") { serveTiming() }
            val reply = setup(
                linkedMapOf(
                    "deviceID" to DEVICE_ID, "sessionUUID" to uuid(),
                    "timingPort" to timing.localPort, "timingProtocol" to "NTP",
                    "isMultiSelectAirPlay" to true, "groupContainsGroupLeader" to false,
                    "macAddress" to DEVICE_ID, "model" to "iPhone14,3", "name" to clientName,
                    "osBuildVersion" to "20F66", "osName" to "iPhone OS", "osVersion" to "16.5",
                    "senderSupportsRelay" to false, "sourceVersion" to "690.7.1", "statsCollectionEnabled" to false,
                ),
            )
            openEventChannel((reply["eventPort"] as? Long)?.toInt() ?: throw IOException("no event port"))
            rtsp("RECORD")
            val stream = (setup(
                mapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "audioFormat" to 0x800, "audioMode" to "default", "controlPort" to sync.localPort,
                            "ct" to 1, "isMedia" to true, "latencyMax" to 88200, "latencyMin" to minOf(latency, 11025),
                            "shk" to key, "spf" to FRAMES, "sr" to RATE, "type" to 0x60,
                            "supportsDynamicStreamID" to false, "streamConnectionID" to sessionId,
                        ),
                    ),
                ),
            )["streams"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: throw IOException("no audio stream")
            remoteControlPort = (stream["controlPort"] as? Long)?.toInt() ?: throw IOException("no control port")
            remoteDataPort = (stream["dataPort"] as? Long)?.toInt() ?: throw IOException("no data port")
            volume(volume)
            startFrame = framesNow()
            rtsp("FLUSH", extra = mapOf("Range" to "npt=0-", "RTP-Info" to "seq=$firstSeq;rtptime=${unsigned(rtp(startFrame))}"))
            startFeedback()
            worker("resend") { serveResend() }
            worker("audio") { listener.onSenderThread(); sendAudio() }
        }

        private fun framesNow() = (System.nanoTime() - epochNano) * RATE / 1_000_000_000L
        private fun nanoOf(frame: Long) = epochNano + frame * 1_000_000_000L / RATE
        private fun rtp(frame: Long): Int = (rtpBase + frame).toInt()
        private fun unsigned(v: Int) = v.toLong() and 0xffffffffL

        private fun sendAudio() {
            val aes = Cipher.getInstance(chachaName)
            val secret = SecretKeySpec(key, "ChaCha20")
            val pcm = ByteArray(FRAMES * 4)
            var n = 0L
            startFrame = framesNow()
            while (!closed) {
                val frame = startFrame + n * FRAMES
                val wait = nanoOf(frame) - System.nanoTime()
                if (wait > 0) { LockSupport.parkNanos(wait); if (nanoOf(frame) - System.nanoTime() > 200_000) continue }
                else if (-wait > lateMaxNs) lateMaxNs = -wait
                if (n % SYNC_EVERY == 0L || resync) { resync = false; sendSync(frame, first = n == 0L) }
                ring.read(pcm)
                val seq = (firstSeq + n).toInt() and 0xffff
                val header = ByteBuffer.allocate(12).put(0x80.toByte()).put((if (n == 0L) 0xE0 else 0x60).toByte())
                    .putShort(seq.toShort()).putInt(rtp(frame)).putInt(sessionId.toInt()).array()
                val nonce = ByteArray(12)
                for (i in 0 until 8) nonce[4 + i] = (n ushr (8 * i)).toByte()
                aes.init(Cipher.ENCRYPT_MODE, secret, IvParameterSpec(nonce))
                aes.updateAAD(header, 4, 8)
                val packet = ByteArray(12 + pcm.size + 16 + 8)
                header.copyInto(packet)
                aes.doFinal(pcm, 0, pcm.size, packet, 12)
                nonce.copyInto(packet, 12 + pcm.size + 16, 4)
                synchronized(backlog) { backlog[seq % BACKLOG] = packet }
                transmit(audio, packet, remoteDataPort)
                n++; packets = n
            }
        }

        private fun sendSync(frame: Long, first: Boolean) {
            val packet = ByteBuffer.allocate(20).put((if (first) 0x90 else 0x80).toByte()).put(0xD4.toByte()).putShort(7)
                .putInt(rtp(frame) - latency).putLong(ntpAt(nanoOf(frame))).putInt(rtp(frame)).array()
            transmit(sync, packet, remoteControlPort)
        }

        /** 短暂的 Wi-Fi 抖动会让个别发送失败；由重传弥补，不中断会话。 */
        private fun transmit(socket: DatagramSocket, bytes: ByteArray, port: Int) {
            try { socket.send(DatagramPacket(bytes, bytes.size, address, port)) } catch (e: IOException) { if (socket.isClosed) throw e }
        }

        private fun serveTiming() {
            val buffer = ByteArray(128)
            while (!closed) {
                val p = DatagramPacket(buffer, buffer.size).also(timing::receive)
                val now = ntpAt(System.nanoTime())
                if (p.address != address || p.length < 32) continue
                val reply = ByteBuffer.allocate(32).put(buffer[0]).put(0xD3.toByte()).putShort(7).putInt(0)
                    .put(buffer, 24, 8).putLong(now).putLong(ntpAt(System.nanoTime())).array()
                transmit(timing, reply, p.port)
            }
        }

        private fun serveResend() {
            val buffer = ByteArray(128)
            while (!closed) {
                val p = DatagramPacket(buffer, buffer.size).also(sync::receive)
                if (p.address != address || p.length < 8 || buffer[1].toInt() and 0x7f != 0x55) continue
                val request = ByteBuffer.wrap(buffer)
                val first = request.getShort(4).toInt() and 0xffff
                val count = request.getShort(6).toInt() and 0xffff
                for (i in 0 until minOf(count, BACKLOG)) {
                    val seq = (first + i) and 0xffff
                    val packet = synchronized(backlog) { backlog[seq % BACKLOG] } ?: continue
                    if (ByteBuffer.wrap(packet).getShort(2).toInt() and 0xffff != seq) continue
                    transmit(sync, byteArrayOf(0x80.toByte(), 0xD6.toByte(), packet[2], packet[3]) + packet, p.port)
                    resent++
                }
            }
        }

        fun volume(v: Float) {
            val db = if (v <= 0f) -144.0 else (30 * v.toDouble().coerceAtMost(1.0) - 30)
            parameter("volume: %.6f".format(java.util.Locale.ROOT, db).toByteArray(), "text/parameters")
        }

        fun metadata(title: String?, artist: String?, album: String?) {
            fun tag(name: String, value: ByteArray) = name.toByteArray() + ByteBuffer.allocate(4).putInt(value.size).array() + value
            val items = ByteArrayOutputStream()
            title?.let { items.write(tag("minm", it.toByteArray())) }
            album?.let { items.write(tag("asal", it.toByteArray())) }
            artist?.let { items.write(tag("asar", it.toByteArray())) }
            parameter(tag("mlit", items.toByteArray()), "application/x-dmap-tagged", timed = true)
        }

        fun artwork(jpeg: ByteArray) = parameter(jpeg, "image/jpeg", timed = true)

        fun progress(positionMs: Long, durationMs: Long) {
            val now = framesNow()
            val start = now - positionMs * RATE / 1000
            val end = start + durationMs * RATE / 1000
            parameter("progress: ${unsigned(rtp(start))}/${unsigned(rtp(now))}/${unsigned(rtp(end))}".toByteArray(), "text/parameters")
        }

        private fun parameter(body: ByteArray, type: String, timed: Boolean = false) {
            val extra = if (timed) mapOf("RTP-Info" to "rtptime=${unsigned(rtp(framesNow()))}") else emptyMap()
            rtsp("SET_PARAMETER", body = body, contentType = type, extra = extra)
        }

        override fun onEvent(body: ByteArray) {
            val event = BinaryPlist.decode(body) as? Map<*, *> ?: return
            if (event["type"] != "sendMediaRemoteCommand") return
            val command = when (event["value"] ?: (event["params"] as? Map<*, *>)?.get("value")) {
                "play" -> Command.PLAY
                "paus" -> Command.PAUSE
                "plps" -> Command.TOGGLE
                "nitm" -> Command.NEXT
                "pitm" -> Command.PREVIOUS
                else -> return
            }
            listener.onRemoteCommand(command)
        }

        override fun close() {
            if (!closed && packets > 0) runCatching { rtsp("TEARDOWN") }
            super.close()
            timing.close(); sync.close(); audio.close()
        }
    }

    companion object {
        const val RATE = 44100
        const val FRAMES = 352
        const val DEFAULT_LATENCY_MS = 500
        private const val BACKLOG = 1024 // 2 的幂，序号回绕时下标连续；约 8 秒
        private const val SYNC_EVERY = 125L // 约 1 秒
        private const val NTP_EPOCH = 2_208_988_800L
        private fun ntp(unixNs: Long): Long {
            val s = unixNs / 1_000_000_000L
            return ((s + NTP_EPOCH) shl 32) or (((unixNs % 1_000_000_000L) shl 32) / 1_000_000_000L)
        }
    }
}

/** 采集线程写、推流线程读的环形缓冲。读出时转成网络需要的大端序。 */
internal class PcmRing(private val capacity: Int) {
    private val data = ByteArray(capacity * 4)
    private var head = 0
    var size = 0; private set
    @Volatile var silentFrames = 0L; private set
    @Volatile var droppedFrames = 0L; private set
    private var primed = false

    @Synchronized fun write(src: ByteArray, offset: Int, length: Int) {
        val frames = length / 4
        for (i in 0 until frames * 4) data[((head + size) % capacity * 4 + i) % data.size] = src[offset + i]
        size += frames
        if (size > HIGH) { val drop = size - TARGET; head = (head + drop) % capacity; size = TARGET; droppedFrames += drop }
        if (size >= TARGET) primed = true
    }

    /** 数据不足时输出静音，并重新攒够 [TARGET] 再继续，避免连续的细碎断音。 */
    @Synchronized fun read(out: ByteArray) {
        val frames = out.size / 4
        if (!primed || size < frames) {
            if (primed) silentFrames += frames
            primed = false
            out.fill(0)
            return
        }
        for (f in 0 until frames) {
            val at = (head + f) % capacity * 4
            out[f * 4] = data[at + 1]; out[f * 4 + 1] = data[at]
            out[f * 4 + 2] = data[at + 3]; out[f * 4 + 3] = data[at + 2]
        }
        head = (head + frames) % capacity
        size -= frames
    }

    internal companion object {
        const val TARGET = 44100 * 40 / 1000
        const val HIGH = 44100 * 160 / 1000
    }
}
