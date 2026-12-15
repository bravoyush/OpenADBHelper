package com.github.adbhelper.engine

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.github.adbhelper.ui.DeviceEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.InetAddress

class AdbDiscovery(
    context: Context,
    private val onDeviceDiscovered: (DeviceEntry) -> Unit
) {
    private val TAG = "AdbDiscovery"
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var isDiscovering = false

    private val discoveredSet = mutableSetOf<String>()

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.d(TAG, "mDNS discovery started: $serviceType")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Service found: ${serviceInfo.serviceName} type=${serviceInfo.serviceType}")
            resolveService(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Service lost: ${serviceInfo.serviceName}")
        }

        override fun onDiscoveryStopped(serviceType: String) {
            isDiscovering = false
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            isDiscovering = false
            Log.e(TAG, "Start discovery failed: $errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Stop discovery failed: $errorCode")
        }
    }

    fun start() {
        if (isDiscovering || nsdManager == null) return
        try {
            isDiscovering = true
            nsdManager.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start mDNS discovery", e)
            isDiscovering = false
        }
    }

    fun stop() {
        if (!isDiscovering || nsdManager == null) return
        try {
            isDiscovering = false
            nsdManager.stopServiceDiscovery(discoveryListener)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to stop mDNS discovery", e)
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        try {
            nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed for ${service.serviceName}: $errorCode")
                }

                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                    val host = resolvedInfo.host?.hostAddress ?: return
                    val port = resolvedInfo.port
                    if (port <= 0) return

                    val address = "$host:$port"
                    if (discoveredSet.contains(address)) return
                    discoveredSet.add(address)

                    var displayName = resolvedInfo.serviceName
                    // Clean up common prefixes like "adb-HQ60C1D069-..."
                    if (displayName.startsWith("adb-")) {
                        val parts = displayName.split("-")
                        displayName = if (parts.size >= 2) parts[1] else "Android Device"
                    }

                    val entry = DeviceEntry(
                        name = displayName,
                        address = address,
                        isDiscovered = true
                    )

                    CoroutineScope(Dispatchers.Main).launch {
                        onDeviceDiscovered(entry)
                    }
                }
            })
        } catch (e: Throwable) {
            Log.e(TAG, "Error resolving service", e)
        }
    }
}
