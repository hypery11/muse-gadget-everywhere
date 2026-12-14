package ai.muse.gadgeteverywhere

import android.content.Context
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.net.Uri

/** The Wi-Fi/system HTTP proxy, as the environment variables the Python SDK reads. */
object ProxyEnv {
    private fun info(context: Context): ProxyInfo? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return try {
            // The default proxy includes a global one (settings, device management)
            // that the active network's link properties don't carry.
            manager.defaultProxy
        } catch (_: RuntimeException) { null }
    }

    /** True when the network is configured with a proxy auto-config script, which we can't follow. */
    fun usesPac(context: Context): Boolean {
        val proxy = info(context) ?: return false
        return proxy.pacFileUrl != Uri.EMPTY
    }

    /** The proxy URL and no_proxy list; both empty when there is none or only a PAC script. */
    fun current(context: Context): Pair<String, String> {
        val proxy = info(context) ?: return "" to ""
        if (usesPac(context) || proxy.host.isNullOrEmpty()) return "" to ""
        val host = if (proxy.host.contains(':')) "[${proxy.host}]" else proxy.host
        return "http://$host:${proxy.port}" to proxy.exclusionList.joinToString(",")
    }
}
