package cc.duo.torrent

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import java.io.Closeable

internal class Networks(
    private val manager: ConnectivityManager,
    mask: Int,
    private val roaming: Boolean,
) : Closeable {
    private val paths = arrayOfNulls<Network>(2)
    private val callbacks = mutableMapOf<Int, ConnectivityManager.NetworkCallback>()

    init {
        try {
            for (lane in 0..1) {
                if (mask and (1 shl lane) != 0) request(lane)
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun request(lane: Int) {
        val transport = if (lane == 0) TRANSPORT_WIFI else TRANSPORT_CELLULAR
        val req = NetworkRequest.Builder().addTransportType(transport)
            .addCapability(NET_CAPABILITY_INTERNET)
            .addCapability(NET_CAPABILITY_NOT_VPN)
            .build()
        // Wait for the per-UID blocked state and classify a dual-transport
        // network as cellular. A lost network never falls back to the default route.
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var candidate: Network? = null
            private var allowed = false
            private var blocked = true

            private fun update() = synchronized(paths) {
                paths[lane] = candidate.takeIf { allowed && !blocked }
            }

            override fun onAvailable(network: Network) {
                candidate = network
                allowed = false
                blocked = true
                update()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (candidate != network) return
                allowed = caps.hasCapability(NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(NET_CAPABILITY_INTERNET) &&
                    caps.hasTransport(transport) &&
                    (caps.hasTransport(TRANSPORT_CELLULAR) == (lane == 1)) &&
                    (lane == 0 || roaming || caps.hasCapability(NET_CAPABILITY_NOT_ROAMING))
                update()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (candidate != network) return
                this.blocked = blocked
                update()
            }

            override fun onLost(network: Network) {
                if (candidate != network) return
                candidate = null
                update()
            }
        }
        manager.requestNetwork(req, cb)
        callbacks[lane] = cb
    }

    fun current(lane: Int) = synchronized(paths) { paths[lane] }

    fun release(lane: Int) {
        callbacks.remove(lane)?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        synchronized(paths) { paths[lane] = null }
    }

    override fun close() {
        release(0)
        release(1)
    }
}
