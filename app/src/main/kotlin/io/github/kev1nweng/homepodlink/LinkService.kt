package io.github.kev1nweng.homepodlink

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 常驻服务：连上 Wi-Fi 时查找 HomePod，亮屏时保持控制连接。
 * 有 Vector 模块时由系统界面绑定保活，不显示通知；否则作为前台服务运行，必须带一条常驻通知。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var settings: SettingsStore
    private lateinit var connectivity: ConnectivityManager
    private var network: Network? = null
    private var discovery: Discovery? = null
    private var interactive = true
    private val routes = RouteLink(this) { controllers.value }

    private val sleep = Runnable {
        interactive = false
        discovery?.stop()
        controllers.value.forEach { it.setWanted(false) }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.removeCallbacks(sleep)
            if (intent.action == Intent.ACTION_SCREEN_OFF) main.postDelayed(sleep, SLEEP_DELAY_MS)
            else if (!interactive) {
                interactive = true
                discovery?.start()
                controllers.value.forEach { it.setWanted(true) }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { if (n != network) { leave(); join(n) } }
        override fun onLost(n: Network) { if (n == network) leave() }
    }

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore.get(this)
        createChannels()
        sendToModule("KEEP", bundleOf(on = true))
        interactive = getSystemService(PowerManager::class.java).isInteractive
        registerReceiver(
            screen,
            IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) },
            RECEIVER_NOT_EXPORTED,
        )
        connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), networkCallback, main,
        )
        scope.launch {
            settings.flow.collect {
                if (!it.enabled) { sendToModule("KEEP", bundleOf(on = false)); stopSelf() } else controllers.value.forEach(DeviceController::render)
            }
        }
        // 音量连续变化时最多每 150 毫秒同步一次，最后的值总会送达。
        scope.launch {
            controllers.flatMapLatest { list ->
                if (list.isEmpty()) flowOf(emptyList())
                else combine(list.map { c -> c.ui.map { Triple(it.name, it.volume, it.cast) } }) { it.toList() }
            }.distinctUntilChanged().conflate().collect { routes.publish(); delay(150) }
        }
        onWifi.value = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (foregroundRequested(intent) || !kept) foreground()
        if (kept) stopForeground(STOP_FOREGROUND_REMOVE)
        if (intent?.action == ACTION_DISMISS) {
            controllers.value.firstOrNull { it.name == intent.getStringExtra("name") }?.dismissCard()
        }
        return START_STICKY
    }

    private fun join(n: Network) {
        Log.i(TAG, "wifi available")
        network = n
        onWifi.value = true
        discovery = Discovery(getSystemService(NsdManager::class.java), n, mainExecutor) { found ->
            if (network != n) return@Discovery
            val known = controllers.value.firstOrNull { it.name == found.name }
            if (known != null) known.updateDevice(found)
            else {
                Log.i(TAG, "found ${found.model}")
                controllers.value += DeviceController(this, found, n, settings).also { it.setWanted(interactive) }
            }
        }.also { if (interactive) it.start() }
    }

    private fun leave() {
        discovery?.stop(); discovery = null
        network = null
        onWifi.value = false
        controllers.value.forEach(DeviceController::release)
        controllers.value = emptyList()
    }

    override fun onDestroy() {
        main.removeCallbacks(sleep)
        scope.cancel()
        connectivity.unregisterNetworkCallback(networkCallback)
        unregisterReceiver(screen)
        leave()
        routes.publish()
        super.onDestroy()
    }

    // ---- 保活 ----

    private var kept = false

    private fun bundleOf(on: Boolean) = Bundle().apply { putBoolean("on", on) }

    /** startForegroundService 启动后必须调用一次 startForeground，即使随后立即撤下通知。 */
    private fun foregroundRequested(intent: Intent?) = intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true

    private fun foreground() {
        // 系统界面刚重启时可能暂时不允许；它恢复后会重新绑定。
        runCatching { startForeground(1, standby(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            .onFailure { Log.w(TAG, "foreground denied", it) }
    }

    private fun keep() {
        Log.i(TAG, "kept by system ui")
        kept = true
        routes.publish()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // 同时保持“已启动”，系统界面短暂重启时服务不会立刻销毁。
        if (settings.flow.value.enabled) runCatching { startService(Intent(this, LinkService::class.java)) }
    }

    /** 清单中的权限保证只有系统能绑定。 */
    override fun onBind(intent: Intent?): IBinder { keep(); return Binder() }
    override fun onRebind(intent: Intent?) = keep()
    override fun onUnbind(intent: Intent?): Boolean {
        kept = false
        if (settings.flow.value.enabled) foreground()
        return true
    }

    private fun createChannels() = getSystemService(NotificationManager::class.java).createNotificationChannels(
        listOf(
            NotificationChannel(CHANNEL_MEDIA, "正在播放", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false); lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
            NotificationChannel(CHANNEL_STANDBY, "后台待命", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        ),
    )

    private fun standby() = Notification.Builder(this, CHANNEL_STANDBY)
        .setSmallIcon(R.drawable.ic_speaker)
        .setContentTitle("正在留意附近的 HomePod")
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    companion object {
        private const val TAG = "HomePodLink"
        private const val SLEEP_DELAY_MS = 30_000L
        const val CHANNEL_MEDIA = "media"
        const val CHANNEL_STANDBY = "standby"
        const val ACTION_DISMISS = "dismiss"
        private const val EXTRA_FOREGROUND = "foreground"

        private val controllers = MutableStateFlow<List<DeviceController>>(emptyList())
        val devices: StateFlow<List<DeviceController>> = controllers.asStateFlow()
        private val onWifi = MutableStateFlow(false)
        val wifi: StateFlow<Boolean> = onWifi.asStateFlow()

        fun hasLocalNetwork(context: Context) = Build.VERSION.SDK_INT < 37 ||
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

        fun startIfReady(context: Context) {
            if (!SettingsStore.get(context).flow.value.enabled || !hasLocalNetwork(context)) return
            runCatching { context.startForegroundService(Intent(context, LinkService::class.java).putExtra(EXTRA_FOREGROUND, true)) }
                .onFailure { Log.w(TAG, "service start denied", it) }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = LinkService.startIfReady(context)
}
