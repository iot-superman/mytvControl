package com.mytvcontrol.tvcontroller

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors

data class FoundTv(val name: String, val ip: String)

/** 只靠連接埠找到、還不知道名字的電視。 */
const val UNNAMED_TV = "Android TV"
private const val REMOTE_PORT = 6466

/** 搜尋完要不要自動換 IP：目前的還找得到就不動；只找到一台才代填，多台讓使用者選。 */
internal fun autoPick(current: String, found: List<String>): String? =
    if (current in found) null else found.singleOrNull()

/** 同一個 /24 網段裡，除了自己以外的所有位址。 */
internal fun subnetHosts(own: String): List<String> {
    val prefix = own.substringBeforeLast('.', "")
    if (prefix.count { it == '.' } != 2) return emptyList()
    return (1..254).map { "$prefix.$it" }.filter { it != own }
}

/** 手機在 Wi-Fi 或有線網路上的 IP；行動網路和 VPN 不掃。 */
private fun lanAddresses(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { nic -> nic.isUp && listOf("wlan", "eth", "ap", "swlan").any { nic.name.startsWith(it) } }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
}.getOrDefault(emptyList())

/** 用 mDNS 和連接埠掃描找開著遙控服務的 Android TV。要在主執行緒呼叫 start/stop。 */
class Discovery(context: Context) {
    private val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.DiscoveryListener? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    @Volatile private var generation = 0

    fun start(onFound: (FoundTv) -> Unit, onError: (String) -> Unit) {
        stop()
        val current = generation
        scanPorts(current, onFound) // 有些路由器擋 mDNS，同時直接掃一次
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) =
                onError("無法搜尋（代碼 $errorCode），請直接輸入電視 IP")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(queue) { if (current == generation) queue.add(serviceInfo) }
                resolveNext(current, onFound)
            }
        }
        listener = l
        runCatching { manager.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { onError("無法搜尋，請直接輸入電視 IP") }
    }

    // 舊版 Android 同時只能解析一個服務，所以排隊處理
    @Suppress("DEPRECATION")
    private fun resolveNext(current: Int, onFound: (FoundTv) -> Unit) {
        val next = synchronized(queue) {
            if (resolving || current != generation) return
            queue.removeFirstOrNull()?.also { resolving = true } ?: return
        }
        fun finished() {
            synchronized(queue) { resolving = false }
            resolveNext(current, onFound)
        }
        manager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = finished()
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host
                if (host is Inet4Address && current == generation) {
                    onFound(FoundTv(serviceInfo.serviceName, host.hostAddress.orEmpty()))
                }
                finished()
            }
        })
    }

    private fun scanPorts(current: Int, onFound: (FoundTv) -> Unit) {
        val pool = Executors.newFixedThreadPool(48)
        for (ip in lanAddresses().flatMap(::subnetHosts).distinct()) {
            pool.execute {
                if (current != generation) return@execute
                val open = runCatching {
                    Socket().use { it.connect(InetSocketAddress(ip, REMOTE_PORT), 700) }
                }.isSuccess
                if (open && current == generation) onFound(FoundTv(UNNAMED_TV, ip))
            }
        }
        pool.shutdown()
    }

    fun stop() {
        synchronized(queue) { generation++; queue.clear(); resolving = false }
        listener?.let { runCatching { manager.stopServiceDiscovery(it) } }
        listener = null
    }
}
