package io.github.kev1nweng.homepodlink

import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.Executor

data class HomePod(val name: String, val host: String, val port: Int, val model: String)

/** 用系统 mDNS 查找 HomePod。所有回调和方法都在 [executor]（主线程）上执行。 */
class Discovery(
    private val nsd: NsdManager,
    private val network: Network,
    private val executor: Executor,
    private val onFound: (HomePod) -> Unit,
) {
    private var listener: NsdManager.DiscoveryListener? = null
    private val watchers = HashMap<String, NsdManager.ServiceInfoCallback>()

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) {
                Log.w(TAG, "discovery failed: $error")
                if (listener === this) listener = null
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { if (listener === this) watch(info) }
            override fun onServiceLost(info: NsdServiceInfo) { unwatch(info.serviceName) }
        }
        listener = l
        runCatching { nsd.discoverServices("_airplay._tcp", NsdManager.PROTOCOL_DNS_SD, network, executor, l) }
            .onFailure { Log.w(TAG, "discovery unavailable", it); listener = null }
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        watchers.keys.toList().forEach(::unwatch)
    }

    private fun watch(found: NsdServiceInfo) {
        val name = found.serviceName
        if (name in watchers) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(error: Int) { watchers.remove(name) }
            override fun onServiceInfoCallbackUnregistered() {}
            override fun onServiceLost() {}
            override fun onServiceUpdated(info: NsdServiceInfo) {
                val model = info.attributes["model"]?.toString(Charsets.UTF_8).orEmpty()
                if (!model.startsWith("AudioAccessory")) return
                val address = info.hostAddresses.run { firstOrNull { it is Inet4Address } ?: firstOrNull() } ?: return
                onFound(HomePod(name, address.hostAddress ?: return, info.port, model))
            }
        }
        watchers[name] = callback
        runCatching { nsd.registerServiceInfoCallback(found, executor, callback) }.onFailure { watchers.remove(name) }
    }

    private fun unwatch(name: String) {
        watchers.remove(name)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
    }

    private companion object { const val TAG = "HomePodLink" }
}
