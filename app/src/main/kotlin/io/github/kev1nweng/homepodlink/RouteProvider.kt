package io.github.kev1nweng.homepodlink

import android.content.IntentFilter
import android.media.MediaRoute2Info
import android.media.MediaRoute2ProviderService
import android.media.RouteDiscoveryPreference
import android.media.RoutingSessionInfo
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 让 HomePod 出现在 Apple Music 自己的投放列表中。系统的“媒体输出”由 Vector 模块负责，见 [RouteLink]。
 *
 * Apple Music 只列出符合 Google Cast 类别的设备，所以要带上它正在查找的类别。
 * 其他应用可能因此把 HomePod 当成真正的 Chromecast，所以只对 Apple Music 可见。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteProvider : MediaRoute2ProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val categories = MutableStateFlow<Set<String>>(emptySet())
    private var session: RoutingSessionInfo? = null // 以下仅主线程访问
    private var creating: Job? = null
    private var count = 0

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            LinkService.devices.flatMapLatest { list ->
                if (list.isEmpty()) flowOf(emptyList()) else combine(list.map { it.ui }) { it.toList() }
            }.combine(categories) { devices, wanted -> devices to wanted }.collect { (devices, wanted) -> update(devices, wanted) }
        }
    }

    override fun onDiscoveryPreferenceChanged(preference: RouteDiscoveryPreference) {
        val wanted = preference.preferredFeatures.filter { it.startsWith("com.google.android.gms.cast.CATEGORY_") }
        // 停止查找后保留原来的类别，已建立的连接不受影响。
        if (wanted.isNotEmpty()) categories.value = wanted.toSet()
    }

    private fun update(devices: List<DeviceUi>, wanted: Set<String>) {
        notifyRoutes(devices.map { route(it, wanted) })
        val current = session ?: return
        val device = devices.firstOrNull { it.name in current.selectedRoutes }
        if (device == null || device.cast == CastState.OFF) {
            session = null
            notifySessionReleased(current.id)
        } else if (device.volume != null && device.volume != current.volume) {
            session = RoutingSessionInfo.Builder(current).setVolume(device.volume).build().also(::notifySessionUpdated)
        }
    }

    private fun route(device: DeviceUi, wanted: Set<String>) = MediaRoute2Info.Builder(device.name, device.name)
        .setType(MediaRoute2Info.TYPE_REMOTE_SPEAKER)
        .addFeature(MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK)
        .apply { wanted.forEach(::addFeature) }
        .setConnectionState(
            if (session?.selectedRoutes?.contains(device.name) == true) MediaRoute2Info.CONNECTION_STATE_CONNECTED
            else MediaRoute2Info.CONNECTION_STATE_DISCONNECTED,
        )
        .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
        .setVolumeMax(100).setVolume(device.volume ?: 0)
        .setVisibilityRestricted(setOf(APPLE_MUSIC))
        // 应用内的列表用的是 androidx.mediarouter，它会丢掉缺少这些字段的设备。
        .setExtras(Bundle().apply {
            putBundle("androidx.mediarouter.media.KEY_EXTRAS", Bundle())
            putInt("androidx.mediarouter.media.KEY_DEVICE_TYPE", 2)
            putInt("androidx.mediarouter.media.KEY_PLAYBACK_TYPE", 1)
            putString("androidx.mediarouter.media.KEY_ORIGINAL_ROUTE_ID", device.name)
            putParcelableArrayList(
                "androidx.mediarouter.media.KEY_CONTROL_FILTERS",
                ArrayList(wanted.map { IntentFilter().apply { addCategory(it) } }),
            )
        })
        .build()

    override fun onCreateSession(requestId: Long, packageName: String, routeId: String, sessionHints: Bundle?) {
        scope.launch {
            val device = LinkService.devices.value.firstOrNull { it.name == routeId }
            if (packageName != APPLE_MUSIC || device == null || creating?.isActive == true) {
                return@launch notifyRequestFailed(requestId, REASON_REJECTED)
            }
            creating = scope.launch {
                LinkService.devices.value.filter { it !== device }.forEach { it.setCasting(false) }
                device.setCasting(true)
                val result = withTimeoutOrNull(CONNECT_MS) { device.ui.first { it.cast != CastState.STARTING } }
                if (result?.cast != CastState.ON) {
                    device.setCasting(false)
                    return@launch notifyRequestFailed(requestId, REASON_NETWORK_ERROR)
                }
                session?.let { notifySessionReleased(it.id) }
                Log.i(TAG, "selected in app")
                session = RoutingSessionInfo.Builder("cast-${++count}", packageName)
                    .setName(device.name)
                    .addSelectedRoute(routeId)
                    .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
                    .setVolumeMax(100).setVolume(result.volume ?: 0)
                    .build().also { notifySessionCreated(requestId, it) }
            }
        }
    }

    override fun onReleaseSession(requestId: Long, sessionId: String) {
        scope.launch {
            val current = session?.takeIf { it.id == sessionId } ?: return@launch
            session = null
            device(current)?.setCasting(false)
            notifySessionReleased(sessionId)
        }
    }

    override fun onSetRouteVolume(requestId: Long, routeId: String, volume: Int) {
        scope.launch { LinkService.devices.value.firstOrNull { it.name == routeId }?.setVolume(volume) }
    }

    override fun onSetSessionVolume(requestId: Long, sessionId: String, volume: Int) {
        scope.launch { session?.takeIf { it.id == sessionId }?.let { device(it)?.setVolume(volume) } }
    }

    private fun device(s: RoutingSessionInfo) = LinkService.devices.value.firstOrNull { it.name in s.selectedRoutes }

    // 不支持多台设备组合。
    override fun onSelectRoute(requestId: Long, sessionId: String, routeId: String) = notifyRequestFailed(requestId, REASON_INVALID_COMMAND)
    override fun onDeselectRoute(requestId: Long, sessionId: String, routeId: String) = notifyRequestFailed(requestId, REASON_INVALID_COMMAND)
    override fun onTransferToRoute(requestId: Long, sessionId: String, routeId: String) = notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "HomePodLink"
        const val APPLE_MUSIC = "com.apple.android.music"
        const val CONNECT_MS = 12_000L
    }
}
