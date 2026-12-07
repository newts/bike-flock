package local.bikeflock

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log

/**
 * Tracks Wi-Fi SSID and VPN state. Reading the SSID needs ACCESS_FINE_LOCATION, location switched on,
 * and (API 31+) FLAG_INCLUDE_LOCATION_INFO on the callback. In the background it is usually hidden
 * ("<unknown ssid>"), so the syncer also just tries each host with a quick TCP test.
 */
object NetState {
    @Volatile var ssid: String? = null; private set          // null = not on Wi-Fi
    @Volatile var ssidHidden = false; private set             // on Wi-Fi but SSID not readable
    @Volatile var vpn = false; private set
    @Volatile var onWifi = false; private set
    private var registered = false
    var onChange: (() -> Unit)? = null

    fun describe(): String = buildString {
        append(when {
            onWifi && ssid != null -> "Wi-Fi \"$ssid\""
            onWifi -> "Wi-Fi (SSID hidden: needs location on + permission)"
            else -> "no Wi-Fi"
        })
        if (vpn) append(" + VPN")
    }

    @Synchronized
    fun register(context: Context) {
        if (registered) return
        registered = true
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val cb = if (Build.VERSION.SDK_INT >= 31)
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = update(context, caps)
                override fun onLost(n: Network) = lost(context)
            }
        else object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = update(context, caps)
            override fun onLost(n: Network) = lost(context)
        }
        cm.registerDefaultNetworkCallback(cb)
        // Separately watch for any Wi-Fi network: when a VPN is the default network, the Wi-Fi underneath
        // doesn't show up in the default callback.
        val wifiReq = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val wcb = if (Build.VERSION.SDK_INT >= 31)
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = wifi(context, caps)
                override fun onLost(n: Network) { onWifi = false; ssid = null; changed(context) }
            }
        else object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = wifi(context, caps)
            override fun onLost(n: Network) { onWifi = false; ssid = null; changed(context) }
        }
        cm.registerNetworkCallback(wifiReq, wcb)
    }

    private fun update(context: Context, caps: NetworkCapabilities) {
        val wasVpn = vpn
        vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi(context, caps)
        else if (wasVpn != vpn) changed(context)
    }

    private fun wifi(context: Context, caps: NetworkCapabilities) {
        onWifi = true
        val info = if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? WifiInfo else null
        @Suppress("DEPRECATION")
        val raw = info?.ssid ?: (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid
        val clean = raw?.trim('"')
        val hidden = clean == null || clean == WifiManager.UNKNOWN_SSID.trim('<', '>') || clean == "<unknown ssid>"
        val newSsid = if (hidden) null else clean
        if (newSsid != ssid || hidden != ssidHidden) {
            ssid = newSsid; ssidHidden = hidden
            changed(context)
        }
    }

    private fun lost(context: Context) {
        vpn = false
        changed(context)
    }

    private fun changed(context: Context) {
        Log.i("bikeflock", "network: ${describe()}")
        onChange?.invoke()
        SyncWorker.kick(context, "network change")
    }
}
