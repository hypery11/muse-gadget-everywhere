package ai.muse.gadgeteverywhere

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A bounded mDNS browse that keeps each receiver's IPv4 address.
 *
 * Android 14 resolves from its cache at once, often while it holds only an IPv6
 * address, so there the browse follows each receiver's updates until its IPv4
 * address arrives. Older versions resolve one service at a time.
 */
@Suppress("DEPRECATION")
object CastDiscovery {
    fun discover(context: Context): JSONObject {
        val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicast = wifi?.createMulticastLock("muse-discovery")?.apply { setReferenceCounted(false); acquire() }
        val main = Handler(Looper.getMainLooper())
        val active = AtomicBoolean(true)
        val done = CountDownLatch(1)
        val found = linkedMapOf<String, JSONObject>()
        val queue = ArrayDeque<NsdServiceInfo>()
        val followed = mutableListOf<Any>()
        var resolving = false
        var failure: String? = null
        fun record(info: NsdServiceInfo, addresses: List<InetAddress>) {
            if (!active.get()) return
            val host = addresses.firstOrNull { it is Inet4Address }?.hostAddress ?: return
            val id = info.attributes["id"]?.toString(Charsets.UTF_8) ?: info.serviceName
            val name = info.attributes["fn"]?.toString(Charsets.UTF_8) ?: info.serviceName
            synchronized(found) { found[id] = JSONObject().put("id", id).put("name", name).put("host", host).put("port", info.port) }
        }
        fun resolveNext() {
            if (!active.get() || resolving || queue.isEmpty()) return
            resolving = true
            val service = queue.removeFirst()
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    resolving = false
                    resolveNext()
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    record(info, listOfNotNull(info.host))
                    resolving = false
                    resolveNext()
                }
            })
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) { done.countDown() }
            override fun onServiceFound(info: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    synchronized(followed) {
                        if (active.get() && followed.size < 50) follow(manager, info) { record(it, it.hostAddresses) }?.let { followed.add(it) }
                    }
                } else if (active.get() && queue.size < 50) { queue.add(info); resolveNext() }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { failure = "mDNS discovery failed ($code)"; done.countDown() }
            override fun onStopDiscoveryFailed(type: String, code: Int) { done.countDown() }
        }
        try {
            manager.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(7, TimeUnit.SECONDS)
            failure?.let { error(it) }
            return synchronized(found) { JSONObject().put("devices", JSONArray(found.values.toList())).put("scan_seconds", 7) }
        } finally {
            active.set(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) synchronized(followed) {
                followed.forEach { unfollow(manager, it) }
                followed.clear()
            }
            main.post { try { manager.stopServiceDiscovery(listener) } catch (_: IllegalArgumentException) {} }
            multicast?.let { if (it.isHeld) it.release() }
        }
    }

    /** Reports every update of [service] until [unfollow]; null if Android refuses to follow it. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun follow(manager: NsdManager, service: NsdServiceInfo, update: (NsdServiceInfo) -> Unit): Any? {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = update(serviceInfo)
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        return try {
            manager.registerServiceInfoCallback(service, Executor { it.run() }, callback)
            callback
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unfollow(manager: NsdManager, callback: Any) {
        try { manager.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback) } catch (_: IllegalArgumentException) {}
    }
}
