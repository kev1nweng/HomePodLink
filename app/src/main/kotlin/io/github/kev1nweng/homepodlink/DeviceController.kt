package io.github.kev1nweng.homepodlink

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.kev1nweng.homepodlink.core.Command
import io.github.kev1nweng.homepodlink.core.HomePodClient
import io.github.kev1nweng.homepodlink.core.NowPlaying
import io.github.kev1nweng.homepodlink.core.PairingRejectedException
import io.github.kev1nweng.homepodlink.core.Pending
import io.github.kev1nweng.homepodlink.core.PlayState
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class LinkStatus { CONNECTING, CONNECTED, STANDBY, FAILED }

enum class CastState { OFF, STARTING, ON }

data class DeviceUi(
    val name: String,
    val status: LinkStatus = LinkStatus.CONNECTING,
    val playing: NowPlaying = NowPlaying(),
    val volume: Int? = null,
    val artwork: Bitmap? = null,
    val message: String? = null,
    val cast: CastState = CastState.OFF,
    /** 切歌指令已发出，正在等新曲目。 */
    val loading: Boolean = false,
)

/**
 * 管理一台 HomePod 的连接、媒体会话和通知。
 * 网络操作都在 [io] 单线程上串行执行；MediaSession 和通知只在主线程更新。
 */
class DeviceController(
    private val context: Context,
    @Volatile private var device: HomePod,
    private val network: Network,
    private val settings: SettingsStore,
) {
    val name = device.name
    private val state = MutableStateFlow(DeviceUi(name))
    val ui: StateFlow<DeviceUi> = state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadScheduledExecutor { Thread(it, "homepod-io") }
    private val artLoader = Executors.newSingleThreadExecutor { Thread(it, "homepod-art") }
    private val castIo = Executors.newSingleThreadExecutor { Thread(it, "homepod-cast") }
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomePodLink:command")
    private val notificationId = 100 + (name.hashCode() and 0xffff)

    private var client: HomePodClient? = null // 仅 io 线程访问
    private var retries = 0 // 仅 io 线程访问
    @Volatile private var wanted = false
    @Volatile private var released = false
    private val pendingVolume = AtomicReference<Int?>(null)
    @Volatile private var localVolumeAt = 0L
    @Volatile private var artKey: String? = null
    @Volatile private var cast: Caster? = null // 仅 castIo 线程修改
    @Volatile private var castWanted = false

    private val playingLock = Any()
    private var homePodPlaying = NowPlaying() // 以下三项由 playingLock 保护
    private var phonePlaying: NowPlaying? = null // 投放时，界面显示手机播放器的内容
    private var pending: Pending? = null
    @Volatile private var phoneArt: Bitmap? = null

    // 以下仅主线程访问
    private var lastPlayingAt = 0L
    private var dismissed = false
    private var shown = false
    private var remoteVolume: Boolean? = null
    private val hideCard = Runnable { render() }

    private val volumeProvider = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 0) {
        override fun onSetVolumeTo(volume: Int) = setVolume(volume)
        override fun onAdjustVolume(direction: Int) {
            if (direction != 0) state.value.volume?.let { setVolume(it + direction * VOLUME_STEP) }
        }
    }

    private val session = MediaSession(context, "HomePod-$name").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = command(Command.PLAY)
            override fun onPause() = command(Command.PAUSE)
            override fun onSkipToNext() = command(Command.NEXT)
            override fun onSkipToPrevious() = command(Command.PREVIOUS)
            override fun onSeekTo(pos: Long) = command(Command.SEEK, pos)
        }, main)
        setSessionActivity(openApp())
    }
    /** 供前台界面绑定音量键：HomePod 暂停时系统不会自动把按键交给远程会话。 */
    val mediaController get() = session.controller

    // ---- 连接管理 ----

    /** 亮屏时保持连接；熄屏后断开以省电，收到指令时会临时重连。 */
    fun setWanted(value: Boolean) {
        wanted = value
        post { if (value) { retries = 0; runCatching { ensureConnected() } } else disconnect() }
    }

    fun updateDevice(found: HomePod) {
        if (found == device) return
        device = found
        if (wanted) post { disconnect(); retries = 0; runCatching { ensureConnected() } }
    }

    fun release() {
        wanted = false
        released = true
        main.removeCallbacks(hideCard)
        notifications.cancel(notificationId)
        session.release()
        castWanted = false
        castIo.execute { cast?.close(); cast = null }
        castIo.shutdown()
        io.execute { disconnect() }
        io.shutdown()
        artLoader.shutdownNow()
    }

    private fun post(block: () -> Unit) { if (!released) runCatching { io.execute(block) } }

    private fun disconnect() {
        client?.close()
        client = null
        if (!wanted) state.update { it.copy(status = LinkStatus.STANDBY) }
    }

    private fun ensureConnected(): HomePodClient {
        client?.let { return it }
        if (released) error("released")
        state.update { it.copy(status = LinkStatus.CONNECTING) }
        val target = device
        lateinit var created: HomePodClient
        created = HomePodClient(target.host, target.port, Build.MODEL, object : HomePodClient.Listener {
            override fun onNowPlaying(state: NowPlaying) = updatePlaying(state)
            override fun onVolume(volume: Float) {
                val value = (volume * 100).roundToInt()
                // 拖动音量时忽略滞后的回报，避免滑块来回跳。
                if (SystemClock.elapsedRealtime() - localVolumeAt > 800) showVolume(value)
            }
            override fun onDisconnected(error: Throwable?) {
                Log.i(TAG, "disconnected: $error")
                post { if (client === created) { client = null; scheduleRetry(error) } }
            }
        }, network.socketFactory)
        try {
            created.connect()
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
            scheduleRetry(e)
            throw e
        }
        client = created
        retries = 0
        Log.i(TAG, "connected")
        state.update { it.copy(status = LinkStatus.CONNECTED, message = null) }
        return created
    }

    private fun scheduleRetry(error: Throwable?) {
        val text = when (error) {
            is PairingRejectedException -> "HomePod 拒绝连接。请在“家庭”App 中把扬声器访问权限设为“同一网络上的任何人”。"
            else -> "连接已断开，正在重试"
        }
        state.update { it.copy(status = if (wanted) LinkStatus.FAILED else LinkStatus.STANDBY, message = text) }
        if (!wanted || released) return
        val delay = RETRY_SECONDS[retries.coerceAtMost(RETRY_SECONDS.lastIndex)]
        retries++
        runCatching {
            io.schedule({ if (wanted) runCatching { ensureConnected() } }, delay, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    // ---- 控制 ----

    /** 先更新界面再发送；HomePod 拒绝、断线或 4 秒内没有生效时还原。 */
    fun command(command: Command, positionMs: Long? = null) {
        val mine = synchronized(playingLock) { Pending(command, state.value.playing, positionMs).also { pending = it } }
        state.update { it.copy(message = null) }
        publish()
        fun revert(failed: Boolean) {
            val cleared = synchronized(playingLock) { (pending === mine).also { if (it) pending = null } }
            if (!cleared) return
            if (failed) state.update { it.copy(message = context.getString(R.string.command_failed)) }
            publish()
        }
        main.postDelayed({ revert(failed = !mine.isSkip) }, CONFIRM_MS)
        val phone = cast
        if (phone != null) runCatching { phone.command(command, positionMs ?: 0) }.onFailure { revert(true) }
        else withClient(onError = { revert(true) }) { it.command(command, positionMs?.let { p -> p / 1000.0 }) }
    }

    fun toggle() = command(if (state.value.playing.state == PlayState.PLAYING) Command.PAUSE else Command.PLAY)

    fun setVolume(value: Int) {
        val v = value.coerceIn(0, 100)
        localVolumeAt = SystemClock.elapsedRealtime()
        showVolume(v)
        // 连续调节只发送最新值。
        if (pendingVolume.getAndSet(v) != null) return
        if (cast == null) withClient { c -> pendingVolume.getAndSet(null)?.let { c.setVolume(it / 100f) } }
        else post {
            val value = pendingVolume.getAndSet(null) ?: return@post
            runCatching { cast?.setVolume(value / 100f) ?: ensureConnected().setVolume(value / 100f) }
                .onFailure { Log.w(TAG, "volume failed", it) }
        }
    }

    // ---- 投放手机声音 ----

    fun setCasting(on: Boolean) {
        if (released || on == (state.value.cast != CastState.OFF)) return
        castWanted = on
        state.update { it.copy(cast = if (on) CastState.STARTING else CastState.OFF, message = null) }
        runCatching { castIo.execute { if (on) startCast() else endCast(null) } }
    }

    fun setAvOffset(ms: Int) {
        settings.update(settings.flow.value.copy(avOffset = ms))
        cast?.setAvOffset(ms)
    }
    val avOffset get() = settings.flow.value.avOffset

    private fun startCast() {
        if (!castWanted || cast != null) return
        val volume = state.value.volume ?: return endCast(context.getString(R.string.cast_no_volume))
        lateinit var created: Caster
        created = Caster(context, device, network, settings.flow.value.avOffset, object : Caster.Listener {
            override fun onPhoneMedia(playing: NowPlaying) {
                synchronized(playingLock) { phonePlaying = playing }
                publish()
            }
            override fun onPhoneArtwork(jpeg: ByteArray) { phoneArt = decode(jpeg); publish() }
            override fun onLost(error: Throwable?) {
                Log.w(TAG, "cast lost", error)
                runCatching { castIo.execute { if (cast === created) endCast(context.getString(R.string.cast_lost)) } }
            }
        })
        cast = created
        try {
            created.start(volume / 100f)
        } catch (e: Exception) {
            Log.w(TAG, "cast failed", e)
            // 模块相关的错误自带说明；网络错误统一提示重试。
            return endCast(e.message?.takeIf { it.startsWith("无法") } ?: context.getString(R.string.cast_failed))
        }
        if (!castWanted) return endCast(null)
        state.update { if (it.cast == CastState.STARTING) it.copy(cast = CastState.ON) else it }
        main.post(::render)
    }

    private fun endCast(message: String?) {
        cast?.close()
        cast = null
        castWanted = false
        synchronized(playingLock) { phonePlaying = null; pending = null }
        phoneArt = null
        state.update { it.copy(cast = CastState.OFF, message = message) }
        publish()
    }

    private fun withClient(onError: () -> Unit = {}, block: (HomePodClient) -> Unit) {
        wakeLock.acquire(8000)
        post {
            try {
                block(ensureConnected())
            } catch (e: Exception) {
                Log.w(TAG, "command failed", e)
                pendingVolume.set(null)
                onError()
            }
            // 熄屏时的临时连接稍后关闭。
            if (!wanted) runCatching {
                io.schedule({ if (!wanted) disconnect() }, 10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    // ---- 状态展示 ----

    private fun showVolume(value: Int) {
        state.update { it.copy(volume = value) }
        main.post { if (!released) volumeProvider.currentVolume = value }
    }

    private fun updatePlaying(playing: NowPlaying) {
        synchronized(playingLock) { homePodPlaying = playing }
        publish()
    }

    /** 合并真实状态、手机播放器和未确认的指令，更新界面与卡片。 */
    private fun publish() {
        val phone: Boolean
        val actual: NowPlaying
        synchronized(playingLock) {
            phone = phonePlaying != null
            actual = phonePlaying ?: homePodPlaying
            if (pending?.settledBy(actual) == true) pending = null
            val shown = pending?.shown ?: actual
            val loading = pending?.isSkip == true
            state.update { it.copy(playing = shown, loading = loading) }
        }
        if (phone) {
            artKey = PHONE_ART
            state.update { it.copy(artwork = phoneArt) }
        } else if (actual.artworkKey != artKey) {
            artKey = actual.artworkKey
            state.update { it.copy(artwork = null) }
            actual.artworkKey?.let { loadArtwork(it, actual.artworkUrl) }
        }
        main.post(::render)
    }

    private fun loadArtwork(key: String, url: String?) {
        fun show(bytes: ByteArray?): Boolean {
            val bitmap = bytes?.let(::decode) ?: return false
            if (key == artKey) { state.update { it.copy(artwork = bitmap) }; main.post(::render) }
            return true
        }
        runCatching {
            artLoader.execute {
                if (key != artKey) return@execute
                if (show(url?.let { runCatching { download(it) }.getOrNull() })) return@execute
                post { if (key == artKey) client?.let { c -> show(runCatching { c.artwork() }.getOrNull()) } }
            }
        }
    }

    private fun download(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        try {
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            return c.inputStream.use { it.readNBytes(MAX_ART + 1) }.also { check(it.size <= MAX_ART) }
        } finally { c.disconnect() }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0) return null
        o.inSampleSize = 1
        while (maxOf(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= 600) o.inSampleSize *= 2
        o.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }

    fun dismissCard() { dismissed = true; render() }

    /** 主线程：把当前状态同步到系统媒体卡片。 */
    fun render() {
        if (released) return
        val ui = state.value
        val p = ui.playing
        val now = SystemClock.elapsedRealtime()
        val active = p.state == PlayState.PLAYING || p.state == PlayState.BUFFERING
        if (active) { lastPlayingAt = now; dismissed = false }
        applyVolumeRoute()

        val recentlyPaused = lastPlayingAt > 0 && now - lastPlayingAt < PAUSED_CARD_MS
        val visible = p.title != null && !dismissed &&
            (active || (p.state == PlayState.PAUSED && (recentlyPaused || settings.flow.value.showPaused)))
        main.removeCallbacks(hideCard)
        // 投放时手机播放器自己有卡片；这里只保留会话来接收音量键。
        val casting = ui.cast == CastState.ON
        if (casting) notifications.cancel(notificationId)
        if (!visible && !casting) {
            if (shown) {
                shown = false
                // 会话停用后系统仍保留最后的状态，必须清掉其中的投放标记，否则音量键会继续调 HomePod。
                session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_NONE, 0, 0f).build())
                session.isActive = false
                notifications.cancel(notificationId)
            }
            return
        }
        if (!active && recentlyPaused && !casting) main.postDelayed(hideCard, PAUSED_CARD_MS - (now - lastPlayingAt) + 500)

        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, p.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, p.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, p.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, p.durationMs ?: -1)
                .apply { ui.artwork?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(
                    when {
                        // 系统只把音量键交给“播放中”的远程会话；投放期间即使手机暂停也应调节 HomePod。
                        casting || p.state == PlayState.PLAYING -> PlaybackState.STATE_PLAYING
                        p.state == PlayState.BUFFERING -> PlaybackState.STATE_BUFFERING
                        else -> PlaybackState.STATE_PAUSED
                    },
                    p.positionNow(), if (p.state == PlayState.PLAYING) p.rate else 0f,
                )
                .setActions(actions(p))
                // Vector 模块据此在投放期间把音量键交给本会话，并避免通知压低投放的声音。
                .setExtras(Bundle().apply {
                    putBoolean("io.github.kev1nweng.homepodlink.CASTING", casting && settings.flow.value.volumeKeys)
                    putBoolean("io.github.kev1nweng.homepodlink.CAPTURING", casting)
                })
                .build(),
        )
        session.isActive = true
        shown = true
        if (!casting) notifications.notify(notificationId, notification(p, ui.artwork, active))
    }

    private fun applyVolumeRoute() {
        val routeToRemote = settings.flow.value.volumeKeys
        if (remoteVolume == routeToRemote) return
        remoteVolume = routeToRemote
        if (routeToRemote) session.setPlaybackToRemote(volumeProvider)
        else session.setPlaybackToLocal(AudioAttributes.Builder().setLegacyStreamType(AudioManager.STREAM_MUSIC).build())
    }

    private fun actions(p: NowPlaying): Long {
        var a = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        if (p.supports(Command.NEXT)) a = a or PlaybackState.ACTION_SKIP_TO_NEXT
        if (p.supports(Command.PREVIOUS)) a = a or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (p.supports(Command.SEEK) && p.durationMs != null) a = a or PlaybackState.ACTION_SEEK_TO
        return a
    }

    private fun notification(p: NowPlaying, art: Bitmap?, ongoing: Boolean): Notification =
        Notification.Builder(context, LinkService.CHANNEL_MEDIA)
            .setSmallIcon(R.drawable.ic_speaker)
            .setContentTitle(p.title)
            .setContentText(p.artist)
            .setSubText(name)
            .setLargeIcon(art)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp())
            .setDeleteIntent(
                PendingIntent.getService(
                    context, notificationId,
                    Intent(context, LinkService::class.java).setAction(LinkService.ACTION_DISMISS).putExtra("name", name),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            // 可选的 Vector 模块会据此让系统卡片显示 HomePod 名称；没有模块时系统会忽略。
            .addExtras(
                Bundle().apply {
                    putString("io.github.kev1nweng.homepodlink.DEVICE", name)
                    putInt("io.github.kev1nweng.homepodlink.DEVICE_ICON", R.drawable.ic_speaker)
                    putParcelable("io.github.kev1nweng.homepodlink.DEVICE_INTENT", openApp())
                },
            )
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken))
            .build()

    private fun openApp() = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private companion object {
        const val TAG = "HomePodLink"
        const val VOLUME_STEP = 4
        const val CONFIRM_MS = 4000L
        const val PHONE_ART = "phone"
        const val MAX_ART = 5 * 1024 * 1024
        const val PAUSED_CARD_MS = 10 * 60_000L
        val RETRY_SECONDS = longArrayOf(1, 2, 5, 10, 30)
    }
}
