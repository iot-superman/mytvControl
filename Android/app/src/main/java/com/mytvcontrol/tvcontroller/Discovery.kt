package com.mytvcontrol.tvcontroller

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address

data class FoundTv(val name: String, val ip: String)

/** 用 Android 內建的 NSD（mDNS）找開著遙控服務的 Android TV。要在主執行緒呼叫 start/stop。 */
class Discovery(context: Context) {
    private val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.DiscoveryListener? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var generation = 0

    fun start(onFound: (FoundTv) -> Unit, onError: (String) -> Unit) {
        stop()
        val current = generation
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

    fun stop() {
        synchronized(queue) { generation++; queue.clear(); resolving = false }
        listener?.let { runCatching { manager.stopServiceDiscovery(it) } }
        listener = null
    }
}
