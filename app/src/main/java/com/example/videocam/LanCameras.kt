package com.example.videocam

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build

/** Lets camera phones announce themselves and monitor phones find them, with no typing. */
object LanCameras {
    private const val TYPE = "_iriscam._tcp."

    private fun nsd(c: Context) = c.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /** Stops Wi-Fi power saving from delaying pictures. Release it when monitoring ends. */
    /**
     * This phone's addresses on a local wireless network: its own hotspot first, then Wi-Fi. Hotspot interfaces are
     * named ap / swlan / softap, or a second wlan (wlan1, wlan2), depending on the phone.
     */
    fun localAddresses(): List<String> = runCatching {
        fun rank(n: String) = when {
            n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> 0
            n.startsWith("wlan") -> if (n == "wlan0") 2 else 1
            else -> 9
        }
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && rank(it.name) < 9 }
            .sortedBy { rank(it.name) }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<java.net.Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    fun fastWifi(c: Context): WifiManager.WifiLock? = runCatching {
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
        (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(mode, "iriscam").apply { setReferenceCounted(false); acquire() }
    }.getOrNull()

    fun announce(c: Context, port: Int): () -> Unit {
        val info = NsdServiceInfo().apply { serviceName = "Iris ${Build.MODEL}"; serviceType = TYPE; setPort(port) }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        runCatching { nsd(c).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
        return { runCatching { nsd(c).unregisterService(listener) } }
    }

    /** Calls [found] with (name, ip, port). Android resolves one service at a time, so they are queued. */
    fun search(c: Context, found: (String, String, Int) -> Unit): () -> Unit {
        val manager = nsd(c)
        val queue = ArrayDeque<NsdServiceInfo>()
        var busy = false
        fun next() {
            if (busy) return
            val s = queue.removeFirstOrNull() ?: return
            busy = true
            fun done() { synchronized(queue) { busy = false; next() } }
            @Suppress("DEPRECATION")
            runCatching {
                manager.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, e: Int) = done()
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        i.host?.hostAddress?.let { found(i.serviceName, it, i.port) }
                        done()
                    }
                })
            }.onFailure { busy = false }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(i: NsdServiceInfo) { synchronized(queue) { queue.add(i); next() } }
            override fun onServiceLost(i: NsdServiceInfo) {}
        }
        runCatching { manager.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
        return { runCatching { manager.stopServiceDiscovery(listener) } }
    }
}
