package com.swiftdrop.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var engine: LanEngine
    private var selectedPeerForFiles: Peer? = null

    private lateinit var namePillText: TextView
    private lateinit var ipSubtitle: TextView
    private lateinit var transferCard: LinearLayout
    private lateinit var transferTitle: TextView
    private lateinit var transferStats: TextView
    private lateinit var transferProgress: ProgressBar
    private lateinit var peersContainer: LinearLayout
    private lateinit var receivedContainer: LinearLayout

    private var lastPeersSig = ""
    private var lastRecvSig = ""

    private val bgCol = Color.parseColor("#0D0F12")
    private val surfaceCol = Color.parseColor("#151921")
    private val borderCol = Color.parseColor("#252C38")
    private val textCol = Color.parseColor("#EEF2F6")
    private val mutedCol = Color.parseColor("#8B95A5")
    private val accentCol = Color.parseColor("#3B82F6")
    private val greenCol = Color.parseColor("#10B981")

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val peer = selectedPeerForFiles ?: return@registerForActivityResult
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        engine.sendFiles(peer, uris) { ok, total ->
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok == total) "Sent $ok file(s) to ${peer.name}" else "Sent $ok of $total files",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 16 mandatory edge-to-edge handling with clean dark system bar icons
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        engine = LanEngine(this) {
            runOnUiThread { refreshUI() }
        }

        val root = buildUI()
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left + dp(18), bars.top + dp(14), bars.right + dp(18), bars.bottom + dp(18))
            insets
        }

        engine.start()
        refreshUI()

        if (!engine.isNameSet) {
            showEditNameDialog()
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }

    private fun buildUI(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgCol)
            isFillViewport = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = "SwiftDrop"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
        }
        ipSubtitle = TextView(this).apply {
            text = "Local Wi-Fi & Ethernet"
            textSize = 12f
            setTextColor(mutedCol)
        }
        titleCol.addView(title)
        titleCol.addView(ipSubtitle)

        val namePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable()
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { showEditNameDialog() }
        }
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(greenCol)
            }
        }
        namePillText = TextView(this).apply {
            textSize = 13f
            setTextColor(textCol)
            setTypeface(null, Typeface.BOLD)
        }
        val editHint = TextView(this).apply {
            text = "  Edit"
            textSize = 11f
            setTextColor(accentCol)
            setTypeface(null, Typeface.BOLD)
        }
        namePill.addView(dot)
        namePill.addView(namePillText)
        namePill.addView(editHint)

        header.addView(titleCol)
        header.addView(namePill)
        content.addView(header)

        // Active transfer card
        transferCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(accentCol)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        transferTitle = TextView(this).apply {
            textSize = 13f
            setTextColor(textCol)
            setTypeface(null, Typeface.BOLD)
        }
        transferStats = TextView(this).apply {
            textSize = 12f
            setTextColor(mutedCol)
            setPadding(0, dp(2), 0, dp(8))
        }
        transferProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        transferCard.addView(transferTitle)
        transferCard.addView(transferStats)
        transferCard.addView(transferProgress)
        content.addView(transferCard)

        // Nearby Devices
        content.addView(sectionLabel("NEARBY DEVICES"))
        peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }
        content.addView(peersContainer)

        // Received Feed
        content.addView(sectionLabel("RECEIVED"))
        receivedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(receivedContainer)

        scroll.addView(content)
        return scroll
    }

    private fun refreshUI() {
        namePillText.text = engine.deviceName
        val ip = engine.getLocalIpAddress()
        ipSubtitle.text = if (ip.isNotEmpty()) "LAN IP: $ip" else "Connect to Wi-Fi"

        // Update transfer bar
        val t = engine.transfer
        if (t.active) {
            transferCard.visibility = View.VISIBLE
            val dir = if (t.direction == "sending") "Sending to" else "Receiving from"
            transferTitle.text = "$dir ${t.peerName}: ${t.fileName}"
            val pct = if (t.bytesTotal > 0) ((t.bytesDone * 100) / t.bytesTotal).toInt().coerceIn(0, 100) else 0
            transferProgress.isIndeterminate = t.bytesTotal <= 0
            transferProgress.progress = pct
            transferStats.text = String.format(Locale.US, "%d%%  •  %.1f MB/s", pct, t.speedMBps)
        } else {
            transferCard.visibility = View.GONE
        }

        // Update peers
        val peers = engine.peersMap.values.sortedBy { it.name.lowercase(Locale.ROOT) }
        val peersSig = peers.joinToString("|") { "${it.id}:${it.name}:${it.ip}:${it.port}" }
        if (peersSig != lastPeersSig) {
            lastPeersSig = peersSig
            peersContainer.removeAllViews()
            if (peers.isEmpty()) {
                peersContainer.addView(emptyCard("Searching your Wi-Fi & Ethernet network...\nOpen SwiftDrop on your PC or another phone."))
            } else {
                peers.forEach { peersContainer.addView(buildPeerCard(it)) }
            }
        }

        // Update received items
        val items = engine.receivedItems.toList()
        val recvSig = items.joinToString(",") { it.id }
        if (recvSig != lastRecvSig) {
            lastRecvSig = recvSig
            receivedContainer.removeAllViews()
            if (items.isEmpty()) {
                receivedContainer.addView(emptyCard("Received texts and files appear here.\nFiles save automatically to Downloads/SwiftDrop."))
            } else {
                items.forEach { receivedContainer.addView(buildReceivedCard(it)) }
            }
        }
    }

    private fun buildPeerCard(peer: Peer): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(borderCol)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(this).apply {
            text = peer.name
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
        }
        val ipTv = TextView(this).apply {
            text = peer.ip
            textSize = 12f
            setTextColor(mutedCol)
        }
        infoCol.addView(nameTv)
        infoCol.addView(ipTv)

        val badge = TextView(this).apply {
            text = peer.type.uppercase(Locale.ROOT)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#93C5FD"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E2633"))
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        topRow.addView(infoCol)
        topRow.addView(badge)
        card.addView(topRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val sendFilesBtn = styledButton("Send Files", primary = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                selectedPeerForFiles = peer
                filePicker.launch(arrayOf("*/*"))
            }
        }
        val sendTextBtn = styledButton("Send Text", primary = false).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showSendTextDialog(peer) }
        }
        btnRow.addView(sendFilesBtn)
        btnRow.addView(sendTextBtn)
        card.addView(btnRow)

        return card
    }

    private fun buildReceivedCard(item: ReceivedItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(borderCol)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val meta = TextView(this).apply {
            text = if (item.type == "text") {
                "Text from ${item.sender}  •  ${item.timestamp}"
            } else {
                "File from ${item.sender}  •  ${formatBytes(item.fileSize)}  •  ${item.timestamp}"
            }
            textSize = 11f
            setTextColor(mutedCol)
        }
        card.addView(meta)

        if (item.type == "text") {
            val body = TextView(this).apply {
                text = item.text
                textSize = 14f
                setTextColor(textCol)
                setPadding(0, dp(6), 0, dp(10))
                setTextIsSelectable(true)
            }
            val copyBtn = styledButton("Copy Text", primary = false).apply {
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("SwiftDrop", item.text))
                    Toast.makeText(this@MainActivity, "Copied!", Toast.LENGTH_SHORT).show()
                }
            }
            card.addView(body)
            card.addView(copyBtn)
        } else {
            val fname = TextView(this).apply {
                text = item.fileName
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textCol)
                setPadding(0, dp(4), 0, dp(2))
            }
            val saved = TextView(this).apply {
                text = "Saved to Downloads/SwiftDrop"
                textSize = 12f
                setTextColor(greenCol)
            }
            card.addView(fname)
            card.addView(saved)
        }

        return card
    }

    private fun showEditNameDialog() {
        val input = EditText(this).apply {
            setText(engine.deviceName)
            hint = "e.g., My Phone"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(textCol)
            setHintTextColor(mutedCol)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("Set Device Name")
            .setMessage("This name stays saved permanently and can be edited anytime.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    engine.deviceName = v
                    Toast.makeText(this, "Device name saved", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSendTextDialog(peer: Peer) {
        val input = EditText(this).apply {
            hint = "Type or paste text/links..."
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setTextColor(textCol)
            setHintTextColor(mutedCol)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("Send Text to ${peer.name}")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val msg = input.text.toString()
                if (msg.isNotBlank()) {
                    engine.sendText(peer, msg) { ok ->
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (ok) "Sent to ${peer.name}" else "Failed to send",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sectionLabel(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 12f
        setTypeface(null, Typeface.BOLD)
        setTextColor(mutedCol)
        letterSpacing = 0.08f
        setPadding(0, 0, 0, dp(10))
    }

    private fun emptyCard(msg: String): TextView = TextView(this).apply {
        text = msg
        textSize = 13f
        setTextColor(mutedCol)
        gravity = Gravity.CENTER
        background = cardDrawable(borderCol)
        setPadding(dp(18), dp(24), dp(18), dp(24))
    }

    private fun styledButton(label: String, primary: Boolean): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(if (primary) Color.WHITE else textCol)
        background = GradientDrawable().apply {
            setColor(if (primary) accentCol else Color.parseColor("#1D232E"))
            cornerRadius = dp(10).toFloat()
            if (!primary) setStroke(dp(1), borderCol)
        }
        minimumHeight = dp(40)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun cardDrawable(strokeColor: Int) = GradientDrawable().apply {
        setColor(surfaceCol)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), strokeColor)
    }

    private fun pillDrawable() = GradientDrawable().apply {
        setColor(surfaceCol)
        cornerRadius = dp(999).toFloat()
        setStroke(dp(1), borderCol)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
