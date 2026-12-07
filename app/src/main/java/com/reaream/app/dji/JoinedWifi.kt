package com.reaream.app.dji

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi

/**
 * Calls [onChange] on the main thread with the name of the Wi-Fi network the phone has joined, or null.
 * The name needs the location permission and location turned on; without them it stays null.
 * Returns the function that stops watching.
 */
fun watchJoinedWifiSsid(context: Context, onChange: (String?) -> Unit): () -> Unit {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return {}
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    val ssids = linkedMapOf<Network, String>()
    // The phone's own hotspot is also a Wi-Fi network, without internet and without a name.
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    val onCapabilities = { network: Network, capabilities: NetworkCapabilities ->
        val ssid = cleanSsid(ssidOf(capabilities, wifi))
        if (ssid != null) ssids[network] = ssid else ssids.remove(network)
        onChange(ssids.values.firstOrNull())
    }
    val onLost = { network: Network ->
        ssids.remove(network)
        onChange(ssids.values.firstOrNull())
    }
    val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        LocationInfoCallback(onCapabilities, onLost)
    } else {
        PlainCallback(onCapabilities, onLost)
    }
    try {
        connectivity.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper()))
    } catch (_: RuntimeException) {
        return {}
    }
    return { runCatching { connectivity.unregisterNetworkCallback(callback) } }
}

// Android 12+ leaves the network name out unless the callback asks for location info.
@RequiresApi(Build.VERSION_CODES.S)
private class LocationInfoCallback(
    private val capabilities: (Network, NetworkCapabilities) -> Unit,
    private val lost: (Network) -> Unit,
) : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
        capabilities(network, networkCapabilities)

    override fun onLost(network: Network) = lost(network)
}

private class PlainCallback(
    private val capabilities: (Network, NetworkCapabilities) -> Unit,
    private val lost: (Network) -> Unit,
) : ConnectivityManager.NetworkCallback() {
    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
        capabilities(network, networkCapabilities)

    override fun onLost(network: Network) = lost(network)
}

private fun ssidOf(capabilities: NetworkCapabilities, wifi: WifiManager?): String? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (capabilities.transportInfo as? WifiInfo)?.ssid
    } else {
        @Suppress("DEPRECATION")
        runCatching { wifi?.connectionInfo?.ssid }.getOrNull()
    }

/** Android quotes a readable name and reports "<unknown ssid>" for one it hides. */
internal fun cleanSsid(raw: String?): String? {
    if (raw == null || raw == WifiManager.UNKNOWN_SSID) return null
    val name = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else return null
    return name.ifEmpty { null }
}
