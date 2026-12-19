package io.github.kev1nweng.homepodlink

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel

/**
 * 把 HomePod 列表同步给 Vector 模块，显示在系统的“媒体输出”中；协议常量与模块中的 Routes 对应。
 * 这个 Binder 只随广播交给系统界面，其他应用拿不到。
 */
class RouteLink(private val context: Context, private val controllers: () -> List<DeviceController>) : Binder() {
    private val main = Handler(Looper.getMainLooper())

    fun publish() {
        val devices = controllers().map { it.ui.value }
        context.sendToModule("ROUTES", Bundle().apply {
            putBinder("link", this@RouteLink)
            putStringArray("names", devices.map { it.name }.toTypedArray())
            putIntArray("volumes", devices.map { it.volume ?: 0 }.toIntArray())
            putIntArray("casts", devices.map { it.cast.ordinal }.toIntArray())
        })
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in SELECT..VOLUME) return super.onTransact(code, data, reply, flags)
        val name = data.readString()
        val value = data.readInt()
        main.post {
            val all = controllers()
            val target = all.firstOrNull { it.name == name }
            when (code) {
                SELECT -> {
                    all.filter { it !== target }.forEach { it.setCasting(false) }
                    target?.setCasting(true)
                }
                STOP -> all.forEach { it.setCasting(false) }
                VOLUME -> target?.setVolume(value)
            }
        }
        return true
    }

    private companion object { const val SELECT = 1; const val STOP = 2; const val VOLUME = 3 }
}
