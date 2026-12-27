package com.swiftdrop.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class Peer(
    val id: String,
    val name: String,
    val type: String,
    val ip: String,
    val port: Int,
    val lastSeen: Long
)

data class ReceivedItem(
    val id: String,
    val type: String, // "text" or "file"
    val sender: String,
    val text: String = "",
    val fileName: String = "",
    val fileSize: Long = 0L,
    val timestamp: String
)

data class TransferProgress(
    val active: Boolean = false,
    val direction: String = "",
    val peerName: String = "",
    val fileName: String = "",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedMBps: Double = 0.0
)

class LanEngine(
    private val context: Context,
    private val onStateChanged: () -> Unit
) {
    companion object {
        private const val DISCOVERY_PORT = 45454
        private const val PREFS_NAME = "swiftdrop_prefs"
        private const val KEY_ID = "device_id"
        private const val KEY_NAME = "device_name"
        private const val KEY_NAME_SET = "name_set"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var actualHttpPort = 45455

    val peersMap = ConcurrentHashMap<String, Peer>()
    val receivedItems = CopyOnWriteArrayList<ReceivedItem>()

    @Volatile
    var transfer: TransferProgress = TransferProgress()
        private set

    val deviceId: String = prefs.getString(KEY_ID, null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString(KEY_ID, it).apply()
    }

    var deviceName: String
        get() = prefs.getString(KEY_NAME, Build.MODEL) ?: Build.MODEL
        set(value) {
            val clean = value.trim().ifEmpty { Build.MODEL }
            prefs.edit().putString(KEY_NAME, clean).putBoolean(KEY_NAME_SET, true).apply()
            onStateChanged()
        }

    val isNameSet: Boolean
        get() = prefs.getBoolean(KEY_NAME_SET, false)

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("swiftdrop_lock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        pool.execute { runHttpServer() }
        pool.execute { runUdpListener() }
        pool.execute { runUdpBroadcaster() }
        pool.execute { runPeerCleaner() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) result.add(bcast)
                }
            }
        } catch (_: Exception) {}
        return result.toList()
    }

    private fun runUdpListener() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            udpSocket = sock
            val buf = ByteArray(2048)
            while (running.get()) {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                try {
                    val obj = JSONObject(raw)
                    if (obj.optString("app") != "swiftdrop") continue
                    val id = obj.optString("id")
                    if (id.isEmpty() || id == deviceId) continue
                    val peer = Peer(
                        id = id,
                        name = obj.optString("name", "Device"),
                        type = obj.optString("type", "pc"),
                        ip = packet.address.hostAddress ?: continue,
                        port = obj.optInt("port", 45455),
                        lastSeen = System.currentTimeMillis()
                    )
                    peersMap[id] = peer
                    onStateChanged()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun runUdpBroadcaster() {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply { broadcast = true }
            while (running.get()) {
                val payload = JSONObject().apply {
                    put("app", "swiftdrop")
                    put("id", deviceId)
                    put("name", deviceName)
                    put("type", "phone")
                    put("port", actualHttpPort)
                }.toString().toByteArray(Charsets.UTF_8)

                for (target in getBroadcastAddresses()) {
                    try {
                        sock.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                    } catch (_: Exception) {}
                }
                Thread.sleep(1500)
            }
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    private fun runPeerCleaner() {
        while (running.get()) {
            try {
                Thread.sleep(2000)
                val cutoff = System.currentTimeMillis() - 6000
                var removed = false
                for ((id, peer) in peersMap) {
                    if (peer.lastSeen < cutoff) {
                        peersMap.remove(id)
                        removed = true
                    }
                }
                if (removed) onStateChanged()
            } catch (_: Exception) {}
        }
    }

    private fun runHttpServer() {
        var srv: ServerSocket? = null
        for (p in 45455..45465) {
            try {
                srv = ServerSocket(p)
                actualHttpPort = p
                break
            } catch (_: Exception) {}
        }
        if (srv == null) {
            try {
                srv = ServerSocket(0)
                actualHttpPort = srv.localPort
            } catch (_: Exception) {
                return
            }
        }
        serverSocket = srv

        while (running.get()) {
            try {
                val client = srv.accept()
                pool.execute { handleClientSocket(client) }
            } catch (_: Exception) {}
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) baos.write(b)
            b = input.read()
        }
        return baos.toString("UTF-8")
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { sock ->
            try {
                val input = BufferedInputStream(sock.getInputStream(), 65536)
                val output = sock.getOutputStream()

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val path = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                val sender = decodeHeader(headers["x-sender-name"]).ifEmpty { "Unknown Device" }

                when (path) {
                    "/text" -> {
                        val maxRead = if (contentLength in 0..(5 * 1024 * 1024)) contentLength else 5L * 1024 * 1024
                        val baos = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var remaining = maxRead
                        while (remaining > 0) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (r == -1) break
                            baos.write(buf, 0, r)
                            remaining -= r
                        }
                        val text = baos.toString("UTF-8")
                        receivedItems.add(
                            0,
                            ReceivedItem(
                                id = UUID.randomUUID().toString(),
                                type = "text",
                                sender = sender,
                                text = text,
                                timestamp = currentTimeLabel()
                            )
                        )
                        onStateChanged()
                        sendHttpOk(output)
                    }

                    "/file" -> {
                        val rawName = decodeHeader(headers["x-file-name"]).ifEmpty {
                            "file_${System.currentTimeMillis()}"
                        }
                        val safeName = File(rawName.replace('\\', '/')).name.ifEmpty { "received_file" }
                        receiveFileStream(input, sender, safeName, contentLength)
                        sendHttpOk(output)
                    }

                    else -> {
                        output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        output.flush()
                    }
                }
            } catch (_: Exception) {
                transfer = TransferProgress(active = false)
                onStateChanged()
            }
        }
    }

    private fun receiveFileStream(
        input: BufferedInputStream,
        sender: String,
        fileName: String,
        contentLength: Long
    ) {
        var mediaUri: Uri? = null
        val outStream: OutputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SwiftDrop")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            mediaUri = uri
            context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Cannot open output stream")
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SwiftDrop")
            dir.mkdirs()
            FileOutputStream(File(dir, fileName))
        }

        val startTime = System.currentTimeMillis()
        var lastTick = 0L
        var totalWritten = 0L

        transfer = TransferProgress(true, "receiving", sender, fileName, 0, contentLength, 0.0)
        onStateChanged()

        outStream.use { out ->
            val buf = ByteArray(65536)
            var remaining = contentLength
            while (contentLength < 0 || remaining > 0) {
                val toRead = if (contentLength < 0) buf.size else minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read == -1) break
                out.write(buf, 0, read)
                totalWritten += read
                if (contentLength >= 0) remaining -= read

                val now = System.currentTimeMillis()
                if (now - lastTick >= 120) {
                    val elapsedSec = (now - startTime) / 1000.0
                    val speed = if (elapsedSec > 0.01) (totalWritten / (1024.0 * 1024.0)) / elapsedSec else 0.0
                    transfer = TransferProgress(true, "receiving", sender, fileName, totalWritten, contentLength, speed)
                    lastTick = now
                    onStateChanged()
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaUri != null) {
            val doneValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(mediaUri, doneValues, null, null)
        }

        transfer = TransferProgress(active = false)
        receivedItems.add(
            0,
            ReceivedItem(
                id = UUID.randomUUID().toString(),
                type = "file",
                sender = sender,
                fileName = fileName,
                fileSize = totalWritten,
                timestamp = currentTimeLabel()
            )
        )
        onStateChanged()
    }

    fun sendText(peer: Peer, text: String, onResult: (Boolean) -> Unit) {
        pool.execute {
            val ok = try {
                val url = URL("http://${peer.ip}:${peer.port}/text")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                }
                val bytes = text.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
            onResult(ok)
        }
    }

    fun sendFiles(peer: Peer, uris: List<Uri>, onResult: (Int, Int) -> Unit) {
        pool.execute {
            var success = 0
            for (uri in uris) {
                if (sendSingleFile(peer, uri)) success++
            }
            transfer = TransferProgress(active = false)
            onStateChanged()
            onResult(success, uris.size)
        }
    }

    private fun sendSingleFile(peer: Peer, uri: Uri): Boolean {
        val (fileName, fileSize) = queryFileInfo(uri)
        return try {
            val url = URL("http://${peer.ip}:${peer.port}/file")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 60000
                setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
                if (fileSize > 0) {
                    setFixedLengthStreamingMode(fileSize)
                } else {
                    setChunkedStreamingMode(65536)
                }
            }

            val startTime = System.currentTimeMillis()
            var lastTick = 0L
            var sent = 0L

            transfer = TransferProgress(true, "sending", peer.name, fileName, 0, fileSize, 0.0)
            onStateChanged()

            context.contentResolver.openInputStream(uri)?.use { input ->
                conn.outputStream.use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val r = input.read(buf)
                        if (r == -1) break
                        out.write(buf, 0, r)
                        sent += r

                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 120) {
                            val elapsedSec = (now - startTime) / 1000.0
                            val speed = if (elapsedSec > 0.01) (sent / (1024.0 * 1024.0)) / elapsedSec else 0.0
                            transfer = TransferProgress(true, "sending", peer.name, fileName, sent, fileSize, speed)
                            lastTick = now
                            onStateChanged()
                        }
                    }
                }
            } ?: return false

            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun queryFileInfo(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
        if (size <= 0L) {
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0) size = afd.length
                }
            } catch (_: Exception) {}
        }
        return name to size
    }

    private fun sendHttpOk(out: OutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
        out.flush()
    }

    private fun decodeHeader(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun currentTimeLabel(): String =
        SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
}
