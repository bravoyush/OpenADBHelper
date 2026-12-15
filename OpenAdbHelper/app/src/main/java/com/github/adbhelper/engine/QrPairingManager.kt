package com.github.adbhelper.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.random.Random

object QrPairingManager {
    private const val TAG = "QrPairingManager"
    private const val SERVICE_TYPE = "_adb-tls-pairing._tcp."

    data class QrSession(
        val bitmap: Bitmap,
        val serviceName: String,
        val password: String
    )

    fun createSession(modulePixelSize: Int = 11): QrSession {
        val randSuffix = Random.nextInt(100000, 999999)
        val serviceName = "ADB_PAIR_$randSuffix"
        val password = Random.nextInt(100000, 999999).toString()
        val payload = "WIFI:T:ADB;S:$serviceName;P:$password;;"

        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 4,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
        )

        // Generate unscaled matrix from ZXing to avoid any subpixel aliasing
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
        val matrixWidth = matrix.width
        val matrixHeight = matrix.height

        val imageWidth = matrixWidth * modulePixelSize
        val imageHeight = matrixHeight * modulePixelSize
        val bitmap = Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888)

        for (y in 0 until matrixHeight) {
            for (x in 0 until matrixWidth) {
                val color = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                val startX = x * modulePixelSize
                val startY = y * modulePixelSize
                for (dy in 0 until modulePixelSize) {
                    for (dx in 0 until modulePixelSize) {
                        bitmap.setPixel(startX + dx, startY + dy, color)
                    }
                }
            }
        }

        return QrSession(bitmap, serviceName, password)
    }

    class AutoPairListener(
        private val context: Context,
        private val session: QrSession,
        private val onPairStatus: (Boolean, String) -> Unit
    ) {
        private var nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        private var isListening = false

        private val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "mDNS discovery started for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Found service: ${serviceInfo.serviceName}, type: ${serviceInfo.serviceType}")
                if (serviceInfo.serviceType.contains("_adb-tls-pairing")) {
                    resolveAndPair(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {
                isListening = false
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isListening = false
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        fun start() {
            if (isListening || nsdManager == null) return
            try {
                isListening = true
                nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            } catch (e: Throwable) {
                isListening = false
                Log.e(TAG, "Failed to start discovery", e)
            }
        }

        fun stop() {
            if (!isListening || nsdManager == null) return
            try {
                isListening = false
                nsdManager?.stopServiceDiscovery(discoveryListener)
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to stop discovery", e)
            }
        }

        private fun resolveAndPair(serviceInfo: NsdServiceInfo) {
            try {
                nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                        Log.e(TAG, "Resolve failed: $errorCode")
                    }

                    override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                        val host = resolvedInfo.host?.hostAddress
                        val port = resolvedInfo.port
                        Log.d(TAG, "Resolved pairing target: $host:$port")
                        if (host != null && port > 0) {
                            stop()
                            CoroutineScope(Dispatchers.IO).launch {
                                val (success, msg) = AdbEngine.pair("$host:$port", session.password)
                                CoroutineScope(Dispatchers.Main).launch {
                                    onPairStatus(success, if (success) "$host:$port" else msg)
                                }
                            }
                        }
                    }
                })
            } catch (e: Throwable) {
                Log.e(TAG, "Error in resolveService", e)
            }
        }
    }
}
