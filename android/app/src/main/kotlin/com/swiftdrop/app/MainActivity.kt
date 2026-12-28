package com.swiftdrop.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var engine: LanEngine
    private var selectedPeerForFiles: Peer? = null

    private var sharedUris: List<Uri> = emptyList()
    private var sharedText: String? = null

    private lateinit var namePillText: TextView
    private lateinit var ipSubtitle: TextView
    private lateinit var shareBanner: LinearLayout
    private lateinit var shareBannerText: TextView
    private lateinit var transferCard: LinearLayout
    private lateinit var transferTitle: TextView
    private lateinit var transferStats: TextView
    private lateinit var transferProgress: ProgressBar
    private lateinit var peersContainer: LinearLayout
    private lateinit var receivedContainer: LinearLayout

    private var lastPeersSig = ""
    private var lastRecvSig = ""
    private var activeReqDialog: AlertDialog? = null
    private var activeReqId: String? = null

    private var isDarkTheme = true
    private var bgCol = 0
    private var surfaceCol = 0
    private var borderCol = 0
    private var textCol = 0
    private var mutedCol = 0
    private var accentCol = 0
    private var greenCol = 0
    private var badgeBgCol = 0
    private var badgeTextCol = 0
    private var ghostBtnBg = 0

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val peer = selectedPeerForFiles ?: return@registerForActivityResult
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        engine.sendFiles(peer, uris) { msg ->
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        engine = EngineHolder.get(applicationContext)
        applySavedNightMode()
        super.onCreate(savedInstanceState)

        resolvePalette()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDarkTheme
            isAppearanceLightNavigationBars = !isDarkTheme
        }

        val root = buildUI()
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left + dp(16), bars.top + dp(14), bars.right + dp(16), bars.bottom + dp(18))
            insets
        }

        requestLegacyStorageIfNeeded()
        handleShareIntent(intent)

        engine.setStateListener { runOnUiThread { refreshUI() } }
        engine.start()
        refreshUI()

        if (!engine.isNameSet) {
            showEditNameDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        engine.setStateListener { runOnUiThread { refreshUI() } }
        engine.refreshNow()
        refreshUI()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        engine.refreshNow()
        refreshUI()
    }

    override fun onDestroy() {
        activeReqDialog?.dismiss()
        engine.setStateListener(null)
        super.onDestroy()
    }

    private fun requestLegacyStorageIfNeeded() {
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE),
                    101
                )
            }
        }
    }

    private fun applySavedNightMode() {
        val mode = when (engine.themeMode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    private fun resolvePalette() {
        isDarkTheme = when (engine.themeMode) {
            "light" -> false
            "dark" -> true
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        if (isDarkTheme) {
            bgCol = Color.parseColor("#0D0F12")
            surfaceCol = Color.parseColor("#151921")
            borderCol = Color.parseColor("#252C38")
            textCol = Color.parseColor("#EEF2F6")
            mutedCol = Color.parseColor("#8B95A5")
            accentCol = Color.parseColor("#3B82F6")
            greenCol = Color.parseColor("#10B981")
            badgeBgCol = Color.parseColor("#1E2633")
            badgeTextCol = Color.parseColor("#93C5FD")
            ghostBtnBg = Color.parseColor("#1D232E")
        } else {
            bgCol = Color.parseColor("#F4F6FA")
            surfaceCol = Color.parseColor("#FFFFFF")
            borderCol = Color.parseColor("#DBE2EC")
            textCol = Color.parseColor("#0F172A")
            mutedCol = Color.parseColor("#64748B")
            accentCol = Color.parseColor("#2563EB")
            greenCol = Color.parseColor("#059669")
            badgeBgCol = Color.parseColor("#E0ECFF")
            badgeTextCol = Color.parseColor("#1D4ED8")
            ghostBtnBg = Color.parseColor("#F1F5F9")
        }
    }

    private fun handleShareIntent(inIntent: Intent?) {
        val i = inIntent ?: return
        when (i.action) {
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
                if (stream != null) {
                    sharedUris = listOf(stream)
                    sharedText = null
                } else {
                    val txt = i.getStringExtra(Intent.EXTRA_TEXT)
                    if (!txt.isNullOrEmpty()) {
                        sharedText = txt
                        sharedUris = emptyList()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
                if (!list.isNullOrEmpty()) {
                    sharedUris = list
                    sharedText = null
                }
            }
        }
        lastPeersSig = ""
    }

    private fun hasPendingShare(): Boolean = sharedUris.isNotEmpty() || !sharedText.isNullOrEmpty()

    private fun clearPendingShare() {
        sharedUris = emptyList()
        sharedText = null
        lastPeersSig = ""
        refreshUI()
    }

    private fun sendPendingShareTo(peer: Peer) {
        if (sharedUris.isNotEmpty()) {
            val uris = sharedUris
            clearPendingShare()
            engine.sendFiles(peer, uris) { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        } else if (!sharedText.isNullOrEmpty()) {
            val txt = sharedText!!
            clearPendingShare()
            engine.sendText(peer, txt) { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }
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

        // Top Bar Row 1: Title + Theme + Refresh
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "SwiftDrop"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
        })
        ipSubtitle = TextView(this).apply {
            text = "Local Wi-Fi & Ethernet"
            textSize = 12f
            setTextColor(mutedCol)
        }
        titleCol.addView(ipSubtitle)

        val themeLabel = when (engine.themeMode) {
            "light" -> "Light"
            "dark" -> "Dark"
            else -> "Auto"
        }
        val themeBtn = TextView(this).apply {
            text = themeLabel
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
            background = pillDrawable()
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { showThemeMenu(this) }
        }

        val refreshBtn = iconActionButton(IconType.REFRESH, "Refresh devices") {
            engine.refreshNow()
            Toast.makeText(this, "Searching for devices...", Toast.LENGTH_SHORT).show()
        }

        topBar.addView(titleCol)
        topBar.addView(themeBtn)
        topBar.addView(refreshBtn)
        content.addView(topBar)

        // Device Name Pill Row
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val namePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable()
            setPadding(dp(12), dp(7), dp(12), dp(7))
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
        nameRow.addView(namePill)
        content.addView(nameRow)

        // Share Sheet Banner (shown when launched from Android Share menu)
        shareBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(accentCol)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        shareBannerText = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelShareBtn = styledButton("Cancel", primary = false).apply {
            setOnClickListener { clearPendingShare() }
        }
        shareBanner.addView(shareBannerText)
        shareBanner.addView(cancelShareBtn)
        content.addView(shareBanner)

        // Active Transfer Card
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

    private fun showThemeMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "System")
        menu.menu.add(0, 2, 1, "Light")
        menu.menu.add(0, 3, 2, "Dark")
        menu.setOnMenuItemClickListener { item ->
            val newMode = when (item.itemId) {
                2 -> "light"
                3 -> "dark"
                else -> "system"
            }
            if (engine.themeMode != newMode) {
                engine.themeMode = newMode
                applySavedNightMode()
                recreate()
            }
            true
        }
        menu.show()
    }

    private fun refreshUI() {
        namePillText.text = engine.deviceName
        val ip = engine.getLocalIpAddress()
        ipSubtitle.text = if (ip.isNotEmpty()) "LAN IP: $ip" else "Connect to Wi-Fi"

        // Share banner
        if (hasPendingShare()) {
            shareBanner.visibility = View.VISIBLE
            shareBannerText.text = if (sharedUris.isNotEmpty()) {
                "Ready to share ${sharedUris.size} file(s) — tap a device below"
            } else {
                "Ready to share text (${sharedText?.length ?: 0} chars) — tap a device below"
            }
        } else {
            shareBanner.visibility = View.GONE
        }

        // Transfer bar
        val t = engine.transfer
        if (t.active) {
            transferCard.visibility = View.VISIBLE
            if (t.status == "waiting") {
                transferTitle.text = "Waiting for ${t.peerName} to accept..."
                transferStats.text = if (t.fileTotal > 1) "${t.fileTotal} files" else t.fileName
                transferProgress.isIndeterminate = true
            } else {
                val dir = if (t.status == "sending") "Sending to" else "Receiving from"
                val batch = if (t.fileTotal > 1) " (${t.fileIndex}/${t.fileTotal})" else ""
                transferTitle.text = "$dir ${t.peerName}$batch: ${t.fileName}"
                val pct = if (t.bytesTotal > 0) ((t.bytesDone * 100) / t.bytesTotal).toInt().coerceIn(0, 100) else 0
                transferProgress.isIndeterminate = t.bytesTotal <= 0
                transferProgress.progress = pct
                transferStats.text = String.format(Locale.US, "%d%%  •  %.1f MB/s", pct, t.speedMBps)
            }
        } else {
            transferCard.visibility = View.GONE
        }

        // Incoming Accept / Deny prompt
        syncPendingRequestDialog()

        // Nearby peers
        val peers = engine.peersMap.values.sortedBy { it.name.lowercase(Locale.ROOT) }
        val peersSig = peers.joinToString("|") {
            "${it.id}:${it.name}:${it.ip}:${it.port}:${engine.isPeerTrusted(it.id)}"
        } + "|share:${hasPendingShare()}"
        if (peersSig != lastPeersSig) {
            lastPeersSig = peersSig
            peersContainer.removeAllViews()
            if (peers.isEmpty()) {
                peersContainer.addView(buildRadarEmptyCard())
            } else {
                peers.forEach { peersContainer.addView(buildPeerCard(it)) }
            }
        }

        // Received items
        val items = engine.receivedItems.toList()
        val recvSig = items.joinToString(",") { it.id }
        if (recvSig != lastRecvSig) {
            lastRecvSig = recvSig
            receivedContainer.removeAllViews()
            if (items.isEmpty()) {
                receivedContainer.addView(emptyCard("Received texts and files appear here.\nFiles save bit-for-bit to Downloads/SwiftDrop."))
            } else {
                items.forEach { receivedContainer.addView(buildReceivedCard(it)) }
            }
        }
    }

    private fun syncPendingRequestDialog() {
        val req = engine.pendingRequests.firstOrNull()
        if (req == null) {
            if (activeReqDialog?.isShowing == true) activeReqDialog?.dismiss()
            activeReqDialog = null
            activeReqId = null
            return
        }
        if (activeReqId == req.id && activeReqDialog?.isShowing == true) return

        activeReqDialog?.dismiss()
        activeReqId = req.id

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(6))
        }
        val msgTv = TextView(this).apply {
            textSize = 14f
            setTextColor(textCol)
            text = if (req.type == "text") {
                "${req.senderName} wants to send text (${req.textLength} characters):\n\n\"${req.textPreview}\""
            } else {
                val info = if (req.fileCount > 1) {
                    "${req.fileName} and ${req.fileCount - 1} more (${formatBytes(req.totalSize)})"
                } else {
                    "${req.fileName} (${formatBytes(req.totalSize)})"
                }
                "${req.senderName} wants to send:\n$info"
            }
        }
        val alwaysCheck = CheckBox(this).apply {
            text = "Always accept from ${req.senderName}"
            setTextColor(textCol)
            setPadding(0, dp(12), 0, 0)
        }
        wrap.addView(msgTv)
        wrap.addView(alwaysCheck)

        val title = when {
            req.type == "text" -> "Incoming Text"
            req.fileCount > 1 -> "Incoming ${req.fileCount} Files"
            else -> "Incoming File"
        }

        activeReqDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrap)
            .setCancelable(false)
            .setPositiveButton("Accept") { _, _ ->
                engine.respondToRequest(req.id, accept = true, alwaysTrust = alwaysCheck.isChecked)
            }
            .setNegativeButton("Deny") { _, _ ->
                engine.respondToRequest(req.id, accept = false, alwaysTrust = false)
            }
            .show()
    }

    private fun buildRadarEmptyCard(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardDrawable(borderCol)
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        val radar = RadarView(this, accentCol).apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92)).apply { bottomMargin = dp(16) }
        }
        val msg = TextView(this).apply {
            text = "Open SwiftDrop in another device you want to connect with"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
            gravity = Gravity.CENTER
        }
        val sub = TextView(this).apply {
            text = "Actively scanning Wi-Fi & Ethernet..."
            textSize = 12f
            setTextColor(mutedCol)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        box.addView(radar)
        box.addView(msg)
        box.addView(sub)
        return box
    }

    private fun buildPeerCard(peer: Peer): View {
        val trusted = engine.isPeerTrusted(peer.id)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(if (hasPendingShare()) accentCol else borderCol)
            setPadding(dp(15), dp(14), dp(15), dp(14))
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
        infoCol.addView(TextView(this).apply {
            text = peer.name
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textCol)
        })
        infoCol.addView(TextView(this).apply {
            text = if (trusted) "${peer.ip}  •  Auto-accept ON" else peer.ip
            textSize = 12f
            setTextColor(if (trusted) greenCol else mutedCol)
        })

        val badge = TextView(this).apply {
            text = peer.type.uppercase(Locale.ROOT)
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(badgeTextCol)
            background = GradientDrawable().apply {
                setColor(badgeBgCol)
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }

        val moreBtn = iconActionButton(IconType.MORE, "More options") { anchor ->
            val menu = PopupMenu(this, anchor)
            val label = if (engine.isPeerTrusted(peer.id)) {
                "Turn OFF auto-accept for this device"
            } else {
                "Always accept files & text without asking"
            }
            menu.menu.add(0, 1, 0, label)
            menu.setOnMenuItemClickListener {
                val nowTrusted = !engine.isPeerTrusted(peer.id)
                engine.setPeerTrusted(peer.id, nowTrusted)
                Toast.makeText(
                    this,
                    if (nowTrusted) "Auto-accept enabled for ${peer.name}" else "Auto-accept turned off",
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
            menu.show()
        }

        topRow.addView(infoCol)
        topRow.addView(badge)
        topRow.addView(moreBtn)
        card.addView(topRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }

        if (hasPendingShare()) {
            val sendNowBtn = styledButton(
                if (sharedUris.isNotEmpty()) "Send ${sharedUris.size} Shared File(s) Here" else "Send Shared Text Here",
                primary = true
            ).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { sendPendingShareTo(peer) }
            }
            btnRow.addView(sendNowBtn)
        } else {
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
        }
        card.addView(btnRow)
        return card
    }

    private fun buildReceivedCard(item: ReceivedItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(borderCol)
            setPadding(dp(14), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        if (item.type == "text") {
            infoCol.addView(TextView(this).apply {
                text = "Text from ${item.sender} • ${item.text.length} chars • ${item.timestamp}"
                textSize = 11f
                setTextColor(mutedCol)
            })
            val displayTxt = if (item.text.length > 2500) {
                item.text.substring(0, 2500) + "\n... (tap copy for full ${item.text.length} chars)"
            } else item.text
            infoCol.addView(TextView(this).apply {
                text = displayTxt
                textSize = 14f
                setTextColor(textCol)
                setPadding(0, dp(5), 0, 0)
                setTextIsSelectable(true)
            })
            card.addView(infoCol)
            card.addView(iconActionButton(IconType.COPY, "Copy full text") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SwiftDrop", item.text))
                Toast.makeText(this, "Copied full text (${item.text.length} chars)", Toast.LENGTH_SHORT).show()
            })
        } else {
            infoCol.addView(TextView(this).apply {
                text = "File from ${item.sender} • ${formatBytes(item.fileSize)} • ${item.timestamp}"
                textSize = 11f
                setTextColor(mutedCol)
            })
            infoCol.addView(TextView(this).apply {
                text = item.fileName
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textCol)
                setPadding(0, dp(4), 0, 0)
            })
            card.addView(infoCol)

            val openBtn = iconActionButton(IconType.OPEN, "Open file") {
                openReceivedFile(item)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) }
            }
            val folderBtn = iconActionButton(IconType.FOLDER, "Show in folder") {
                openSwiftDropFolder()
            }
            card.addView(openBtn)
            card.addView(folderBtn)
        }
        return card
    }

    private fun openReceivedFile(item: ReceivedItem) {
        try {
            val uri: Uri = when {
                item.contentUri.isNotEmpty() -> Uri.parse(item.contentUri)
                item.filePath.isNotEmpty() -> FileProvider.getUriForFile(
                    this,
                    "${packageName}.provider",
                    File(item.filePath)
                )
                else -> {
                    Toast.makeText(this, "File location unavailable", Toast.LENGTH_SHORT).show()
                    return
                }
            }
            val ext = item.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(viewIntent, "Open ${item.fileName}"))
        } catch (_: Exception) {
            Toast.makeText(this, "No app found to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSwiftDropFolder() {
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FSwiftDrop"),
                    "vnd.android.document/directory"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {}
        }
        Toast.makeText(this, "Saved in Downloads/SwiftDrop", Toast.LENGTH_SHORT).show()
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
            hint = "Type or paste any amount of text or links..."
            minLines = 4
            maxLines = 12
            gravity = Gravity.TOP or Gravity.START
            isVerticalScrollBarEnabled = true
            setTextColor(textCol)
            setHintTextColor(mutedCol)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("Send Text to ${peer.name}")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val msg = input.text.toString()
                if (msg.isNotEmpty()) {
                    engine.sendText(peer, msg) { status ->
                        runOnUiThread { Toast.makeText(this, status, Toast.LENGTH_SHORT).show() }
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
            setColor(if (primary) accentCol else ghostBtnBg)
            cornerRadius = dp(10).toFloat()
            if (!primary) setStroke(dp(1), borderCol)
        }
        minimumHeight = dp(40)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun iconActionButton(type: IconType, desc: String, onClick: (View) -> Unit): ImageButton {
        return ImageButton(this).apply {
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                setColor(ghostBtnBg)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), borderCol)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setImageDrawable(VectorIconDrawable(type, textCol, dp(18)))
            setOnClickListener { onClick(this) }
        }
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

private enum class IconType { OPEN, FOLDER, COPY, REFRESH, MORE }

private class VectorIconDrawable(
    private val type: IconType,
    private val color: Int,
    private val pxSize: Int
) : Drawable() {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@VectorIconDrawable.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@VectorIconDrawable.color
        style = Paint.Style.FILL
    }

    override fun getIntrinsicWidth(): Int = pxSize
    override fun getIntrinsicHeight(): Int = pxSize

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val s = minOf(w, h)
        val ox = bounds.left + (w - s) / 2f
        val oy = bounds.top + (h - s) / 2f
        strokePaint.strokeWidth = s * 0.1f

        when (type) {
            IconType.OPEN -> {
                val p = Path().apply {
                    moveTo(ox + s * 0.55f, oy + s * 0.18f)
                    lineTo(ox + s * 0.85f, oy + s * 0.18f)
                    lineTo(ox + s * 0.85f, oy + s * 0.48f)
                }
                canvas.drawPath(p, strokePaint)
                canvas.drawLine(ox + s * 0.44f, oy + s * 0.58f, ox + s * 0.84f, oy + s * 0.19f, strokePaint)
                val box = Path().apply {
                    moveTo(ox + s * 0.46f, oy + s * 0.25f)
                    lineTo(ox + s * 0.2f, oy + s * 0.25f)
                    lineTo(ox + s * 0.2f, oy + s * 0.82f)
                    lineTo(ox + s * 0.77f, oy + s * 0.82f)
                    lineTo(ox + s * 0.77f, oy + s * 0.56f)
                }
                canvas.drawPath(box, strokePaint)
            }
            IconType.FOLDER -> {
                val p = Path().apply {
                    moveTo(ox + s * 0.12f, oy + s * 0.24f)
                    lineTo(ox + s * 0.42f, oy + s * 0.24f)
                    lineTo(ox + s * 0.52f, oy + s * 0.35f)
                    lineTo(ox + s * 0.88f, oy + s * 0.35f)
                    lineTo(ox + s * 0.88f, oy + s * 0.80f)
                    lineTo(ox + s * 0.12f, oy + s * 0.80f)
                    close()
                }
                canvas.drawPath(p, strokePaint)
            }
            IconType.COPY -> {
                canvas.drawRoundRect(
                    RectF(ox + s * 0.36f, oy + s * 0.36f, ox + s * 0.86f, oy + s * 0.86f),
                    s * 0.1f, s * 0.1f, strokePaint
                )
                val back = Path().apply {
                    moveTo(ox + s * 0.26f, oy + s * 0.64f)
                    lineTo(ox + s * 0.16f, oy + s * 0.64f)
                    lineTo(ox + s * 0.16f, oy + s * 0.16f)
                    lineTo(ox + s * 0.64f, oy + s * 0.16f)
                    lineTo(ox + s * 0.64f, oy + s * 0.26f)
                }
                canvas.drawPath(back, strokePaint)
            }
            IconType.REFRESH -> {
                val rect = RectF(ox + s * 0.16f, oy + s * 0.16f, ox + s * 0.84f, oy + s * 0.84f)
                canvas.drawArc(rect, 30f, 300f, false, strokePaint)
                val arrow = Path().apply {
                    moveTo(ox + s * 0.84f, oy + s * 0.18f)
                    lineTo(ox + s * 0.84f, oy + s * 0.42f)
                    lineTo(ox + s * 0.60f, oy + s * 0.42f)
                }
                canvas.drawPath(arrow, strokePaint)
            }
            IconType.MORE -> {
                val r = s * 0.09f
                val cx = ox + s * 0.5f
                canvas.drawCircle(cx, oy + s * 0.22f, r, fillPaint)
                canvas.drawCircle(cx, oy + s * 0.50f, r, fillPaint)
                canvas.drawCircle(cx, oy + s * 0.78f, r, fillPaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private class RadarView(context: Context, private val accentColor: Int) : View(context) {
    private var progress = 0f
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        style = Paint.Style.FILL
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var animator: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(cx, cy) - 4f

        val r = Color.red(accentColor)
        val g = Color.green(accentColor)
        val b = Color.blue(accentColor)

        sweepPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(Color.argb(0, r, g, b), Color.argb(0, r, g, b), Color.argb(110, r, g, b)),
            floatArrayOf(0f, 0.7f, 1f)
        )
        canvas.save()
        canvas.rotate(progress * 360f, cx, cy)
        canvas.drawCircle(cx, cy, maxR, sweepPaint)
        canvas.restore()

        for (i in 0 until 3) {
            val phase = (progress + i / 3f) % 1f
            ringPaint.alpha = ((1f - phase) * 200).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, maxR * (0.15f + phase * 0.85f), ringPaint)
        }
        canvas.drawCircle(cx, cy, maxR * 0.14f, dotPaint)
    }
}
