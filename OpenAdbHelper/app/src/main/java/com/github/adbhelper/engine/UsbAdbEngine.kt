package com.github.adbhelper.engine

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

/**
 * Pure-Kotlin ADB over USB Host (OTG) transport for Type-C to Type-C debugging.
 * Implements the ADB USB wire protocol (CNXN, AUTH, OPEN, OKAY, WRTE, CLSE) + sync + TCP forwarders
 * using Android's UsbManager without requiring root.
 */
object UsbAdbEngine {

    private const val TAG = "UsbAdbEngine"
    private const val ACTION_USB_PERMISSION = "com.github.adbhelper.USB_PERMISSION"

    private const val ADB_CLASS = 255
    private const val ADB_SUBCLASS = 66
    private const val ADB_PROTOCOL = 1

    private const val A_SYNC = 0x434e5953
    private const val A_CNXN = 0x4e584e43
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_AUTH = 0x48545541

    private const val ADB_VERSION = 0x01000000
    private const val MAX_PAYLOAD_DEFAULT = 256 * 1024

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    )

    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var connectedDeviceLabel: String = ""
        private set

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var maxPayload: Int = MAX_PAYLOAD_DEFAULT

    private val writeLock = Any()
    private val nextLocalId = AtomicInteger(1)
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    private val streams = ConcurrentHashMap<Int, UsbAdbStream>()
    private val forwarders = ConcurrentHashMap<Int, ServerSocket>()

    @Volatile private var handshakeDeferred: CompletableDeferred<Pair<Boolean, String>>? = null
    @Volatile private var sentPublicKey = false

    data class AdbUsbEndpointPair(
        val device: UsbDevice,
        val iface: UsbInterface,
        val inEp: UsbEndpoint,
        val outEp: UsbEndpoint
    )

    fun findAdbDevice(context: Context): AdbUsbEndpointPair? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        for (device in usbManager.deviceList.values) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == ADB_CLASS &&
                    iface.interfaceSubclass == ADB_SUBCLASS &&
                    iface.interfaceProtocol == ADB_PROTOCOL
                ) {
                    var inEp: UsbEndpoint? = null
                    var outEp: UsbEndpoint? = null
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                            else if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
                        }
                    }
                    if (inEp != null && outEp != null) {
                        return AdbUsbEndpointPair(device, iface, inEp, outEp)
                    }
                }
            }
        }
        return null
    }

    private suspend fun ensurePermission(context: Context, usbManager: UsbManager, device: UsbDevice): Boolean {
        if (usbManager.hasPermission(device)) return true
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == ACTION_USB_PERMISSION) {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    deferred.complete(granted)
                }
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.applicationContext.registerReceiver(receiver, filter)
        }
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(context.packageName)
            }
            val pi = PendingIntent.getBroadcast(context.applicationContext, 0, permIntent, flags)
            usbManager.requestPermission(device, pi)
            return withTimeoutOrNull(30_000L) { deferred.await() } ?: false
        } finally {
            try { context.applicationContext.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
    }

    suspend fun connect(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        disconnect()
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return@withContext Pair(false, "USB Host not supported on this device")

        val pair = findAdbDevice(context)
            ?: return@withContext Pair(false, "No USB debugging device found. Check Type-C cable & USB Debugging on target.")

        if (!ensurePermission(context, usbManager, pair.device)) {
            return@withContext Pair(false, "USB permission denied")
        }

        val conn = usbManager.openDevice(pair.device)
            ?: return@withContext Pair(false, "Failed to open USB device")

        if (!conn.claimInterface(pair.iface, true)) {
            conn.close()
            return@withContext Pair(false, "Failed to claim ADB USB interface (another app may hold it)")
        }

        connection = conn
        usbInterface = pair.iface
        epIn = pair.inEp
        epOut = pair.outEp
        maxPayload = MAX_PAYLOAD_DEFAULT
        sentPublicKey = false

        // Drain any stale USB bulk-IN packets from a previous disconnected session so reconnecting doesn't require replugging
        val drainBuf = ByteArray(4096)
        for (i in 0 until 4) {
            val drained = conn.bulkTransfer(pair.inEp, drainBuf, drainBuf.size, 40)
            if (drained <= 0) break
        }

        running.set(true)

        val deferred = CompletableDeferred<Pair<Boolean, String>>()
        handshakeDeferred = deferred

        startReaderLoop(context)

        try {
            val banner = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,fixed_push_symlink_timestamp,abb_exec,remount_shell,track_app,sendrecv_v2,sendrecv_v2_brotli,sendrecv_v2_lz4,sendrecv_v2_zstd,sendrecv_v2_dry_run_send\u0000"
            sendPacket(A_CNXN, ADB_VERSION, MAX_PAYLOAD_DEFAULT, banner.toByteArray(Charsets.UTF_8))

            val res = withTimeoutOrNull(45_000L) { deferred.await() }
            if (res == null) {
                disconnect()
                return@withContext Pair(false, "USB ADB handshake timed out (check 'Allow USB debugging' prompt on phone)")
            }
            if (!res.first) {
                disconnect()
                return@withContext res
            }
            isConnected = true
            connectedDeviceLabel = pair.device.productName?.takeIf { it.isNotBlank() } ?: "USB Device"
            Pair(true, res.second)
        } catch (e: Exception) {
            disconnect()
            Pair(false, "USB connect error: ${e.message}")
        }
    }

    fun disconnect() {
        running.set(false)
        isConnected = false
        connectedDeviceLabel = ""
        handshakeDeferred?.let { if (!it.isCompleted) it.complete(Pair(false, "Disconnected")) }
        handshakeDeferred = null

        forwarders.values.forEach { ss ->
            try { ss.close() } catch (_: Exception) {}
        }
        forwarders.clear()

        streams.values.forEach { it.markClosed() }
        streams.clear()

        try { readerThread?.interrupt() } catch (_: Exception) {}
        readerThread = null

        try {
            usbInterface?.let { connection?.releaseInterface(it) }
        } catch (_: Exception) {}
        try { connection?.close() } catch (_: Exception) {}
        connection = null
        usbInterface = null
        epIn = null
        epOut = null
    }

    private fun startReaderLoop(context: Context) {
        readerThread = Thread {
            val (privKey, pubKeyBytes) = loadOrGenerateKeyPair(context)
            while (running.get()) {
                val pkt = readPacket() ?: break
                when (pkt.command) {
                    A_AUTH -> {
                        if (pkt.arg0 == AUTH_TOKEN) {
                            if (!sentPublicKey) {
                                val sig = signAdbToken(privKey, pkt.payload)
                                if (sig != null) {
                                    sendPacket(A_AUTH, AUTH_SIGNATURE, 0, sig)
                                    sentPublicKey = true
                                } else {
                                    sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pubKeyBytes)
                                    sentPublicKey = true
                                }
                            } else {
                                sendPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pubKeyBytes)
                            }
                        }
                    }
                    A_CNXN -> {
                        maxPayload = pkt.arg1.coerceIn(4096, 1024 * 1024)
                        val info = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                        handshakeDeferred?.complete(Pair(true, info))
                    }
                    A_OKAY -> {
                        val remoteId = pkt.arg0
                        val localId = pkt.arg1
                        streams[localId]?.onOkay(remoteId)
                    }
                    A_WRTE -> {
                        val remoteId = pkt.arg0
                        val localId = pkt.arg1
                        val stream = streams[localId]
                        if (stream != null) {
                            stream.onWrite(pkt.payload)
                            sendPacket(A_OKAY, localId, remoteId, ByteArray(0))
                        } else {
                            sendPacket(A_CLSE, localId, remoteId, ByteArray(0))
                        }
                    }
                    A_CLSE -> {
                        val localId = pkt.arg1
                        streams.remove(localId)?.markClosed()
                    }
                }
            }
            if (running.get()) {
                Log.w(TAG, "USB reader loop ended unexpectedly")
                disconnect()
            }
        }.apply { isDaemon = true; name = "UsbAdbReader"; start() }
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    private fun readPacket(): AdbPacket? {
        val conn = connection ?: return null
        val inEp = epIn ?: return null
        val hdrBuf = ByteArray(24)
        var read = 0
        while (read < 24 && running.get()) {
            val n = conn.bulkTransfer(inEp, hdrBuf, read, 24 - read, 1000)
            if (n > 0) {
                read += n
            } else if (n < 0) {
                // Timeout (-1) is normal while idle; check running flag
                continue
            }
        }
        if (read < 24) return null

        val bb = ByteBuffer.wrap(hdrBuf).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val dataLen = bb.int
        bb.int // dataCheck
        val magic = bb.int
        if (magic != cmd.inv()) {
            Log.e(TAG, "Invalid ADB packet magic")
            return null
        }

        val payload = if (dataLen > 0) ByteArray(dataLen) else ByteArray(0)
        var pRead = 0
        while (pRead < dataLen && running.get()) {
            val chunk = minOf(dataLen - pRead, 16384)
            val n = conn.bulkTransfer(inEp, payload, pRead, chunk, 5000)
            if (n > 0) {
                pRead += n
            } else if (n < 0) {
                return null
            }
        }
        return AdbPacket(cmd, arg0, arg1, payload)
    }

    private fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val conn = connection ?: return
        val outEp = epOut ?: return
        var sum = 0
        for (b in payload) {
            sum += (b.toInt() and 0xFF)
        }
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(payload.size)
            putInt(sum)
            putInt(command.inv())
        }.array()

        synchronized(writeLock) {
            if (!running.get()) return
            var sent = 0
            while (sent < hdr.size) {
                val n = conn.bulkTransfer(outEp, hdr, sent, hdr.size - sent, 5000)
                if (n <= 0) break
                sent += n
            }
            if (payload.isNotEmpty()) {
                var pSent = 0
                val usbChunkMax = 16384 // Android usbfs bulkTransfer buffer limit
                while (pSent < payload.size) {
                    val chunk = minOf(payload.size - pSent, minOf(maxPayload, usbChunkMax))
                    val n = conn.bulkTransfer(outEp, payload, pSent, chunk, 5000)
                    if (n <= 0) {
                        Log.w(TAG, "USB bulkTransfer write failed: n=$n pSent=$pSent/${payload.size}")
                        break
                    }
                    pSent += n
                }
            }
        }
    }

    class UsbAdbStream(val localId: Int) {
        @Volatile var remoteId: Int = 0
        @Volatile var closed: Boolean = false
        private val openLatch = CompletableDeferred<Boolean>()
        private val writeAckQueue = LinkedBlockingQueue<Boolean>()
        private val incomingQueue = LinkedBlockingQueue<ByteArray>()
        private var currentChunk: ByteArray? = null
        private var currentOffset = 0

        fun onOkay(rId: Int) {
            if (remoteId == 0) {
                remoteId = rId
                openLatch.complete(true)
            } else {
                writeAckQueue.offer(true)
            }
        }

        fun onWrite(data: ByteArray) {
            if (!closed && data.isNotEmpty()) {
                incomingQueue.offer(data)
            }
        }

        fun markClosed() {
            closed = true
            if (!openLatch.isCompleted) openLatch.complete(false)
            writeAckQueue.offer(false)
            incomingQueue.offer(ByteArray(0))
        }

        suspend fun awaitOpen(timeoutMs: Long = 10_000L): Boolean {
            return withTimeoutOrNull(timeoutMs) { openLatch.await() } ?: false
        }

        fun write(data: ByteArray) {
            var offset = 0
            while (offset < data.size && !closed && running.get()) {
                val chunkLen = minOf(data.size - offset, maxPayload)
                val slice = data.copyOfRange(offset, offset + chunkLen)
                sendPacket(A_WRTE, localId, remoteId, slice)
                val ack = writeAckQueue.poll(10, TimeUnit.SECONDS)
                if (ack != true) break
                offset += chunkLen
            }
        }

        fun readChunk(timeoutMs: Long = 30_000L): ByteArray? {
            if (closed && incomingQueue.isEmpty()) return null
            val data = if (timeoutMs <= 0) {
                incomingQueue.take()
            } else {
                incomingQueue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
            }
            return if (data.isEmpty() && closed) null else data
        }

        fun readExact(len: Int): ByteArray? {
            val out = ByteArray(len)
            var filled = 0
            while (filled < len) {
                if (currentChunk == null || currentOffset >= currentChunk!!.size) {
                    val next = readChunk(15_000L) ?: return null
                    currentChunk = next
                    currentOffset = 0
                }
                val chunk = currentChunk!!
                val copyLen = minOf(len - filled, chunk.size - currentOffset)
                System.arraycopy(chunk, currentOffset, out, filled, copyLen)
                filled += copyLen
                currentOffset += copyLen
            }
            return out
        }

        fun close() {
            if (!closed) {
                val rId = remoteId
                markClosed()
                streams.remove(localId)
                if (rId != 0 && running.get()) {
                    sendPacket(A_CLSE, localId, rId, ByteArray(0))
                }
            }
        }
    }

    suspend fun openStream(destination: String): UsbAdbStream? = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext null
        val localId = nextLocalId.getAndIncrement()
        val stream = UsbAdbStream(localId)
        streams[localId] = stream
        val destBytes = (destination.trimEnd('\u0000') + "\u0000").toByteArray(Charsets.UTF_8)
        sendPacket(A_OPEN, localId, 0, destBytes)
        if (!stream.awaitOpen(10_000L)) {
            streams.remove(localId)
            return@withContext null
        }
        stream
    }

    suspend fun shell(cmd: String, timeoutSec: Long = 25): String = withContext(Dispatchers.IO) {
        val stream = openStream("shell:$cmd") ?: return@withContext "Error: USB ADB stream open failed"
        val out = ByteArrayOutputStream()
        try {
            val deadline = if (timeoutSec > 0) System.currentTimeMillis() + timeoutSec * 1000L else Long.MAX_VALUE
            while (running.get()) {
                val rem = if (timeoutSec > 0) (deadline - System.currentTimeMillis()).coerceAtLeast(1L) else 0L
                if (timeoutSec > 0 && System.currentTimeMillis() >= deadline) break
                val chunk = stream.readChunk(rem) ?: break
                out.write(chunk)
            }
        } finally {
            stream.close()
        }
        String(out.toByteArray(), Charsets.UTF_8).trim()
    }

    suspend fun tcpip(port: Int): String = withContext(Dispatchers.IO) {
        val stream = openStream("tcpip:$port") ?: return@withContext "Error: Failed to open tcpip stream"
        val out = ByteArrayOutputStream()
        try {
            while (running.get()) {
                val chunk = stream.readChunk(5000L) ?: break
                out.write(chunk)
            }
        } finally {
            stream.close()
        }
        String(out.toByteArray(), Charsets.UTF_8).trim()
    }

    suspend fun forward(localSpec: String, remoteSpec: String): String = withContext(Dispatchers.IO) {
        if (!localSpec.startsWith("tcp:")) return@withContext "Error: Unsupported local forward spec $localSpec"
        val port = localSpec.removePrefix("tcp:").toIntOrNull()
            ?: return@withContext "Error: Invalid port $localSpec"

        forwarders.remove(port)?.let { try { it.close() } catch (_: Exception) {} }

        try {
            val serverSocket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
            forwarders[port] = serverSocket
            Thread {
                while (running.get() && !serverSocket.isClosed) {
                    val client: Socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        bridgeSocketToUsb(client, remoteSpec)
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; name = "UsbForward_$port"; start() }
            "$port"
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    private fun bridgeSocketToUsb(client: Socket, remoteSpec: String) {
        val localId = nextLocalId.getAndIncrement()
        val stream = UsbAdbStream(localId)
        streams[localId] = stream
        val destBytes = (remoteSpec.trimEnd('\u0000') + "\u0000").toByteArray(Charsets.UTF_8)
        sendPacket(A_OPEN, localId, 0, destBytes)

        val opened = kotlinx.coroutines.runBlocking { stream.awaitOpen(10_000L) }
        if (!opened) {
            streams.remove(localId)
            try { client.close() } catch (_: Exception) {}
            return
        }

        // USB -> TCP Socket
        val usbToTcp = Thread {
            try {
                val out = client.getOutputStream()
                while (running.get() && !client.isClosed) {
                    val chunk = stream.readChunk(0L) ?: break
                    out.write(chunk)
                    out.flush()
                }
            } catch (_: Exception) {
            } finally {
                try { client.close() } catch (_: Exception) {}
                stream.close()
            }
        }.apply { isDaemon = true; start() }

        // TCP Socket -> USB
        try {
            val inp = client.getInputStream()
            val buf = ByteArray(65536)
            while (running.get() && !client.isClosed && !stream.closed) {
                val n = inp.read(buf)
                if (n <= 0) break
                stream.write(buf.copyOf(n))
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
            stream.close()
            try { usbToTcp.interrupt() } catch (_: Exception) {}
        }
    }

    suspend fun push(localPath: String, remotePath: String): Boolean = withContext(Dispatchers.IO) {
        val file = File(localPath)
        if (!file.exists()) return@withContext false
        val stream = openStream("sync:") ?: return@withContext false
        try {
            val remoteSpec = "$remotePath,33206".toByteArray(Charsets.UTF_8)
            val sendHdr = ByteBuffer.allocate(8 + remoteSpec.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("SEND".toByteArray(Charsets.US_ASCII))
                putInt(remoteSpec.size)
                put(remoteSpec)
            }.array()
            stream.write(sendHdr)

            val buf = ByteArray(65536)
            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    val dataPkt = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put("DATA".toByteArray(Charsets.US_ASCII))
                        putInt(n)
                        put(buf, 0, n)
                    }.array()
                    stream.write(dataPkt)
                }
            }

            val mtime = (file.lastModified() / 1000L).toInt()
            val donePkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("DONE".toByteArray(Charsets.US_ASCII))
                putInt(mtime)
            }.array()
            stream.write(donePkt)

            val resp = stream.readExact(8) ?: return@withContext false
            val id = String(resp, 0, 4, Charsets.US_ASCII)
            id == "OKAY"
        } catch (e: Exception) {
            Log.e(TAG, "USB push failed", e)
            false
        } finally {
            stream.close()
        }
    }

    suspend fun pull(remotePath: String, localPath: String): Boolean = withContext(Dispatchers.IO) {
        val stream = openStream("sync:") ?: return@withContext false
        try {
            val pathBytes = remotePath.toByteArray(Charsets.UTF_8)
            val recvHdr = ByteBuffer.allocate(8 + pathBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RECV".toByteArray(Charsets.US_ASCII))
                putInt(pathBytes.size)
                put(pathBytes)
            }.array()
            stream.write(recvHdr)

            val outFile = File(localPath)
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos ->
                while (true) {
                    val hdr = stream.readExact(8) ?: return@withContext false
                    val id = String(hdr, 0, 4, Charsets.US_ASCII)
                    val len = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    when (id) {
                        "DATA" -> {
                            if (len > 0) {
                                val data = stream.readExact(len) ?: return@withContext false
                                fos.write(data)
                            }
                        }
                        "DONE" -> return@withContext true
                        "FAIL" -> return@withContext false
                        else -> return@withContext false
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "USB pull failed", e)
            false
        } finally {
            stream.close()
        }
    }

    private fun loadOrGenerateKeyPair(context: Context): Pair<PrivateKey, ByteArray> {
        val androidDir = File(context.filesDir, ".android").apply { mkdirs() }
        val privFile = File(androidDir, "adbkey")
        val pubFile = File(androidDir, "adbkey.pub")

        if (privFile.exists() && pubFile.exists()) {
            try {
                val pem = privFile.readText()
                val base64Body = pem
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("\\s".toRegex(), "")
                if (base64Body.isNotEmpty() && !pem.contains("BEGIN RSA PRIVATE KEY")) {
                    val der = Base64.decode(base64Body, Base64.DEFAULT)
                    val kf = KeyFactory.getInstance("RSA")
                    val priv = kf.generatePrivate(PKCS8EncodedKeySpec(der))
                    val pubText = (pubFile.readText().trim() + "\u0000").toByteArray(Charsets.UTF_8)
                    return Pair(priv, pubText)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not reuse existing adbkey, generating fresh keypair", e)
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()

        val pkcs8B64 = Base64.encodeToString(kp.private.encoded, Base64.DEFAULT).trim()
        privFile.writeText("-----BEGIN PRIVATE KEY-----\n$pkcs8B64\n-----END PRIVATE KEY-----\n")

        val adbPubStruct = encodeAdbPublicKey(kp.public as RSAPublicKey)
        val pubLine = "${Base64.encodeToString(adbPubStruct, Base64.NO_WRAP)} ADB Helper"
        pubFile.writeText("$pubLine\n")

        return Pair(kp.private, "$pubLine\u0000".toByteArray(Charsets.UTF_8))
    }

    private fun signAdbToken(privateKey: PrivateKey, token: ByteArray): ByteArray? {
        return try {
            val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
            System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
            System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, privateKey)
            cipher.doFinal(digestInfo)
        } catch (e: Exception) {
            Log.e(TAG, "Token sign failed", e)
            null
        }
    }

    private fun encodeAdbPublicKey(pub: RSAPublicKey): ByteArray {
        val modWords = 64 // 2048 bits / 32
        val n = pub.modulus
        val r = BigInteger.ONE.shiftLeft(2048)
        val rr = r.multiply(r).mod(n)
        val n0inv = n.modInverse(BigInteger.ONE.shiftLeft(32)).negate().intValueExact()

        val buf = ByteBuffer.allocate(4 + 4 + modWords * 4 + modWords * 4 + 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(modWords)
        buf.putInt(n0inv)
        putBigIntLittleEndianWords(buf, n, modWords)
        putBigIntLittleEndianWords(buf, rr, modWords)
        buf.putInt(pub.publicExponent.intValueExact())
        return buf.array()
    }

    private fun putBigIntLittleEndianWords(buf: ByteBuffer, value: BigInteger, words: Int) {
        var v = value
        val mask = BigInteger.valueOf(0xFFFFFFFFL)
        for (i in 0 until words) {
            buf.putInt(v.and(mask).toInt())
            v = v.shiftRight(32)
        }
    }
}
