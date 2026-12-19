package io.github.kev1nweng.homepodlink

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Settings(
    val enabled: Boolean = true,
    val volumeKeys: Boolean = true,
    val showPaused: Boolean = false,
    /** 投放时声音相对画面的微调（毫秒），负数表示声音提前。 */
    val avOffset: Int = 0,
)

class SettingsStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(
        Settings(
            prefs.getBoolean("enabled", true),
            prefs.getBoolean("volumeKeys", true),
            prefs.getBoolean("showPaused", false),
            prefs.getInt("avTrim", 0),
        ),
    )
    val flow: StateFlow<Settings> = state.asStateFlow()

    fun update(value: Settings) {
        prefs.edit()
            .putBoolean("enabled", value.enabled)
            .putBoolean("volumeKeys", value.volumeKeys)
            .putBoolean("showPaused", value.showPaused)
            .remove("avOffset").putInt("avTrim", value.avOffset)
            .apply()
        state.value = value
    }

    companion object {
        @Volatile private var instance: SettingsStore? = null
        fun get(context: Context): SettingsStore = instance ?: synchronized(this) {
            instance ?: SettingsStore(context.applicationContext).also { instance = it }
        }
    }
}
