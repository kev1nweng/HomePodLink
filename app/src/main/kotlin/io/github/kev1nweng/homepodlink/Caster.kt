package io.github.kev1nweng.homepodlink

import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.util.Log
import io.github.kev1nweng.homepodlink.core.AudioCast
import io.github.kev1nweng.homepodlink.core.Command
import io.github.kev1nweng.homepodlink.core.NowPlaying
import java.io.Closeable
import java.util.concurrent.Executors

/** 一次投放：Vector 模块采集手机声音 → 管道 → [AudioCast] → HomePod。 */
class Caster(context: Context, device: HomePod, network: Network, avOffset: Int, private val listener: Listener) : Closeable {
    interface Listener {
        fun onPhoneMedia(playing: NowPlaying)
        fun onPhoneArtwork(jpeg: ByteArray)
        /** 非用户主动的中断；最多回调一次。 */
        fun onLost(error: Throwable?)
    }

    private val info = Executors.newSingleThreadExecutor { Thread(it, "cast-info") }
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomePodLink:cast")
    private val wifi = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "HomePodLink:cast")
    private var pipe: ParcelFileDescriptor? = null
    @Volatile private var closed = false
    @Volatile private var peak = 0
    private var described: Triple<String?, String?, String?>? = null // 仅 info 线程访问

    private val link: CaptureLink = CaptureLink(context, object : CaptureLink.Listener {
        override fun onPhoneMedia(playing: NowPlaying) {
            if (closed) return
            listener.onPhoneMedia(playing)
            tell {
                val now = Triple(playing.title, playing.artist, playing.album)
                if (now != described) { described = now; cast.setMetadata(now.first, now.second, now.third) }
                playing.durationMs?.let { cast.setProgress(playing.positionNow(), it) }
            }
        }
        override fun onPhoneArtwork(jpeg: ByteArray) {
            if (closed) return
            listener.onPhoneArtwork(jpeg)
            if (jpeg.isNotEmpty()) tell { cast.setArtwork(jpeg) }
        }
        override fun onCaptureLost() = lost(null)
    })

    private val cast: AudioCast = AudioCast(
        device.host, device.port, Build.MODEL, AudioCast.DEFAULT_LATENCY_MS + avOffset, socketFactory = network.socketFactory, bindSocket = network::bindSocket,
        listener = object : AudioCast.Listener {
            override fun onRemoteCommand(command: Command) { runCatching { link.command(command, 0) } }
            override fun onStopped(error: Throwable?) = lost(error)
            override fun onSenderThread() = Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        },
    )

    /** 阻塞直到开始出声。先确认模块可用，再接管 HomePod，最后才让手机静音。 */
    fun start(volume: Float) {
        link.connect()
        wake.acquire(MAX_CAST_MS)
        wifi.acquire()
        cast.start(volume)
        val source = link.start().also { pipe = it }
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(352 * 4 * 4)
            var kept = 0
            try {
                ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                    while (!closed) {
                        val n = input.read(buffer, kept, buffer.size - kept)
                        if (n < 0) break
                        val whole = (kept + n) / 4 * 4
                        cast.write(buffer, 0, whole)
                        for (i in 1 until whole step 2) peak = maxOf(peak, kotlin.math.abs((buffer[i].toInt() shl 8) or (buffer[i - 1].toInt() and 255)))
                        buffer.copyInto(buffer, 0, whole, kept + n)
                        kept = kept + n - whole
                    }
                }
                lost(null)
            } catch (e: Exception) { lost(e) }
        }, "cast-pipe").start()
        Log.i(TAG, "casting")
    }

    fun setAvOffset(ms: Int) { cast.latencyMs = AudioCast.DEFAULT_LATENCY_MS + ms }

    fun setVolume(volume: Float) { cast.setVolume(volume) }

    fun command(command: Command, positionMs: Long) { link.command(command, positionMs) }

    private fun tell(block: () -> Unit) {
        runCatching { info.execute { if (!closed) runCatching(block).onFailure { Log.w(TAG, "info not sent", it) } } }
    }

    private fun lost(error: Throwable?) { if (!closed) { stop(pausePlayer = true); listener.onLost(error) } }

    override fun close() = stop(pausePlayer = false)

    @Synchronized private fun stop(pausePlayer: Boolean) {
        if (closed) return
        closed = true
        link.stop(pausePlayer)
        with(cast.stats) { Log.i(TAG, "ended peak=$peak packets=$packets silent=$silentFrames dropped=$droppedFrames resent=$resent late=${lateMaxMs}ms buffered=${bufferedMs}ms") }
        runCatching { cast.close() }
        runCatching { pipe?.close() }
        info.shutdownNow()
        if (wake.isHeld) wake.release()
        if (wifi.isHeld) wifi.release()
    }

    private companion object {
        const val TAG = "HomePodLink"
        const val MAX_CAST_MS = 12 * 3600_000L
    }
}
