package io.github.kev1nweng.homepodlink.core

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

enum class PlayState { IDLE, PLAYING, PAUSED, BUFFERING }

enum class Command(val id: Int) { PLAY(1), PAUSE(2), TOGGLE(3), NEXT(5), PREVIOUS(6), SEEK(45) }

/** [positionMs] 是 [positionAt]（Unix 毫秒）时刻的进度，播放中按 [rate] 外推。 */
data class NowPlaying(
    val state: PlayState = PlayState.IDLE,
    val itemId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    val positionMs: Long = 0,
    val positionAt: Long = 0,
    val rate: Float = 0f,
    val artworkKey: String? = null,
    val artworkUrl: String? = null,
    val appName: String? = null,
    val commands: Set<Int> = emptySet(),
) {
    fun positionNow(now: Long = System.currentTimeMillis()): Long {
        val p = if (state == PlayState.PLAYING && positionAt > 0) positionMs + ((now - positionAt) * rate).toLong() else positionMs
        return p.coerceIn(0, durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE)
    }
    fun supports(command: Command) = command.id in commands
}

class CommandFailedException(message: String) : IOException(message)

/** 连接并控制一台 HomePod。所有方法都会阻塞，不要在主线程调用。 */
class HomePodClient(
    host: String,
    port: Int,
    clientName: String,
    private val listener: Listener,
    socketFactory: SocketFactory = SocketFactory.getDefault(),
) : Closeable {
    interface Listener {
        fun onNowPlaying(state: NowPlaying) {}
        /** 0.0 到 1.0。 */
        fun onVolume(volume: Float) {}
        fun onDisconnected(error: Throwable?) {}
    }

    private class Player {
        var state: Int? = null
        var items: List<Item> = emptyList()
        var location = 0
        var commands: Map<Int, Boolean> = emptyMap()
        val current get() = items.getOrNull(location)
    }
    private class Item(val id: String?, var metadata: Pb)
    private class Client(var name: String?) {
        val players = HashMap<String, Player>()
        var active: String? = null
        var defaults: Map<Int, Boolean> = emptyMap()
        val player get() = players[active ?: DEFAULT_PLAYER]
    }

    private val name = clientName
    private val session = AirPlaySession(host, port, clientName, socketFactory, ::receive, ::lost)
    private val pending = ConcurrentHashMap<String, CompletableFuture<Pb>>()
    private val clients = HashMap<String, Client>()
    private var activeClient: String? = null
    @Volatile private var volumeUid: String? = null
    @Volatile private var last = NowPlaying()

    fun connect() {
        try {
            session.connect()
            session.start()
            updateDevice(request(MSG_DEVICE_INFO, 20 to deviceInfo()))
            send(MSG_SET_CONNECTION_STATE, 42 to Pb.build(1 to 2))
            request(MSG_CLIENT_UPDATES, 21 to Pb.build(1 to true, 2 to false, 3 to true, 4 to false, 5 to true))
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    fun command(command: Command, positionSeconds: Double? = null) {
        val options = positionSeconds?.let { Pb.build(9 to it) }
        val result = request(MSG_SEND_COMMAND, 6 to Pb.build(1 to command.id, 2 to options)).msg(7)
        val error = result?.int(1) ?: 0
        if (error != 0) throw CommandFailedException("${command.name} 失败（$error/${result?.int(2) ?: 0}）")
    }

    fun setVolume(volume: Float) {
        val uid = volumeUid ?: throw IOException("HomePod 未提供音量控制")
        send(MSG_SET_VOLUME, 55 to Pb.build(1 to volume.coerceIn(0f, 1f), 2 to uid))
    }

    /** 通过 MRP 取封面；Apple Music 一般优先用 [NowPlaying.artworkUrl]。 */
    fun artwork(size: Int = 512): ByteArray? {
        val location = synchronized(clients) { activePlayer()?.location ?: 0 }
        val reply = request(MSG_QUEUE_REQUEST, 37 to Pb.build(1 to location, 2 to 1, 4 to size.toDouble(), 5 to -1.0, 13 to true))
        return reply.msg(9)?.msg(3)?.msgs(2)?.firstOrNull()?.bytes(3)?.takeIf { it.isNotEmpty() }
    }

    override fun close() {
        session.close()
        failPending(IOException("closed"))
    }

    private fun lost(error: Throwable?) {
        failPending(error ?: IOException("disconnected"))
        listener.onDisconnected(error)
    }

    private fun failPending(error: Throwable) =
        pending.keys.toList().forEach { pending.remove(it)?.completeExceptionally(error) }

    // ---- 消息收发 ----

    private fun envelope(type: Int, id: String?, body: Pair<Int, Any?>?): ByteArray {
        val unique = 85 to uuid()
        return if (body == null) Pb.build(1 to type, 2 to id, 4 to 0, unique)
        else Pb.build(1 to type, 2 to id, 4 to 0, body, unique)
    }

    private fun send(type: Int, body: Pair<Int, Any?>? = null) = session.send(envelope(type, null, body))

    private fun request(type: Int, body: Pair<Int, Any?>): Pb {
        val id = uuid()
        val future = CompletableFuture<Pb>()
        pending[id] = future
        try {
            session.send(envelope(type, id, body))
            return future.get(5, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw IOException("连接已断开", e.cause)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw IOException("HomePod 没有响应（消息 $type）", e)
        } finally {
            pending.remove(id)
        }
    }

    private fun deviceInfo() = Pb.build(
        1 to uuid(), 2 to name, 3 to "iPhone", 4 to "18G82",
        5 to "com.apple.TVRemote", 6 to "344.28", 7 to 1, 8 to 108, 9 to true, 10 to true,
        12 to "com.apple.TVMusic", 13 to true, 14 to true, 15 to true, 17 to 2, 21 to 1, 22 to 1,
    )

    private fun receive(bytes: ByteArray) {
        // 单条消息解析失败不应断开整个连接。
        val message = runCatching { Pb.parse(bytes) }.getOrNull() ?: return
        message.string(2)?.let(pending::remove)?.let { it.complete(message); return }
        runCatching { handle(message) }
    }

    private fun handle(m: Pb) {
        when (m.int(1)) {
            MSG_DEVICE_INFO, MSG_DEVICE_INFO_UPDATE -> return updateDevice(m)
            MSG_VOLUME_CHANGED -> {
                val change = m.msg(56) ?: return
                if (change.string(3) == volumeUid) change.float(1)?.let(listener::onVolume)
                return
            }
        }
        val update = synchronized(clients) {
            when (m.int(1)) {
                MSG_SET_STATE -> m.msg(9)?.let(::setState)
                MSG_UPDATE_ITEM -> m.msg(60)?.let(::updateItems)
                MSG_NOW_PLAYING_CLIENT -> {
                    val c = m.msg(50)?.msg(1)
                    activeClient = c?.string(2)
                    c?.let(::client)
                }
                MSG_NOW_PLAYING_PLAYER -> m.msg(51)?.msg(1)?.let { path ->
                    path.msg(2)?.let(::client)?.active = path.msg(3)?.string(1)
                }
                MSG_UPDATE_CLIENT -> m.msg(59)?.msg(1)?.let(::client)
                MSG_REMOVE_CLIENT -> m.msg(57)?.msg(1)?.string(2)?.let {
                    clients.remove(it); if (activeClient == it) activeClient = null
                }
                MSG_REMOVE_PLAYER -> m.msg(58)?.msg(1)?.let { path ->
                    val c = clients[path.msg(2)?.string(2)] ?: return@let
                    val id = path.msg(3)?.string(1) ?: return@let
                    c.players.remove(id); if (c.active == id) c.active = null
                }
                MSG_DEFAULT_COMMANDS -> m.msg(75)?.let { d ->
                    d.msg(9)?.msg(2)?.let(::client)?.defaults = commands(d.msg(2))
                }
                else -> return
            }
            snapshot().takeIf { it != last }?.also { last = it }
        }
        update?.let(listener::onNowPlaying)
    }

    private fun updateDevice(m: Pb) {
        val info = m.msg(20) ?: return
        (info.string(35)?.takeIf { it.isNotEmpty() } ?: info.string(19))?.let { volumeUid = it }
    }

    private fun client(c: Pb): Client =
        clients.getOrPut(c.string(2).orEmpty()) { Client(null) }.also { x -> c.string(7)?.let { x.name = it } }

    private fun player(path: Pb?): Player {
        val c = client(path?.msg(2) ?: Pb.EMPTY)
        return c.players.getOrPut(path?.msg(3)?.string(1).orEmpty()) { Player() }
    }

    private fun activePlayer(): Player? = clients[activeClient]?.player

    private fun commands(list: Pb?): Map<Int, Boolean> =
        list?.msgs(1).orEmpty().associate { (it.int(1) ?: 0) to it.bool(2) }

    private fun setState(s: Pb) {
        val p = player(s.msg(9))
        s.int(6)?.let { p.state = it }
        if (s.has(2)) p.commands = commands(s.msg(2))
        s.msg(3)?.let { queue ->
            p.items = queue.msgs(2).map { Item(it.string(1), it.msg(2) ?: Pb.EMPTY) }
            p.location = queue.int(1) ?: 0
        }
    }

    private fun updateItems(u: Pb) {
        val p = player(u.msg(2))
        for (item in u.msgs(1)) {
            val changes = item.msg(2) ?: continue
            p.items.filter { it.id == item.string(1) }.forEach { it.metadata = it.metadata.mergedWith(changes) }
        }
    }

    private fun snapshot(): NowPlaying {
        val c = clients[activeClient] ?: return NowPlaying()
        val p = c.player ?: return NowPlaying(appName = c.name)
        val item = p.current
        val m = item?.metadata ?: return NowPlaying(appName = c.name)
        val state = when (p.state) {
            1 -> PlayState.PLAYING
            5 -> PlayState.BUFFERING
            // 4 = 被打断（Siri、闹钟等）：速率为 0 时实际已停住，按暂停处理。
            4 -> if ((m.float(39) ?: 0f) > 0f) PlayState.BUFFERING else PlayState.PAUSED
            2 -> PlayState.PAUSED
            else -> PlayState.IDLE
        }
        val template = m.string(80)
        val hasArtwork = m.bool(19) || m.has(70)
        return NowPlaying(
            state = state,
            itemId = item.id,
            title = m.string(1),
            artist = m.string(7),
            album = m.string(6),
            durationMs = m.double(14)?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() },
            positionMs = ((m.double(35)?.takeIf(Double::isFinite) ?: 0.0) * 1000).toLong(),
            positionAt = m.double(74)?.takeIf { it > 0 }?.let { ((it + COCOA_EPOCH) * 1000).toLong() } ?: 0,
            rate = m.float(39) ?: if (state == PlayState.PLAYING) 1f else 0f,
            artworkKey = if (hasArtwork) template ?: m.string(44) ?: item.id else null,
            artworkUrl = template?.let(::artworkUrl) ?: m.string(70)?.takeIf { it.startsWith("https://") },
            appName = c.name,
            commands = (c.defaults + p.commands).filterValues { it }.keys,
        )
    }

    companion object {
        private const val DEFAULT_PLAYER = "MediaRemote-DefaultPlayer"
        private const val COCOA_EPOCH = 978_307_200.0
        private const val MSG_SEND_COMMAND = 1
        private const val MSG_SET_STATE = 4
        private const val MSG_DEVICE_INFO = 15
        private const val MSG_CLIENT_UPDATES = 16
        private const val MSG_QUEUE_REQUEST = 32
        private const val MSG_DEVICE_INFO_UPDATE = 37
        private const val MSG_SET_CONNECTION_STATE = 38
        private const val MSG_NOW_PLAYING_CLIENT = 46
        private const val MSG_NOW_PLAYING_PLAYER = 47
        private const val MSG_SET_VOLUME = 51
        private const val MSG_VOLUME_CHANGED = 52
        private const val MSG_REMOVE_CLIENT = 53
        private const val MSG_REMOVE_PLAYER = 54
        private const val MSG_UPDATE_CLIENT = 55
        private const val MSG_UPDATE_ITEM = 56
        private const val MSG_DEFAULT_COMMANDS = 72

        /** 形如 https://…/{w}x{h}{c}.{f} 的 Apple CDN 模板。 */
        internal fun artworkUrl(template: String, size: Int = 600): String? =
            template.takeIf { it.startsWith("https://") }
                ?.replace("{w}", "$size")?.replace("{h}", "$size")?.replace("{c}", "bb")?.replace("{f}", "jpg")
                ?.takeIf { '{' !in it }
    }
}
