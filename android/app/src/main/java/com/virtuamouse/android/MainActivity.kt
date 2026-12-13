package com.virtuamouse.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: SecureStore
    private lateinit var manager: ConnectionManager
    private lateinit var settings: InputSettings

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var pcsContainer: LinearLayout
    private lateinit var nameField: EditText
    private lateinit var openMouseButton: Button
    private lateinit var headButton: Button
    private lateinit var headNote: TextView
    private lateinit var modeSummary: TextView
    private lateinit var updateButton: Button

    private var pairDialog: AlertDialog? = null
    private var pairingActive = false
    private var pairingKind = PcKind.VIRTUAMOUSE
    private var lastActivePcId: String? = null
    private var pendingPermissionAction: (() -> Unit)? = null
    private var pendingDeniedMessage: String? = null
    private var crashDialog: AlertDialog? = null
    private var batteryDialog: AlertDialog? = null
    private var backgroundOfferHandled = false
    private lateinit var flags: AppFlags
    private lateinit var updates: UpdateStore
    private var availableUpdate: UpdateRelease? = null
    /** Downloaded APK waiting for the "install unknown apps" permission. */
    private var pendingApk: File? = null

    private val activePcId: String?
        get() = manager.activePcId()?.toString()

    private val stateListener = ConnectionManager.Listener { state ->
        runOnUiThread { render(state) }
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents == null) return@registerForActivityResult
        handleScannedCode(contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecureStore.get(this)
        manager = ConnectionManager.get(this)
        settings = InputSettings(this)
        flags = AppFlags(this)
        updates = UpdateStore(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildUi()
        // Dark background: white status/navigation icons, drawn above the app content.
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        nameField.setText(store.phoneName())
        // Evidence for "do I have to pair again after an update?": the version, and how many PCs the phone still knows.
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { null }
        DiagLog.log("app", "v$version: ${store.pairedPcs().size} paired PC(s), pairing store: ${store.loadNote}")
        showPreviousCrashIfAny()
        manager.start()
        // Reconnect to the PC used last (no tap needed); only a PC paired before is contacted.
        manager.autoConnectLast()
        refreshList()
        maybeCheckForUpdate()
    }

    override fun onResume() {
        super.onResume()
        manager.addListener(stateListener)
        lastActivePcId = activePcId
        refreshModeSummary()
        render(manager.currentState())
        refreshList()
        // Back from the "install unknown apps" screen: carry on with the download that is waiting.
        pendingApk?.let { apk -> if (packageManager.canRequestPackageInstalls()) startInstall(apk) }
    }

    override fun onPause() {
        manager.removeListener(stateListener)
        super.onPause()
    }

    override fun onDestroy() {
        dismissPairDialog()
        crashDialog?.setOnDismissListener(null)
        crashDialog?.dismiss()
        crashDialog = null
        batteryDialog?.dismiss()
        batteryDialog = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------- UI

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(16f), dp(20f), dp(12f))
            setBackgroundColor(ContextCompat.getColor(context, R.color.vm_bg))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsets(view, insets)
            insets
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14f))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.vm_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "VirtuaMouse logo"
        }, LinearLayout.LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(12f) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = "VirtuaMouse"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 27f
            setTypeface(typeface, Typeface.BOLD)
        })
        titles.addView(TextView(this).apply {
            text = "Phone as a wireless mouse"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 13f
        })
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // Only while a newer release exists: red, so it reads as "do this" next to the grey menu.
        updateButton = Button(this).apply {
            text = "Update"
            isAllCaps = false
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_red))
            visibility = View.GONE
            setOnClickListener { showUpdateDialog() }
        }
        header.addView(updateButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)))
        root.addView(header)

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(14f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12f), dp(12f)).apply { marginEnd = dp(10f) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            }
        }
        statusText = TextView(this).apply {
            text = "Not paired"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 15f
        }
        statusCard.addView(statusDot)
        statusCard.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(statusCard)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
        }
        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18f), 0, dp(8f))
        }
        scrollContent.addView(sectionLabel("PAIRED PCS"))
        pcsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollContent.addView(pcsContainer)

        scrollContent.addView(sectionLabel("THIS PHONE"))
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(6f))
        }
        nameField = EditText(this).apply {
            hint = "Phone name"
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(64))
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            setHintTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(12f).toFloat(),
                ContextCompat.getColor(context, R.color.vm_surface_high)
            )
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        }
        val saveName = Button(this).apply {
            text = "Save"
            isAllCaps = false
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener { savePhoneName() }
        }
        nameRow.addView(nameField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8f)
        })
        nameRow.addView(saveName, LinearLayout.LayoutParams(dp(84f), dp(46f)))
        scrollContent.addView(nameRow)
        scroll.addView(scrollContent)
        root.addView(scroll)

        val pairButton = Button(this).apply {
            text = "Pair with PC"
            isAllCaps = false
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_accent))
            setOnClickListener { startPairing() }
        }
        root.addView(pairButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56f)).apply {
            topMargin = dp(10f)
        })

        openMouseButton = Button(this).apply {
            text = "Open ${settings.mode.label(this@MainActivity)}"
            isAllCaps = false
            textSize = 17f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener { openMouse() }
        }
        root.addView(openMouseButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54f)).apply {
            topMargin = dp(8f)
        })

        // SpaceView: the phone as the head and hand sensor of the PC (not a pointer mode: it moves no mouse). It talks only to
        // the SpaceView PC, the mouse modes above only to the VirtuaMouse PC.
        headButton = Button(this).apply {
            text = getString(R.string.mode_minority_report_spaceview)
            isAllCaps = false
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener { openSpaceView() }
        }
        root.addView(headButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply {
            topMargin = dp(6f)
        })
        // Only while no PC is linked (then every entry is shown): which PC this entry needs.
        headNote = TextView(this).apply {
            text = "Needs the ${PcKind.SPACEVIEW.programName} PC"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(dp(4f), dp(2f), dp(4f), 0)
        }
        root.addView(headNote, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        modeSummary = TextView(this).apply {
            text = "Mode: ${settings.mode.label(this@MainActivity)}"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(dp(4f), dp(6f), dp(4f), 0)
        }
        root.addView(modeSummary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val settingsButton = Button(this).apply {
            text = "Settings"
            isAllCaps = false
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_surface_high))
            setOnClickListener {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
        }
        root.addView(settingsButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply {
            topMargin = dp(6f)
        })

        root.addView(TextView(this).apply {
            text = versionLabel()
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            setPadding(0, dp(6f), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)
    }

    /** The pointer screen for the mode picked in Settings. */
    private fun openMouseIntent(): Intent = when (settings.mode) {
        InputMode.TOUCHPAD -> Intent(this, TouchpadActivity::class.java)
        InputMode.MOTION -> Intent(this, MotionMouseActivity::class.java)
        InputMode.MINORITY_REPORT -> Intent(this, HandGestureActivity::class.java)
    }

    private fun openMouse() = openFor(PcKind.VIRTUAMOUSE, openMouseIntent())

    private fun openSpaceView() = openFor(PcKind.SPACEVIEW, Intent(this, HeadTrackActivity::class.java))

    /**
     * Opens a mode that talks only to the PC running [kind]. That PC not paired yet: the button says so and opens the pairing.
     * Otherwise the phone switches to that PC (leaving the other program's PC without a BYE) and the screen opens.
     */
    private fun openFor(kind: PcKind, screen: Intent) {
        if (PcSelection.forKind(store.pairedPcs(), kind) == null) {
            Toast.makeText(this, kind.pairFirstMessage(), Toast.LENGTH_LONG).show()
            startPairing()
            return
        }
        withBluetoothPermission {
            manager.ensureConnected(kind)
            startActivity(screen)
        }
    }

    private fun versionLabel(): String {
        val name = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        return if (name.isNullOrBlank()) "" else "v$name"
    }

    // ---------------------------------------------------------------- updates

    /** On start: a check at most every 12 h, and only when "Check automatically" is on. */
    private fun maybeCheckForUpdate() {
        if (!updates.checkAutomatically || !updates.isDue()) return
        checkForUpdate(this, updates) { status ->
            if (isFinishing) return@checkForUpdate
            availableUpdate = (status as? UpdateStatus.Available)?.release
            updateButton.visibility = if (availableUpdate == null) View.GONE else View.VISIBLE
        }
    }

    /** Version, release notes, then "Download". */
    private fun showUpdateDialog() {
        val release = availableUpdate ?: return
        val notes = TextView(this).apply {
            text = release.notes.trim().ifEmpty { "No release notes." }
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(20f), dp(4f), dp(20f), dp(4f))
        }
        AlertDialog.Builder(this)
            .setTitle("Version ${release.versionName} is available")
            .setView(ScrollView(this).apply { addView(notes) })
            .setNegativeButton("Later", null)
            .setPositiveButton("Download") { _, _ -> downloadUpdate(release) }
            .show()
    }

    /** Downloads and verifies on a background thread, showing progress; the mouse link is not touched. */
    private fun downloadUpdate(release: UpdateRelease) {
        val progressText = TextView(this).apply {
            text = "Starting\u2026"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 14f
            setPadding(dp(24f), dp(8f), dp(24f), dp(4f))
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 10_000
            progressTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.vm_accent))
            setPadding(dp(24f), 0, dp(24f), dp(8f))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(progressText)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Downloading VirtuaMouse ${release.versionName}")
            .setView(column)
            .setCancelable(false)
            .create()
        dialog.show()
        val dir = File(cacheDir, "updates")
        Thread({
            try {
                val apk = GitHub.download(release.asset, dir) { done, total ->
                    runOnUiThread {
                        if (!isFinishing && dialog.isShowing) {
                            bar.progress = if (total > 0) (done * bar.max / total).toInt().coerceIn(0, bar.max) else 0
                            progressText.text = if (total > 0) {
                                "${UpdateRules.sizeLabel(done)} of ${UpdateRules.sizeLabel(total)}"
                            } else {
                                UpdateRules.sizeLabel(done)
                            }
                        }
                    }
                }
                runOnUiThread {
                    dialog.dismiss()
                    if (!isFinishing) startInstall(apk)
                }
            } catch (e: Exception) {
                val message = e.message ?: "the download was interrupted"
                runOnUiThread {
                    dialog.dismiss()
                    if (isFinishing) return@runOnUiThread
                    AlertDialog.Builder(this)
                        .setTitle("Update download failed")
                        .setMessage(message.replaceFirstChar { it.uppercaseChar() })
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }, "update-download").apply { isDaemon = true }.start()
    }

    /** Needs "install unknown apps" for this app once: explain in a line, open that screen, retry on return. */
    private fun startInstall(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            Toast.makeText(this, "Allow VirtuaMouse to install apps, then the update continues", Toast.LENGTH_LONG).show()
            try {
                startActivity(UpdateInstaller.allowInstallsIntent(this))
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open the install settings", Toast.LENGTH_LONG).show()
            }
            return
        }
        pendingApk = null
        try {
            UpdateInstaller.install(this, apk)
        } catch (e: Exception) {
            Toast.makeText(this, "The installer could not be opened", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshModeSummary() {
        val name = settings.mode.label(this)
        modeSummary.text = "Mode: $name"
        openMouseButton.text = "Open $name"
        applyMenu()
    }

    /**
     * The menu follows the PC the phone is linked to: a SpaceView PC = only "Minority report (SpaceView)"; a VirtuaMouse PC =
     * the mouse modes (every mode except the SpaceView one); no PC yet = everything, each entry saying which PC it needs.
     */
    private fun applyMenu() {
        val kind = manager.linkedKind()
        val items = MainMenu.forPc(kind)
        openMouseButton.visibility = if (items.mouseModes) View.VISIBLE else View.GONE
        headButton.visibility = if (items.spaceView) View.VISIBLE else View.GONE
        headNote.visibility = if (kind == null) View.VISIBLE else View.GONE
        modeSummary.visibility = if (items.mouseModes) View.VISIBLE else View.GONE
        val name = settings.mode.label(this)
        modeSummary.text = if (kind == null) "Mode: $name · needs the ${PcKind.VIRTUAMOUSE.programName} PC" else "Mode: $name"
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
        textSize = 11f
        letterSpacing = 0.12f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(2f), dp(14f), 0, dp(8f))
    }

    /** Keeps the header below the camera hole/status bar and the buttons above the navigation bar. */
    private fun applyInsets(view: View, insets: WindowInsetsCompat) {
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val gestures = insets.getInsets(WindowInsetsCompat.Type.systemGestures())
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val left = maxOf(maxOf(cutout.left, gestures.left), bars.left) + dp(20f)
        val top = maxOf(maxOf(cutout.top, gestures.top), bars.top) + dp(16f)
        val right = maxOf(maxOf(cutout.right, gestures.right), bars.right) + dp(20f)
        val bottom = maxOf(maxOf(cutout.bottom, gestures.bottom), bars.bottom) + dp(12f)
        if (view.paddingLeft != left || view.paddingTop != top ||
            view.paddingRight != right || view.paddingBottom != bottom
        ) {
            view.setPadding(left, top, right, bottom)
        }
    }

    private fun render(state: ConnectionState) {
        val color = state.statusColor(this)
        statusText.text = statusLine(state)
        statusText.setTextColor(color)
        (statusDot.background as? GradientDrawable)?.setColor(color)

        when (state) {
            is ConnectionState.PairingPending -> {
                if (pairingActive) showPairingDialog(state.sas)
            }
            is ConnectionState.Connected -> {
                dismissPairDialog()
                if (pairingActive) {
                    pairingActive = false
                    Toast.makeText(this, "Paired with ${state.pcName}", Toast.LENGTH_SHORT).show()
                    // The screen of the program just paired: its own PC is the one connected now.
                    if (pairingKind == PcKind.SPACEVIEW) openSpaceView() else openMouse()
                } else {
                    offerBackgroundAccessOnce()
                }
            }
            is ConnectionState.Failed -> {
                dismissPairDialog()
                if (pairingActive) {
                    pairingActive = false
                    AlertDialog.Builder(this)
                        .setTitle("Pairing failed")
                        .setMessage(state.message)
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            else -> {
                dismissPairDialog()
                if (pairingActive && state !is ConnectionState.Connecting) pairingActive = false
            }
        }

        applyMenu()
        val activeId = activePcId
        if (activeId != lastActivePcId) {
            lastActivePcId = activeId
            refreshList()
        }
    }

    private fun statusLine(state: ConnectionState): String {
        if (state !is ConnectionState.Connected) return state.statusText()
        val sb = StringBuilder("Connected to ${state.pcName} \u00B7 via ${linkName(state.link)}")
        state.rttMs?.let { sb.append(" \u00B7 ").append(it).append(" ms") }
        state.note?.let { sb.append('\n').append(it) }
        return sb.toString()
    }

    private fun refreshList() {
        pcsContainer.removeAllViews()
        val pcs = store.pairedPcs()
        if (pcs.isEmpty()) {
            pcsContainer.addView(TextView(this).apply {
                text = "No PCs yet. Scan the QR code shown by VirtuaMouse or SpaceView on the PC."
                setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
                textSize = 14f
                setPadding(dp(4f), dp(2f), dp(4f), dp(12f))
            })
            return
        }
        for (pc in pcs) {
            pcsContainer.addView(buildPcCard(pc))
        }
    }

    private fun buildPcCard(pc: PairedPc): View {
        val active = manager.activePcId() == pc.pcId
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(10f))
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.vm_surface),
                dp(14f).toFloat(),
                ContextCompat.getColor(context, if (active) R.color.vm_accent else R.color.vm_surface_high)
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10f)
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = pc.pcName
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (active) {
            topRow.addView(TextView(this).apply {
                text = "Active"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
                background = roundedBackground(ContextCompat.getColor(context, R.color.vm_accent), dp(20f).toFloat())
            })
        }
        card.addView(topRow)

        card.addView(TextView(this).apply {
            text = "${pc.kind.programName} · " + if (pc.lastConnected > 0L) {
                "Last connected " + SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(pc.lastConnected))
            } else {
                "Never connected"
            }
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            setPadding(0, dp(3f), 0, if (pc.revoked) dp(3f) else dp(9f))
        })
        if (pc.revoked) {
            card.addView(TextView(this).apply {
                text = "Revoked by the PC"
                setTextColor(ContextCompat.getColor(context, R.color.vm_red))
                textSize = 12f
                setPadding(0, 0, 0, dp(9f))
            })
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val connect = smallButton(if (active) "Disconnect" else "Connect", active)
        connect.setOnClickListener {
            if (manager.activePcId() == pc.pcId) {
                manager.disconnect()
            } else {
                withBluetoothPermission { manager.connect(pc) }
            }
        }
        val remove = smallButton("Remove", false)
        remove.setTextColor(ContextCompat.getColor(this, R.color.vm_red))
        remove.setOnClickListener { confirmRemove(pc) }
        buttons.addView(connect, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(8f) })
        buttons.addView(remove, LinearLayout.LayoutParams(0, dp(44f), 1f))
        card.addView(buttons)
        return card
    }

    private fun smallButton(text: String, highlighted: Boolean): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        setTextColor(ContextCompat.getColor(context, R.color.vm_text))
        backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(context, if (highlighted) R.color.vm_accent else R.color.vm_surface_high)
        )
    }

    private fun confirmRemove(pc: PairedPc) {
        AlertDialog.Builder(this)
            .setTitle("Remove ${pc.pcName}?")
            .setMessage("The pairing will be deleted from this phone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                manager.removePairedPc(pc)
                refreshList()
            }
            .show()
    }

    private fun savePhoneName() {
        val name = nameField.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Enter a phone name", Toast.LENGTH_SHORT).show()
            return
        }
        if (name.toByteArray(Charsets.UTF_8).size > 64) {
            Toast.makeText(this, "Name is too long", Toast.LENGTH_SHORT).show()
            return
        }
        store.setPhoneName(name)
        nameField.setText(store.phoneName())
        Toast.makeText(this, "Phone name saved", Toast.LENGTH_SHORT).show()
    }

    // --------------------------------------------------------------- pairing

    private fun startPairing() {
        val permissions = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        withPermissions(permissions.toTypedArray(), null) {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan the VirtuaMouse or SpaceView QR code")
                setBeepEnabled(false)
                setOrientationLocked(true)
                setBarcodeImageEnabled(false)
            }
            scanLauncher.launch(options)
        }
    }

    private fun handleScannedCode(contents: String) {
        val offer = try {
            Protocol.parsePairUri(contents)
        } catch (e: Exception) {
            AlertDialog.Builder(this)
                .setTitle("Wrong QR code")
                .setMessage(e.message ?: "This is not a VirtuaMouse pairing code.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        pairingActive = true
        pairingKind = PcKind.of(offer.serviceUuid)
        manager.connectPairing(offer)
    }

    private fun showPairingDialog(sas: String) {
        if (pairDialog?.isShowing == true) {
            pairDialog?.setMessage(sas)
            return
        }
        dismissPairDialog()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(8f), dp(22f), dp(4f))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        content.addView(TextView(this).apply {
            text = "Confirm on your PC"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        })
        content.addView(TextView(this).apply {
            text = "Make sure the PC shows this code:"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 13f
            setPadding(0, dp(6f), 0, dp(10f))
        })
        content.addView(TextView(this).apply {
            text = sas
            setTextColor(ContextCompat.getColor(context, R.color.vm_accent))
            textSize = 42f
            letterSpacing = 0.18f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        content.addView(TextView(this).apply {
            text = "Waiting for approval on the PC…"
            setTextColor(ContextCompat.getColor(context, R.color.vm_text_dim))
            textSize = 12f
            setPadding(0, dp(10f), 0, 0)
        })
        pairDialog = AlertDialog.Builder(this)
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                pairingActive = false
                manager.disconnect()
            }
            .create()
        pairDialog?.show()
    }

    private fun dismissPairDialog() {
        pairDialog?.dismiss()
        pairDialog = null
    }

    // ------------------------------------------------------- previous crash

    /** "VirtuaMouse closed unexpectedly": the stack trace saved by [CrashReporter], with a Copy button. */
    private fun showPreviousCrashIfAny() {
        val report = CrashReporter.pending(this) ?: return
        val body = TextView(this).apply {
            text = report
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(dp(20f), dp(8f), dp(20f), dp(8f))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("VirtuaMouse closed unexpectedly")
            .setMessage("Details of the problem (stay on this phone unless you copy and send them):")
            .setView(scroll)
            .setPositiveButton("Copy", null)
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnDismissListener {
            CrashReporter.clear(this)
            crashDialog = null
        }
        dialog.show()
        // Copy keeps the dialog open (the default button handler would dismiss it).
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            copyToClipboard("VirtuaMouse crash", report)
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        crashDialog = dialog
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    // ------------------------------------------------- background access offers

    /**
     * Once, after the first connection that is not a pairing: ask for the notification permission (Android 13+,
     * for the "Connected to <PC>" notification) and then offer, dismissibly, to exclude VirtuaMouse from battery
     * optimisation (Samsung kills background connections aggressively).
     */
    private fun offerBackgroundAccessOnce() {
        if (backgroundOfferHandled) return
        backgroundOfferHandled = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !flags.notificationsAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            flags.notificationsAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        offerBatteryOptimisation()
    }

    private fun offerBatteryOptimisation() {
        if (flags.batteryOffered || BatteryOptimization.isIgnoring(this) || isFinishing) return
        flags.batteryOffered = true
        batteryDialog = AlertDialog.Builder(this)
            .setTitle("Keep the connection alive")
            .setMessage(
                "Some phones (Samsung especially) stop apps in the background and the mouse link drops. " +
                    "Allow VirtuaMouse to run without battery restrictions?"
            )
            .setPositiveButton("Allow") { _, _ ->
                try {
                    startActivity(BatteryOptimization.requestIntent(this))
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not open the battery settings", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    // ------------------------------------------------------------- permissions

    private fun withBluetoothPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            withPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), null, action)
        } else {
            action()
        }
    }

    private fun withPermissions(permissions: Array<String>, deniedMessage: String?, action: () -> Unit) {
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingPermissionAction = action
        pendingDeniedMessage = deniedMessage
        requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            offerBatteryOptimisation()
            return
        }
        if (requestCode != REQUEST_PERMISSIONS) return
        val action = pendingPermissionAction
        val deniedMessage = pendingDeniedMessage
        pendingPermissionAction = null
        pendingDeniedMessage = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            manager.start()
            action?.invoke()
        } else {
            Toast.makeText(
                this,
                deniedMessage ?: "Permission is needed for Bluetooth and QR scanning",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 4201
        private const val REQUEST_NOTIFICATIONS = 4202
    }
}
