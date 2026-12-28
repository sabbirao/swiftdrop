package com.swiftdrop.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
    val contentUri: String = "",
    val filePath: String = "",
    val timestamp: String
)

data class TransferProgress(
    val active: Boolean = false,
    val status: String = "", // "waiting", "sending", "receiving"
    val peerName: String = "",
    val fileName: String = "",
    val fileIndex: Int = 0,
    val fileTotal: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedMBps: Double = 0.0
)

class PendingTransferRequest(
    val id: String,
    val senderId: String,
    val senderName: String,
    val type: String,
    val fileName: String,
    val fileCount: Int,
    val totalSize: Long,
    val textLength: Int,
    val textPreview: String
) {
    val latch = CountDownLatch(1)
    @Volatile
    var accepted: Boolean = false
}

object EngineHolder {
    @Volatile
    private var instance: LanEngine? = null

    fun get(appContext: Context): LanEngine {
        return instance ?: synchronized(this) {
            instance ?: LanEngine(appContext.applicationContext).also { instance = it }
        }
    }
}

class LanEngine(private val context: Context) {

    companion object {
        private const val DISCOVERY_PORT = 45454
        private const val PREFS_NAME = "swiftdrop_prefs"
        private const val KEY_ID = "device_id"
        private const val KEY_NAME = "device_name"
        private const val KEY_NAME_SET = "name_set"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_TRUSTED = "trusted_peers"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var listener: (() -> Unit)? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var actualHttpPort = 45455

    val peersMap = ConcurrentHashMap<String, Peer>()
    private val lastReplyTo = ConcurrentHashMap<String, Long>()
    val receivedItems = CopyOnWriteArrayList<ReceivedItem>()
    val pendingRequests = CopyOnWriteArrayList<PendingTransferRequest>()
    private val approvedTokens = ConcurrentHashMap<String, Long>()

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
            notifyChange()
            refreshNow()
        }

    val isNameSet: Boolean
        get() = prefs.getBoolean(KEY_NAME_SET, false)

    var themeMode: String
        get() = prefs.getString(KEY_THEME, "system") ?: "system"
        set(value) {
            prefs.edit().putString(KEY_THEME, value).apply()
        }

    fun isPeerTrusted(peerId: String): Boolean {
        if (peerId.isEmpty()) return false
        val set = prefs.getStringSet(KEY_TRUSTED, emptySet()) ?: emptySet()
        return set.contains(peerId)
    }

    fun setPeerTrusted(peerId: String, trusted: Boolean) {
        if (peerId.isEmpty()) return
        val current = (prefs.getStringSet(KEY_TRUSTED, emptySet()) ?: emptySet()).toMutableSet()
        if (trusted) current.add(peerId) else current.remove(peerId)
        prefs.edit().putStringSet(KEY_TRUSTED, current).apply()
        notifyChange()
    }

    fun setStateListener(cb: (() -> Unit)?) {
        listener = cb
    }

    private fun notifyChange() {
        listener?.invoke()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) {
            refreshNow()
            return
        }

        acquireMulticastLock()
        bindHttpServer()

        pool.execute { acceptHttpLoop() }
        pool.execute { runUdpListener() }
        pool.execute { runUdpBroadcaster() }
        pool.execute { runPeerCleaner() }
    }

    fun refreshNow() {
        acquireMulticastLock()
        pool.execute {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply { broadcast = true }
                val payload = makeBeaconBytes(false)
                repeat(3) { idx ->
                    for (target in getBroadcastAddresses()) {
                        try {
                            sock.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                        } catch (_: Exception) {}
                    }
                    if (idx < 2) Thread.sleep(250)
                }
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                multicastLock = wm.createMulticastLock("swiftdrop_lock").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld != true) {
                multicastLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    fun respondToRequest(requestId: String, accept: Boolean, alwaysTrust: Boolean) {
        val req = pendingRequests.firstOrNull { it.id == requestId } ?: return
        if (accept && alwaysTrust && req.senderId.isNotEmpty()) {
            setPeerTrusted(req.senderId, true)
        }
        req.accepted = accept
        pendingRequests.remove(req)
        req.latch.countDown()
        notifyChange()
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

    private fun makeBeaconBytes(isReply: Boolean): ByteArray {
        return JSONObject().apply {
            put("app", "swiftdrop")
            put("id", deviceId)
            put("name", deviceName)
            put("type", "phone")
            put("port", actualHttpPort)
            if (isReply) put("reply", true)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun sendDirectReply(targetAddress: InetAddress) {
        pool.execute {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                val payload = makeBeaconBytes(true)
                sock.send(DatagramPacket(payload, payload.size, targetAddress, DISCOVERY_PORT))
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun runUdpListener() {
        while (running.get()) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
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
                        val ip = packet.address.hostAddress ?: continue
                        val now = System.currentTimeMillis()
                        val existed = peersMap.containsKey(id)
                        peersMap[id] = Peer(
                            id = id,
                            name = obj.optString("name", "Device"),
                            type = obj.optString("type", "pc"),
                            ip = ip,
                            port = obj.optInt("port", 45455),
                            lastSeen = now
                        )
                        val isReply = obj.optBoolean("reply", false)
                        val lastRep = lastReplyTo[id] ?: 0L
                        if (!isReply && (!existed || now - lastRep >= 3000L)) {
                            lastReplyTo[id] = now
                            sendDirectReply(packet.address)
                        }
                        notifyChange()
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                try { sock?.close() } catch (_: Exception) {}
                try { Thread.sleep(1000) } catch (_: Exception) {}
            }
        }
    }

    private fun runUdpBroadcaster() {
        while (running.get()) {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply { broadcast = true }
                while (running.get()) {
                    val payload = makeBeaconBytes(false)
                    var sentAny = false
                    for (target in getBroadcastAddresses()) {
                        try {
                            sock.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                            sentAny = true
                        } catch (_: Exception) {}
                    }
                    Thread.sleep(1200)
                    if (!sentAny) break
                }
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
            try { Thread.sleep(1000) } catch (_: Exception) {}
        }
    }

    private fun runPeerCleaner() {
        while (running.get()) {
            try {
                Thread.sleep(2000)
                val cutoff = System.currentTimeMillis() - 5000L
                var removed = false
                for ((id, peer) in peersMap) {
                    if (peer.lastSeen < cutoff) {
                        peersMap.remove(id)
                        removed = true
                    }
                }
                if (removed) notifyChange()
            } catch (_: Exception) {}
        }
    }

    private fun bindHttpServer() {
        if (serverSocket != null && serverSocket?.isClosed == false) return
        for (p in 45455..45465) {
            try {
                serverSocket = ServerSocket(p)
                actualHttpPort = p
                return
            } catch (_: Exception) {}
        }
        try {
            val s = ServerSocket(0)
            serverSocket = s
            actualHttpPort = s.localPort
        } catch (_: Exception) {}
    }

    private fun acceptHttpLoop() {
        while (running.get()) {
            try {
                val srv = serverSocket ?: run {
                    bindHttpServer()
                    Thread.sleep(1000)
                    return@run null
                } ?: continue
                val client = srv.accept()
                pool.execute { handleClientSocket(client) }
            } catch (_: Exception) {
                try { Thread.sleep(500) } catch (_: Exception) {}
            }
        }
    }

    private fun isAuthorized(senderId: String, token: String): Boolean {
        if (isPeerTrusted(senderId)) return true
        val exp = approvedTokens[token] ?: return false
        return System.currentTimeMillis() < exp
    }

    private fun issueToken(): String {
        val tok = UUID.randomUUID().toString().replace("-", "")
        approvedTokens[tok] = System.currentTimeMillis() + 15L * 60L * 1000L
        val now = System.currentTimeMillis()
        for ((k, exp) in approvedTokens) {
            if (now > exp) approvedTokens.remove(k)
        }
        return tok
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

    private fun readBodyBytes(input: BufferedInputStream, contentLength: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        if (contentLength >= 0) {
            var remaining = contentLength
            while (remaining > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (r == -1) break
                baos.write(buf, 0, r)
                remaining -= r
            }
        } else {
            while (true) {
                val r = input.read(buf)
                if (r == -1) break
                baos.write(buf, 0, r)
            }
        }
        return baos.toByteArray()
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
                val senderId = headers["x-sender-id"] ?: ""
                val senderName = decodeHeader(headers["x-sender-name"]).ifEmpty { "Unknown Device" }
                val token = headers["x-transfer-token"] ?: ""

                when (path) {
                    "/request" -> {
                        val raw = String(readBodyBytes(input, contentLength), Charsets.UTF_8)
                        val obj = JSONObject(raw)
                        val reqSenderId = obj.optString("senderId", "")
                        val reqSenderName = obj.optString("senderName", "Unknown Device")

                        if (isPeerTrusted(reqSenderId)) {
                            val tok = issueToken()
                            sendJsonOk(output, JSONObject().put("accepted", true).put("token", tok).toString())
                            return
                        }

                        val pending = PendingTransferRequest(
                            id = UUID.randomUUID().toString(),
                            senderId = reqSenderId,
                            senderName = reqSenderName,
                            type = obj.optString("type", "file"),
                            fileName = obj.optString("fileName", ""),
                            fileCount = obj.optInt("fileCount", 1),
                            totalSize = obj.optLong("totalSize", 0L),
                            textLength = obj.optInt("textLength", 0),
                            textPreview = obj.optString("textPreview", "")
                        )
                        pendingRequests.add(pending)
                        notifyChange()

                        pending.latch.await(60, TimeUnit.SECONDS)
                        pendingRequests.remove(pending)
                        notifyChange()

                        val resp = JSONObject().put("accepted", pending.accepted)
                        if (pending.accepted) resp.put("token", issueToken())
                        sendJsonOk(output, resp.toString())
                    }

                    "/text" -> {
                        if (!isAuthorized(senderId, token)) {
                            sendHttpStatus(output, "403 Forbidden", "Declined")
                            return
                        }
                        // Unlimited text size
                        val textBytes = readBodyBytes(input, contentLength)
                        val text = String(textBytes, Charsets.UTF_8)
                        receivedItems.add(
                            0,
                            ReceivedItem(
                                id = UUID.randomUUID().toString(),
                                type = "text",
                                sender = senderName,
                                text = text,
                                timestamp = currentTimeLabel()
                            )
                        )
                        notifyChange()
                        sendHttpStatus(output, "200 OK", "OK")
                    }

                    "/file" -> {
                        if (!isAuthorized(senderId, token)) {
                            sendHttpStatus(output, "403 Forbidden", "Declined")
                            return
                        }
                        val rawName = decodeHeader(headers["x-file-name"]).ifEmpty {
                            "file_${System.currentTimeMillis()}"
                        }
                        val safeName = File(rawName.replace('\\', '/')).name.ifEmpty { "received_file" }
                        val fIdx = headers["x-file-index"]?.toIntOrNull() ?: 1
                        val fTot = headers["x-file-total"]?.toIntOrNull() ?: 1
                        val ok = receiveFileStream(input, senderName, safeName, contentLength, fIdx, fTot)
                        if (ok) {
                            sendHttpStatus(output, "200 OK", "OK")
                        } else {
                            sendHttpStatus(output, "400 Bad Request", "Incomplete")
                        }
                    }

                    else -> sendHttpStatus(output, "404 Not Found", "")
                }
            } catch (_: Exception) {
                transfer = TransferProgress(active = false)
                notifyChange()
            }
        }
    }

    private fun uniqueLegacyFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..9999) {
            candidate = File(dir, "$base ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return candidate
    }

    private fun receiveFileStream(
        input: BufferedInputStream,
        sender: String,
        fileName: String,
        contentLength: Long,
        fileIndex: Int,
        fileTotal: Int
    ): Boolean {
        var mediaUri: Uri? = null
        var legacyFile: File? = null

        val outStream: OutputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SwiftDrop")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            mediaUri = uri
            context.contentResolver.openOutputStream(uri) ?: return false
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SwiftDrop")
            dir.mkdirs()
            val f = uniqueLegacyFile(dir, fileName)
            legacyFile = f
            FileOutputStream(f)
        }

        val startTime = System.currentTimeMillis()
        var lastTick = 0L
        var totalWritten = 0L

        transfer = TransferProgress(true, "receiving", sender, fileName, fileIndex, fileTotal, 0, contentLength, 0.0)
        notifyChange()

        try {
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
                        transfer = TransferProgress(true, "receiving", sender, fileName, fileIndex, fileTotal, totalWritten, contentLength, speed)
                        lastTick = now
                        notifyChange()
                    }
                }
                out.flush()
            }
        } catch (_: Exception) {
            cleanupFailedFile(mediaUri, legacyFile)
            transfer = TransferProgress(active = false)
            notifyChange()
            return false
        }

        // Strict bit-for-bit byte length check
        if (contentLength >= 0 && totalWritten != contentLength) {
            cleanupFailedFile(mediaUri, legacyFile)
            transfer = TransferProgress(active = false)
            notifyChange()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaUri != null) {
            val doneValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(mediaUri, doneValues, null, null)
        } else if (legacyFile != null) {
            MediaScannerConnection.scanFile(context, arrayOf(legacyFile.absolutePath), null, null)
        }

        transfer = TransferProgress(active = false)
        receivedItems.add(
            0,
            ReceivedItem(
                id = UUID.randomUUID().toString(),
                type = "file",
                sender = sender,
                fileName = legacyFile?.name ?: fileName,
                fileSize = totalWritten,
                contentUri = mediaUri?.toString() ?: "",
                filePath = legacyFile?.absolutePath ?: "",
                timestamp = currentTimeLabel()
            )
        )
        notifyChange()
        return true
    }

    private fun cleanupFailedFile(mediaUri: Uri?, legacyFile: File?) {
        try {
            if (mediaUri != null) context.contentResolver.delete(mediaUri, null, null)
        } catch (_: Exception) {}
        try {
            legacyFile?.delete()
        } catch (_: Exception) {}
    }

    private fun requestPermission(peer: Peer, payload: JSONObject): Pair<Boolean, String> {
        return try {
            val url = URL("http://${peer.ip}:${peer.port}/request")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 65000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return false to ""
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            obj.optBoolean("accepted", false) to obj.optString("token", "")
        } catch (_: Exception) {
            false to ""
        }
    }

    fun sendText(peer: Peer, text: String, onResult: (String) -> Unit) {
        pool.execute {
            transfer = TransferProgress(true, "waiting", peer.name, "Text message")
            notifyChange()

            val preview = if (text.length > 160) text.substring(0, 160) + "..." else text
            val reqObj = JSONObject().apply {
                put("senderId", deviceId)
                put("senderName", deviceName)
                put("type", "text")
                put("textLength", text.length)
                put("textPreview", preview)
            }
            val (accepted, token) = requestPermission(peer, reqObj)
            if (!accepted) {
                transfer = TransferProgress(active = false)
                notifyChange()
                onResult("Declined by ${peer.name}")
                return@execute
            }

            val ok = try {
                val url = URL("http://${peer.ip}:${peer.port}/text")
                val bytes = text.toByteArray(Charsets.UTF_8)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10000
                    readTimeout = 60000
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    setRequestProperty("X-Sender-Id", deviceId)
                    setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                    setRequestProperty("X-Transfer-Token", token)
                    setFixedLengthStreamingMode(bytes.size.toLong())
                }
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
            transfer = TransferProgress(active = false)
            notifyChange()
            onResult(if (ok) "Text sent to ${peer.name}" else "Failed to send text")
        }
    }

    fun sendFiles(peer: Peer, uris: List<Uri>, onResult: (String) -> Unit) {
        pool.execute {
            if (uris.isEmpty()) return@execute
            val infos = uris.map { queryFileInfo(it) }
            val totalSize = infos.sumOf { if (it.second > 0) it.second else 0L }

            transfer = TransferProgress(true, "waiting", peer.name, infos[0].first, 0, uris.size)
            notifyChange()

            val reqObj = JSONObject().apply {
                put("senderId", deviceId)
                put("senderName", deviceName)
                put("type", "file")
                put("fileName", infos[0].first)
                put("fileCount", uris.size)
                put("totalSize", totalSize)
            }
            val (accepted, token) = requestPermission(peer, reqObj)
            if (!accepted) {
                transfer = TransferProgress(active = false)
                notifyChange()
                onResult("Declined by ${peer.name}")
                return@execute
            }

            // Send every file individually, one by one, exact raw bytes
            var success = 0
            for (i in uris.indices) {
                if (sendSingleFile(peer, uris[i], infos[i].first, infos[i].second, token, i + 1, uris.size)) {
                    success++
                }
            }
            transfer = TransferProgress(active = false)
            notifyChange()
            onResult(
                if (success == uris.size) "Sent $success file(s) to ${peer.name}"
                else "Sent $success of ${uris.size} files"
            )
        }
    }

    private fun sendSingleFile(
        peer: Peer,
        uri: Uri,
        fileName: String,
        fileSize: Long,
        token: String,
        fileIndex: Int,
        fileTotal: Int
    ): Boolean {
        return try {
            val url = URL("http://${peer.ip}:${peer.port}/file")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 120000
                setRequestProperty("X-Sender-Id", deviceId)
                setRequestProperty("X-Sender-Name", URLEncoder.encode(deviceName, "UTF-8"))
                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
                setRequestProperty("X-Transfer-Token", token)
                setRequestProperty("X-File-Index", fileIndex.toString())
                setRequestProperty("X-File-Total", fileTotal.toString())
                if (fileSize >= 0) {
                    setFixedLengthStreamingMode(fileSize)
                } else {
                    setChunkedStreamingMode(65536)
                }
            }

            val startTime = System.currentTimeMillis()
            var lastTick = 0L
            var sent = 0L

            transfer = TransferProgress(true, "sending", peer.name, fileName, fileIndex, fileTotal, 0, fileSize, 0.0)
            notifyChange()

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
                            transfer = TransferProgress(true, "sending", peer.name, fileName, fileIndex, fileTotal, sent, fileSize, speed)
                            lastTick = now
                            notifyChange()
                        }
                    }
                    out.flush()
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
                    if (afd.length >= 0) size = afd.length
                }
            } catch (_: Exception) {}
        }
        return name to size
    }

    private fun sendHttpStatus(out: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sendJsonOk(out: OutputStream, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun decodeHeader(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun currentTimeLabel(): String =
        SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
}
