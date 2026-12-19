package io.github.kev1nweng.homepodlink

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.kev1nweng.homepodlink.core.Command
import io.github.kev1nweng.homepodlink.core.NowPlaying
import io.github.kev1nweng.homepodlink.core.PlayState
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 只发给系统界面，并公开发送方身份供模块核对。 */
internal fun Context.sendToModule(action: String, extras: Bundle) = sendBroadcast(
    Intent("io.github.kev1nweng.homepodlink.$action").setPackage("com.android.systemui").addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtras(extras),
    null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
)

/** 与 Vector 模块（运行在 SystemUI 中）的连接；协议常量与模块中的 Capture 对应。 */
class CaptureLink(private val context: Context, private val listener: Listener) : Binder() {
    interface Listener {
        fun onPhoneMedia(playing: NowPlaying)
        /** 空数组表示没有封面。 */
        fun onPhoneArtwork(jpeg: ByteArray)
        fun onCaptureLost()
    }

    private val hello = CompletableFuture<IBinder>()
    @Volatile private var control: IBinder? = null

    /** 确认模块可用；此时还没有开始采集。 */
    fun connect() {
        context.sendToModule("CAPTURE", Bundle().apply { putBinder("link", this@CaptureLink) })
        val binder = try { hello.get(3, TimeUnit.SECONDS) } catch (e: TimeoutException) {
            throw IOException(context.getString(R.string.cast_no_module), e)
        }
        binder.linkToDeath({ listener.onCaptureLost() }, 0)
        control = binder
    }

    /** 开始采集，返回 44.1 kHz 16 位立体声 PCM 的读取端。 */
    fun start(): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        try {
            write.use { w ->
                call(START, oneway = false) { w.writeToParcel(it, 0) }
            }
            return read
        } catch (e: Exception) {
            read.close()
            throw IOException(context.getString(R.string.cast_capture_failed, e.message), e)
        }
    }

    /** [pausePlayer]：意外中断时暂停播放器，避免声音突然从手机外放。 */
    fun stop(pausePlayer: Boolean) { runCatching { call(STOP) { it.writeInt(if (pausePlayer) 1 else 0) } } }

    fun command(command: Command, positionMs: Long) { call(COMMAND) { it.writeInt(command.id); it.writeLong(positionMs) } }

    private fun call(code: Int, oneway: Boolean = true, write: (Parcel) -> Unit): Unit {
        val target = control ?: throw IOException("not connected")
        val data = Parcel.obtain(); val reply = if (oneway) null else Parcel.obtain()
        try {
            write(data)
            target.transact(code, data, reply, if (oneway) FLAG_ONEWAY else 0)
            reply?.readException()
        } finally { data.recycle(); reply?.recycle() }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            HELLO -> data.readStrongBinder()?.let(hello::complete)
            MEDIA -> listener.onPhoneMedia(playing(data.readBundle(javaClass.classLoader) ?: Bundle.EMPTY))
            ART -> listener.onPhoneArtwork(data.createByteArray() ?: ByteArray(0))
            else -> return super.onTransact(code, data, reply, flags)
        }
        return true
    }

    private fun playing(b: Bundle): NowPlaying {
        val actions = b.getLong("actions")
        fun can(action: Long, command: Command) = command.id.takeIf { actions and action != 0L }
        val title = b.getString("title") ?: b.getString("app").takeIf { b.getInt("state") == PlaybackState.STATE_PLAYING }
        val artist = b.getString("artist")
        return NowPlaying(
            state = when (b.getInt("state")) {
                PlaybackState.STATE_PLAYING -> PlayState.PLAYING
                PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> PlayState.BUFFERING
                PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED -> if (title == null) PlayState.IDLE else PlayState.PAUSED
                else -> PlayState.PAUSED
            },
            itemId = "$title/$artist", title = title, artist = artist, album = b.getString("album"),
            durationMs = b.getLong("duration").takeIf { it > 0 },
            positionMs = b.getLong("position"), positionAt = System.currentTimeMillis() - b.getLong("age"), rate = b.getFloat("speed"),
            appName = b.getString("app"),
            commands = setOfNotNull(
                can(PlaybackState.ACTION_SKIP_TO_NEXT, Command.NEXT),
                can(PlaybackState.ACTION_SKIP_TO_PREVIOUS, Command.PREVIOUS),
                can(PlaybackState.ACTION_SEEK_TO, Command.SEEK),
            ),
        )
    }

    private companion object {
        const val START = 1; const val STOP = 2; const val COMMAND = 3
        const val HELLO = 1; const val MEDIA = 2; const val ART = 3
    }
}
