package com.streamer.android.data.nas

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Discovers the active Wi-Fi LAN router gateway (e.g., 192.168.50.1 on ASUS routers,
 * 192.168.1.1, 10.0.0.1) using modern ConnectivityManager.getLinkProperties() (no location
 * permission required) and probes SMB (445) + FTP (21) ports in parallel.
 */
object RouterNetworkDiscovery {

    suspend fun discoverRouter(context: Context): RouterDiscoveryResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val detectedGateway = detectActiveGatewayIp(context)
        val candidates = buildList {
            if (!detectedGateway.isNullOrBlank()) add(detectedGateway)
            // Common ASUS stock router gateways as safe fallback if route info is hidden
            add("192.168.50.1")
            add("192.168.1.1")
            add("192.168.0.1")
        }.distinct()

        for (candidate in candidates) {
            val (smbOpen, ftpOpen) = probePortsParallel(candidate, timeoutMs = 850)
            if (smbOpen || ftpOpen) {
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                return@withContext RouterDiscoveryResult(
                    gatewayIp = candidate,
                    smbOpen = smbOpen,
                    ftpOpen = ftpOpen,
                    probeLatencyMs = elapsedMs
                )
            }
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        RouterDiscoveryResult(
            gatewayIp = detectedGateway ?: "192.168.50.1",
            smbOpen = false,
            ftpOpen = false,
            probeLatencyMs = elapsedMs
        )
    }

    suspend fun probeHostPorts(host: String, smbPort: Int = 445, ftpPort: Int = 21): Pair<Boolean, Boolean> =
        withContext(Dispatchers.IO) {
            probePortsParallel(host.trim(), smbPort, ftpPort, timeoutMs = 1_200)
        }

    private suspend fun probePortsParallel(
        host: String,
        smbPort: Int = 445,
        ftpPort: Int = 21,
        timeoutMs: Int = 900
    ): Pair<Boolean, Boolean> = coroutineScope {
        val smbDeferred = async { isTcpPortOpen(host, smbPort, timeoutMs) }
        val ftpDeferred = async { isTcpPortOpen(host, ftpPort, timeoutMs) }
        smbDeferred.await() to ftpDeferred.await()
    }

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        if (!RouterPathUtils.isValidHost(host) || port !in 1..65535) return false
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun detectActiveGatewayIp(context: Context): String? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val activeNetwork = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(activeNetwork)
            // Prefer Wi-Fi / Ethernet LAN networks
            val isLan = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            if (!isLan) return null

            val linkProps = cm.getLinkProperties(activeNetwork) ?: return null
            val defaultGateway = linkProps.routes
                .firstOrNull { route ->
                    route.isDefaultRoute && route.gateway is Inet4Address && !route.gateway!!.isAnyLocalAddress
                }
                ?.gateway
                ?.hostAddress

            if (!defaultGateway.isNullOrBlank()) return defaultGateway

            // Fallback: pick any non-loopback IPv4 gateway route
            linkProps.routes
                .mapNotNull { it.gateway as? Inet4Address }
                .firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
