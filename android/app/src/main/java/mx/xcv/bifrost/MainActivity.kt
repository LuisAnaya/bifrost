package mx.xcv.bifrost

import android.app.Activity
import android.app.Dialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Control screen, 1.5.0 redesign: tab navigation with progressive
 * disclosure. Status holds the server hero, token and log; Devices holds
 * the linked devices and pairing (a bottom-sheet dialog with a custom
 * select); Relay holds the cloud relay and its encryption key; More holds
 * security actions and About. Everything state-breaking still goes
 * through a confirmation dialog.
 */
class MainActivity : Activity() {

    private val bg = Color.rgb(11, 14, 19)
    private val cardFill = Color.argb(225, 22, 28, 38)
    private val cardStroke = Color.rgb(42, 52, 68)
    private val fieldFill = Color.rgb(16, 21, 29)
    private val navFill = Color.rgb(15, 20, 27)
    private val textPrimary = Color.rgb(234, 242, 250)
    private val textSecondary = Color.rgb(147, 164, 184)
    private val accent = Color.rgb(56, 225, 255)
    private val green = Color.rgb(61, 220, 151)
    private val amber = Color.rgb(255, 200, 87)
    private val red = Color.rgb(255, 107, 122)
    private val gray = Color.rgb(110, 124, 142)

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var serverPill: TextView
    private lateinit var serverDot: View
    private lateinit var heroState: TextView
    private lateinit var heroDetail: TextView
    private var serverPower: ImageView? = null
    private lateinit var tokenView: TextView
    private var tokenEye: ImageView? = null
    private lateinit var phonePower: ImageView
    private lateinit var tvPower: ImageView
    private lateinit var phoneDot: View
    private lateinit var phoneDetail: TextView
    private lateinit var phoneEditValue: TextView
    private lateinit var tvDot: View
    private lateinit var tvDetail: TextView
    private lateinit var tvEditValue: TextView
    private lateinit var cameraDot: View
    private lateinit var cameraDetail: TextView
    private lateinit var cameraMotionDetail: TextView
    private var cameraMotionSwitch: Switch? = null
    private var motionSyncing = false
    private lateinit var cameraDivider: View
    private lateinit var cameraPaired: LinearLayout
    private lateinit var bleDevicesBox: LinearLayout
    private lateinit var linkDevicesBox: LinearLayout
    private lateinit var relayState: TextView
    private lateinit var relayAddress: TextView
    private lateinit var relayKeyField: EditText
    private var keyEditing = false
    private var keyShown = false
    private var keyListener: android.text.method.KeyListener? = null
    private var keyEditBtn: ImageView? = null
    private var keyEyeBtn: ImageView? = null
    private lateinit var agentState: TextView
    private lateinit var agentNote: TextView
    private lateinit var agentMasterSwitch: Switch
    private lateinit var composerField: EditText
    private lateinit var composerButton: ImageView
    private lateinit var pulseRing: View
    private lateinit var composerStatus: TextView
    private var pulseAnimator: android.animation.ValueAnimator? = null
    private val speakerAnimators = mutableListOf<android.animation.ValueAnimator>()
    private var listening = false
    private lateinit var agentHistoryBox: LinearLayout
    private lateinit var readAloudSwitch: Switch
    private lateinit var bubbleSwitch: Switch
    private var pendingBubbleEnable = false
    private var notifPermState: TextView? = null
    private var overlayPermState: TextView? = null
    private var batteryPermState: TextView? = null
    private var wifiPermState: TextView? = null
    private var alarmPermState: TextView? = null
    private var micPermState: TextView? = null
    private var installPermState: TextView? = null
    private var listenerPermState: TextView? = null
    private var blePermState: TextView? = null
    private var notifEventsState: TextView? = null
    private var presenceState: TextView? = null
    private var approvalsState: TextView? = null
    private var updatesBody: LinearLayout? = null
    private var updatesStatus: TextView? = null
    private var updateChannelValue: TextView? = null
    private var updatesBusy = false
    private var notifRequestTried = false
    private lateinit var agentLabelValue: TextView
    private lateinit var speechLangValue: TextView
    private var lastMicToggleMs = 0L
    private var recognizerRetries = 0
    private var recognizer: SpeechRecognizer? = null
    private var recognizerKinds: List<RecognizerFactory.Kind> = emptyList()
    private var recognizerKindIndex = 0
    private var recognizerLangDropped = false
    private var pendingTalk = false
    private var audioDenied = false
    private val REQ_RECORD_AUDIO = 4101
    private val REQ_NOTIFICATIONS = 4102
    private val REQ_BLE = 4103
    private val REQ_NEARBY_WIFI = 4104
    private val REQ_LOCATION = 4105
    private var blePermRetry: (() -> Unit)? = null
    private var wifiPermRetry: (() -> Unit)? = null
    private var permSnapshot: Map<String, Boolean>? = null

    private val pages = mutableListOf<ScrollView>()
    private val navItems = mutableListOf<LinearLayout>()
    private val navIcons = mutableListOf<ImageView>()
    private val navLabels = mutableListOf<TextView>()
    private var currentTab = 0

    private var tokenShown = false
    private var phoneModel: String? = null
    private var tvModel: String? = null
    private var phoneManualPort: Int? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AdbIdentity.init(this)
        window.statusBarColor = bg
        window.navigationBarColor = navFill

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        // Header: title + live status pill.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(12))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titles.addView(TextView(this).apply {
            text = "Bifröst"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        titles.addView(TextView(this).apply {
            text = "Device bridge"
            textSize = 12f
            setTextColor(textSecondary)
        })
        header.addView(titles)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(cardFill, cardStroke)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        serverDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(8) }
        }
        pill.addView(serverDot)
        serverPill = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        pill.addView(serverPill)
        header.addView(pill)
        root.addView(header)

        // Pages.
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(frame)
        frame.addView(buildStatusPage())
        frame.addView(buildDevicesPage())
        frame.addView(buildRelayPage())
        frame.addView(buildAgentPage())
        frame.addView(buildMorePage())
        pages.forEachIndexed { i, p -> p.visibility = if (i == 0) View.VISIBLE else View.GONE }
        Inbox.onChange = { runOnUiThread { refreshAgent() } }

        // Bottom navigation.
        root.addView(buildNav())
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, 0)
            insets
        }
        // The nav bar itself pads for the gesture bar.
        navBar.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(0, dp(6), 0, bars.bottom + dp(6))
            insets
        }

        setContentView(root)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notifRequestTried = true
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS
            )
        }
        selectTab(0)
        refreshStatus()
        log("Ready.")
    }

    /** The permission states whose grant is worth confirming in
     *  place when the user returns from a settings round trip (UX
     *  audit finding 7). */
    private fun permStates(): Map<String, Boolean> {
        val listeners = android.provider.Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners"
        ) ?: ""
        return mapOf(
            "Notification access" to listeners.contains(packageName),
            "Overlay permission" to VoiceBubble.canDraw(this),
            "Bluetooth permission" to BleClient.hasPermissions(this)
        )
    }


    override fun onResume() {
        super.onResume()
        val statesNow = permStates()
        val before = permSnapshot
        if (before != null) {
            for ((name, on) in statesNow) {
                if (on && before[name] == false) logOk("$name on.")
            }
        }
        permSnapshot = statesNow
        refreshPermissions()
        Updater.maybeNotify(this)
        if (pendingBubbleEnable) {
            pendingBubbleEnable = false
            if (VoiceBubble.canDraw(this)) {
                VoiceBubble.setEnabled(this, true)
                BridgeService.start(this)
            }
        }
        refreshStatus()
        if (::agentHistoryBox.isInitialized && currentTab == 3) refreshAgent()
    }

    private lateinit var navBar: LinearLayout

    private fun buildNav(): LinearLayout {
        navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(navFill)
            setPadding(0, dp(6), 0, dp(6))
        }
        val tabs = listOf(
            Triple(R.drawable.ic_nav_status, "Status", 0),
            Triple(R.drawable.ic_nav_devices, "Devices", 1),
            Triple(R.drawable.ic_nav_relay, "Relay", 2),
            Triple(R.drawable.ic_nav_agent, "Agent", 3),
            Triple(R.drawable.ic_nav_more, "More", 4)
        )
        for ((icon, label, index) in tabs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(0, dp(4), 0, dp(2))
                isClickable = true
                setOnClickListener {
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    selectTab(index)
                }
            }
            val iconWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(30))
            }
            val iv = ImageView(this).apply {
                setImageResource(icon)
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            }
            iconWrap.addView(iv)
            item.addView(iconWrap)
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
            }
            item.addView(tv)
            navItems.add(item)
            navIcons.add(iv)
            navLabels.add(tv)
            navBar.addView(item)
        }
        return navBar
    }

    private fun selectTab(index: Int) {
        currentTab = index
        pages.forEachIndexed { i, p -> p.visibility = if (i == index) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { i, item ->
            val active = i == index
            val wrap = item.getChildAt(0) as FrameLayout
            wrap.background = if (active) pillDrawable(Color.argb(38, 56, 225, 255), Color.TRANSPARENT) else null
            navIcons[i].setColorFilter(if (active) accent else textSecondary)
            navLabels[i].setTextColor(if (active) accent else textSecondary)
            navLabels[i].typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun page(build: (LinearLayout) -> Unit): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(24))
        }
        build(content)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(content)
        }
        pages.add(scroll)
        return scroll
    }

    // --- pages ---------------------------------------------------------------

    private fun buildStatusPage(): ScrollView = page { root ->
        // Hero: server state + the one primary action.
        val hero = card(root, null)
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val heroDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(12) }
        }
        // Reuse the header dot painter for the hero by mirroring state in
        // refreshStatus through serverDot; the hero gets its own dot view.
        heroDot.tag = "heroDot"
        heroDots.add(heroDot)
        heroRow.addView(heroDot)
        val heroTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        heroState = TextView(this).apply {
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        heroDetail = TextView(this).apply {
            textSize = 13f
            setTextColor(textSecondary)
        }
        heroTexts.addView(heroState)
        heroTexts.addView(heroDetail)
        heroRow.addView(heroTexts)
        serverPower = iconButton(R.drawable.ic_power, "Start or stop the server", sizeDp = 52) {
            if (BridgeService.isRunning()) {
                confirm("Stop the bridge server?", "The agent loses control of this phone and the TV until the server is started again.", "Stop") {
                    BridgeService.stop(this@MainActivity)
                    logOk("Server stopped.")
                    delayedRefresh()
                }
            } else {
                BridgeService.start(this@MainActivity)
                log("Server start requested.")
                delayedRefresh()
            }
        }
        heroRow.addView(serverPower)
        hero.addView(heroRow)

        // Token: masked by default; eye and copy ride the field row
        // as icons (Luis, 2026-12-14).
        val tokenCard = card(root, "BRIDGE TOKEN")
        val tokenRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tokenView = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(textSecondary)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        tokenRow.addView(tokenView)
        tokenEye = iconButton(R.drawable.ic_eye, "Show or hide the token") {
            tokenShown = !tokenShown
            tokenEye?.setImageResource(
                if (tokenShown) R.drawable.ic_eye_off else R.drawable.ic_eye
            )
            refreshStatus()
        }
        tokenRow.addView(tokenEye)
        val tokenCopy = iconButton(R.drawable.ic_copy, "Copy the token") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("bifrost token", Connections.token(this@MainActivity)))
            logOk("Token copied to clipboard.")
        }
        tokenCopy.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            .apply { marginStart = dp(8) }
        tokenRow.addView(tokenCopy)
        tokenCard.addView(tokenRow)
        tokenCard.addView(TextView(this).apply {
            text = "Anyone with this token can drive the bridge on a reachable network. Rotation lives under More → Security."
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(10), 0, 0)
        })

        // Log.
        val logCard = card(root, "LOG")
        logView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(textSecondary)
        }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260))
            addView(logView)
            // The page itself is a ScrollView and would otherwise swallow
            // every vertical drag: while the finger is on the log, the log
            // owns the gesture.
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
        }
        logCard.addView(logScroll)
    }

    private val heroDots = mutableListOf<View>()

    private fun buildDevicesPage(): ScrollView = page { root ->
        val devicesCard = card(root, "LINKED DEVICES")
        phoneDot = dot()
        phoneDetail = deviceDetail()
        phoneEditValue = TextView(this)
        phonePower = iconButton(R.drawable.ic_power, "Connect or disconnect this phone") {
            if (Connections.phoneIsUp()) {
                confirm("Disconnect phone?", "Drops the live ADB connection to this phone. The bridge server keeps running and can reconnect.", "Disconnect") {
                    thread {
                        Connections.disconnectPhone(this@MainActivity)
                        phoneModel = null
                        logOk("Phone disconnected.", "phone")
                        runOnUiThread { refreshStatus() }
                    }
                }
            } else {
                testPhone()
            }
        }
        devicesCard.addView(deviceBlock(
            icon = R.drawable.ic_nav_devices,
            dotView = phoneDot, name = "This phone", detail = phoneDetail,
            editValue = phoneEditValue,
            powerView = phonePower,
            onHeaderTap = { v ->
                showDeviceLog(
                    v, "This phone", "phone",
                    linkStateLine(
                        Connections.phoneIsUp(),
                        Connections.phoneHadError(),
                        Connections.phoneEndpoint ?: "127.0.0.1 (auto)",
                        phoneModel
                    )
                )
            },
            onEdit = { showPhonePortDialog() },
            editLabel = "Connect port"
        ))
        devicesCard.addView(divider())
        tvDot = dot()
        tvDetail = deviceDetail()
        tvEditValue = TextView(this)
        tvPower = iconButton(R.drawable.ic_power, "Connect or disconnect the TV") {
            if (Connections.tvIsUp()) {
                confirm("Disconnect TV?", "Drops the live ADB connection to the TV. The bridge server keeps running and can reconnect.", "Disconnect") {
                    thread {
                        Connections.disconnectTv(this@MainActivity)
                        tvModel = null
                        logOk("TV disconnected.", "tv")
                        runOnUiThread { refreshStatus() }
                    }
                }
            } else {
                testTv()
            }
        }
        devicesCard.addView(deviceBlock(
            icon = R.drawable.ic_tv,
            dotView = tvDot, name = "TV", detail = tvDetail,
            editValue = tvEditValue,
            powerView = tvPower,
            onHeaderTap = { v ->
                showDeviceLog(
                    v, "TV", "tv",
                    linkStateLine(
                        Connections.tvIsUp(),
                        Connections.tvHadError(),
                        Connections.tvEndpoint(this@MainActivity),
                        tvModel
                    )
                )
            },
            onEdit = { showTvEndpointDialog() },
            editLabel = "Endpoint"
        ))
        devicesCard.addView(buttonRow(
            pillButton("Forget TV", danger = true) {
                confirm(
                    "Forget TV?",
                    "Disconnects the TV and resets its endpoint to the default. To fully revoke this app, also forget Bifröst on the TV itself: Wireless debugging → Paired devices.",
                    "Forget"
                ) {
                    thread {
                        Connections.forgetTv(this@MainActivity)
                        tvModel = null
                        logOk("TV forgotten on the app side.", "tv")
                        runOnUiThread { refreshStatus() }
                    }
                }
            }
        ))

        cameraDivider = divider()
        cameraDivider.visibility = View.GONE
        devicesCard.addView(cameraDivider)
        cameraPaired = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val cameraHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        cameraHeader.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_camera)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(10)
                topMargin = dp(1)
            }
        })
        cameraDot = dot()
        cameraHeader.addView(cameraDot)
        val cameraTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val cameraNameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        cameraNameRow.addView(TextView(this).apply {
            text = "Camera"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        cameraTexts.addView(cameraNameRow)
        cameraDetail = deviceDetail()
        cameraTexts.addView(cameraDetail)
        cameraHeader.addView(cameraTexts)
        cameraHeader.isClickable = true
        cameraHeader.setOnClickListener { v ->
            v.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
            val label = getSharedPreferences(
                "bifrost_camera", MODE_PRIVATE
            ).getString("label", null)
            val word = if (HlsLive.isRunning()) "Live now" else "Paired"
            showDeviceLog(
                v, "Camera", "camera",
                listOfNotNull(
                    word, Connections.cameraHost(this@MainActivity), label
                ).joinToString(" \u00b7 ")
            )
        }
        cameraPaired.addView(cameraHeader)
        // One Show button, and it opens the target list, as
        // before (Luis, 2026-12-14): the remembered target is the
        // list's first entry, not a separate silent button. The
        // standalone Test is gone too: saving a pairing probes
        // first now, and the header state is the standing answer.
        // Change camera is gone as well (Luis, 2026-12-14):
        // replacing the camera goes through Pair a device.
        cameraPaired.addView(buttonRow(
            pillButton("Show on device", primary = true) {
                showCameraTargetsSheet()
            }
        ))
        // Motion alerts as a toggle, not a button (Luis,
        // 2026-12-14): the switch IS the state.
        val motionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(16), 0, dp(6))
        }
        val motionTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        motionTexts.addView(TextView(this).apply {
            text = "Motion alerts"
            textSize = 15f
            setTextColor(textPrimary)
        })
        cameraMotionDetail = deviceDetail()
        motionTexts.addView(cameraMotionDetail)
        motionRow.addView(motionTexts)
        cameraMotionSwitch = Switch(this).apply {
            setOnCheckedChangeListener { v, on ->
                if (motionSyncing) return@setOnCheckedChangeListener
                v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                thread {
                    val result = CameraClient.execute(
                        this@MainActivity,
                        org.json.JSONObject().put(
                            "action",
                            if (on) "events_start" else "events_stop"
                        )
                    )
                    runOnUiThread {
                        if (result.optBoolean("ok")) {
                            logOk(
                                if (on) {
                                    "Camera motion alerts on."
                                } else {
                                    "Camera motion alerts off."
                                },
                                "camera"
                            )
                        } else {
                            logError(
                                "Motion alerts failed: " +
                                    result.optString("error", ""),
                                "camera"
                            )
                        }
                        refreshStatus()
                    }
                }
            }
        }
        motionRow.addView(cameraMotionSwitch)
        cameraPaired.addView(motionRow)
        cameraPaired.addView(buttonRow(
            pillButton("Forget camera", danger = true) {
                confirm(
                    "Forget camera?",
                    "Removes the camera's address and password from this phone. The camera itself is unchanged.",
                    "Forget"
                ) {
                    HlsLive.stop(this@MainActivity)
                    CameraEvents.stop(this@MainActivity)
                    Connections.setCameraHost(this@MainActivity, "")
                    Connections.setCameraPassword(this@MainActivity, "")
                    getSharedPreferences("bifrost_camera", MODE_PRIVATE)
                        .edit().clear().apply()
                    logOk("Camera forgotten.", "camera")
                    refreshStatus()
                }
            }
        ))
        devicesCard.addView(cameraPaired)
        bleDevicesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        devicesCard.addView(bleDevicesBox)
        linkDevicesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        devicesCard.addView(linkDevicesBox)

        val pairCard = card(root, "PAIRING")
        pairCard.addView(TextView(this).apply {
            text = "Pairing is the one step that needs a human. An Android device or TV pairs with the six-digit code from its Wireless debugging screen; a camera pairs with its address and its local-access password; a Bluetooth device pairs from the scan list."
            textSize = 13f
            setTextColor(textSecondary)
        })
        pairCard.addView(buttonRow(
            pillButton("Pair a device", primary = true) { showPairTypeSheet() }
        ))
    }

    private fun buildRelayPage(): ScrollView = page { root ->
        val relayCard = card(root, "CLOUD RELAY")
        relayState = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        relayCard.addView(relayState)
        // The address is display-only here (Luis, 2026-12-14): the
        // setup sheet is the one editor, so the tab and the form can
        // never disagree. No address yet reads as an empty state.
        relayAddress = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(dp(2), dp(8), 0, 0)
        }
        relayCard.addView(relayAddress)
        relayCard.addView(buttonRow(
            pillButton("Set up relay", primary = true) {
                showRelaySetupSheet()
            }
        ))
        relayCard.addView(buttonRow(
            pillButton("Disable relay") {
                confirm("Disable the cloud relay?", "The agent will only reach this bridge through the local network or VPN until it is enabled again.", "Disable") {
                    RelayClient.setEnabled(this@MainActivity, false)
                    logOk("Relay disabled.")
                    delayedRefresh()
                }
            }
        ))

        // Progressive disclosure: the explainer stays collapsed.
        val howTitle = TextView(this).apply {
            text = "How the relay works ›"
            textSize = 13f
            setTextColor(accent)
            setPadding(0, dp(14), 0, 0)
            isClickable = true
        }
        val howBody = TextView(this).apply {
            text = "When on, the app polls the relay for commands, so the agent can reach this bridge on any internet connection, no VPN needed. The local server keeps working as the fast path at home. The relay stores only a hash of the bridge token, never the token itself."
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        howTitle.setOnClickListener {
            val open = howBody.visibility == View.VISIBLE
            howBody.visibility = if (open) View.GONE else View.VISIBLE
            howTitle.text = if (open) "How the relay works ›" else "How the relay works ⌄"
        }
        relayCard.addView(howTitle)
        relayCard.addView(howBody)

        val keyCard = card(root, "END-TO-END ENCRYPTION")
        keyCard.addView(TextView(this).apply {
            text = "With a key set, relay commands and results travel as AES-256-GCM ciphertext; the relay never sees plaintext, and plaintext commands are refused. The key is shared only between this app and the agent."
            textSize = 13f
            setTextColor(textSecondary)
        })
        relayKeyField = EditText(this).apply {
            setText(Connections.relayKey(this@MainActivity))
            hint = "Base64 key shared with the agent (blank = off)"
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            background = fieldDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        keyListener = relayKeyField.keyListener
        setKeyEditing(false)
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        keyRow.addView(relayKeyField)
        keyEditBtn = iconButton(R.drawable.ic_edit, "Edit the key") {
            if (keyEditing) {
                val value = relayKeyField.text.toString().trim()
                Connections.setRelayKey(this@MainActivity, value)
                log(
                    if (RelayCrypto.hasKey(this@MainActivity)) "Encryption key saved (E2E on)."
                    else if (value.isEmpty()) "Encryption key cleared (E2E off)."
                    else "Key saved but invalid: it must decode to 32 bytes."
                )
                setKeyEditing(false)
                refreshStatus()
            } else {
                setKeyEditing(true)
                relayKeyField.requestFocus()
            }
        }
        keyEditBtn?.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            .apply { marginStart = dp(8) }
        keyRow.addView(keyEditBtn)
        keyEyeBtn = iconButton(R.drawable.ic_eye, "Show or hide the key") {
            keyShown = !keyShown
            keyEyeBtn?.setImageResource(
                if (keyShown) R.drawable.ic_eye_off else R.drawable.ic_eye
            )
            relayKeyField.inputType = InputType.TYPE_CLASS_TEXT or
                if (keyShown) {
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
        }
        keyEyeBtn?.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            .apply { marginStart = dp(8) }
        keyRow.addView(keyEyeBtn)
        val keyCopy = iconButton(R.drawable.ic_copy, "Copy the key") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(
                ClipData.newPlainText(
                    "bifrost key", relayKeyField.text.toString().trim()
                )
            )
            logOk("Encryption key copied to clipboard.")
        }
        keyCopy.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            .apply { marginStart = dp(8) }
        keyRow.addView(keyCopy)
        keyCard.addView(keyRow)
    }


    /**
     * One-sheet relay setup (UX audit finding 4): address and
     * encryption key go in together, saving validates and enables in
     * a single action, and the bridge token (generated by this
     * phone) sits one copy away for the agent. The Relay tab fields
     * stay editable afterwards for individual changes.
     */
    private fun showRelaySetupSheet() {
        lateinit var urlField: EditText
        lateinit var keyField: EditText
        lateinit var status: TextView
        val dialog = bottomSheet("Set up the relay") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Everything the relay needs, in one place. " +
                    "Saving checks the address, stores the key and " +
                    "enables the relay in a single step."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            urlField = sheetField("Relay URL (https://...)")
            urlField.setText(Connections.relayUrl(this@MainActivity))
            sheet.addView(urlField)
            keyField = sheetField(
                "Encryption key (base64, blank = off)", password = true
            )
            keyField.setText(Connections.relayKey(this@MainActivity))
            sheet.addView(keyField)
            status = TextView(this).apply {
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(10), 0, 0)
            }
            sheet.addView(status)
            sheet.addView(buttonRow(
                pillButton("Save and enable", primary = true) {
                    val url = urlField.text.toString().trim()
                    val uri = try {
                        java.net.URI(url)
                    } catch (e: Exception) {
                        null
                    }
                    if (uri == null || uri.scheme != "https" ||
                        uri.host.isNullOrBlank()
                    ) {
                        status.text =
                            "The relay URL must be a full https address."
                    } else {
                        val key = keyField.text.toString().trim()
                        val keyOk = key.isEmpty() || try {
                            android.util.Base64.decode(
                                key, android.util.Base64.DEFAULT
                            ).size == 32
                        } catch (e: Exception) {
                            false
                        }
                        if (!keyOk) {
                            status.text = "That key does not decode " +
                                "to 32 bytes. Fix it or leave it blank."
                        } else {
                            RelayClient.setUrl(this@MainActivity, url)
                            Connections.setRelayKey(
                                this@MainActivity, key
                            )
                            RelayClient.setEnabled(
                                this@MainActivity, true
                            )
                            if (!keyEditing) {
                                relayKeyField.setText(key)
                            }
                            logOk("Relay set up and enabled.")
                            activeSheet?.dismiss()
                            refreshStatus()
                        }
                    }
                }
            ))
        }
        activeSheet = dialog
    }

    private fun buildAgentPage(): ScrollView = page { root ->
        // Speaker icons animate while their reply is read aloud, and
        // tapping the playing one stops it; refresh on each transition.
        Inbox.onSpeakingChanged = {
            runOnUiThread {
                if (::agentHistoryBox.isInitialized && currentTab == 3) refreshAgent()
            }
        }
        val inboxCard = card(root, "AGENT INBOX")
        agentState = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        inboxCard.addView(agentState)
        agentNote = TextView(this).apply {
            textSize = 12f
            setTextColor(amber)
            setPadding(dp(2), dp(6), 0, 0)
        }
        inboxCard.addView(agentNote)
        // Composer: text field + one round icon button. The button is the
        // microphone (push-to-talk: hold to speak, release to send) and
        // becomes a send button while the field has text.
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        composerField = EditText(this).apply {
            hint = "Type or tap the mic\u2026"
            textSize = 14f
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            background = fieldDrawable()
            setPadding(dp(12), dp(11), dp(12), dp(11))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(simpleWatcher { updateComposerButton() })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                    sendTypedInstruction()
                    true
                } else false
            }
        }
        composerRow.addView(composerField)
        // The button lives in a fixed 58dp box with a pulse ring behind it:
        // the listening animation plays entirely inside the reserved box,
        // so no ancestor can clip the circle while it animates.
        val buttonWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginStart = dp(4) }
        }
        pulseRing = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), accent)
            }
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER)
        }
        buttonWrap.addView(pulseRing)
        composerButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(textPrimary)
            background = pillDrawable(Color.rgb(30, 39, 53), cardStroke)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
            isClickable = true
            // Toggle, not push-to-talk: one tap starts listening, the next
            // tap stops and sends. With text in the field it sends instead.
            setOnClickListener {
                when {
                    !composerField.text.isNullOrBlank() -> sendTypedInstruction()
                    listening -> if (micToggleAllowed()) stopListening()
                    else -> if (micToggleAllowed()) startListening()
                }
            }
        }
        buttonWrap.addView(composerButton)
        composerRow.addView(buttonWrap)
        inboxCard.addView(composerRow)
        composerStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(dp(2), dp(8), 0, 0)
            visibility = View.GONE
        }
        inboxCard.addView(composerStatus)
        inboxCard.addView(TextView(this).apply {
            text = "Instructions travel end-to-end encrypted through the relay; the agent carries them out and replies here."
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(10), 0, 0)
        })

        val historyCard = card(root, "HISTORY")
        agentHistoryBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyCard.addView(agentHistoryBox)

        val settings = card(root, "SETTINGS")
        agentMasterSwitch = Switch(this)
        settings.addView(switchRow(
            "Accept voice instructions",
            "Master switch for the agent inbox",
            agentMasterSwitch
        ) { on ->
            Inbox.setMaster(this@MainActivity, on)
            refreshAgent()
        })
        readAloudSwitch = Switch(this)
        settings.addView(switchRow(
            "Read replies aloud",
            "When off, replies arrive as notifications",
            readAloudSwitch
        ) { on ->
            Inbox.setReadAloud(this@MainActivity, on)
        })
        // Agent label: a tappable value line, same pattern as Devices.
        val labelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(10), 0, dp(2))
            setOnClickListener { showAgentLabelSheet() }
        }
        val labelTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        labelTexts.addView(TextView(this).apply {
            text = "Agent label"
            textSize = 15f
            setTextColor(textPrimary)
        })
        agentLabelValue = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
        }
        labelTexts.addView(agentLabelValue)
        labelRow.addView(labelTexts)
        labelRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        settings.addView(labelRow)
        // Speech language: the recognizer defaults to English on many
        // devices regardless of the system locale, so the language is
        // selectable and passed explicitly to the recognizer.
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(10), 0, dp(2))
            setOnClickListener { showSpeechLangSheet() }
        }
        val langTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        langTexts.addView(TextView(this).apply {
            text = "Speech language"
            textSize = 15f
            setTextColor(textPrimary)
        })
        speechLangValue = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
        }
        langTexts.addView(speechLangValue)
        langRow.addView(langTexts)
        langRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        settings.addView(langRow)
        bubbleSwitch = Switch(this)
        settings.addView(switchRow(
            "Floating voice bubble",
            "Tap it, speak, and the instruction sends when you stop",
            bubbleSwitch
        ) { on -> onBubbleToggle(on) })
        settings.addView(actionRow(
            icon = R.drawable.ic_close,
            title = "Clear instruction history",
            subtitle = "Removes the local history on this phone"
        ) {
            confirm(
                "Clear instruction history?",
                "The local history on this phone is removed. Instructions already delivered to the relay are not affected.",
                "Clear"
            ) {
                Inbox.clearHistory(this@MainActivity)
                refreshAgent()
            }
        })
    }

    private fun switchRow(
        label: String,
        subtitle: String?,
        switch: Switch,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(textPrimary)
        })
        if (subtitle != null) {
            texts.addView(TextView(this).apply {
                text = subtitle
                textSize = 12f
                setTextColor(textSecondary)
            })
        }
        row.addView(texts)
        switch.setOnCheckedChangeListener { _, checked -> onChange(checked) }
        row.addView(switch)
        return row
    }

    private fun refreshAgent() {
        if (!::agentHistoryBox.isInitialized) return
        speakerAnimators.forEach { it.cancel() }
        speakerAnimators.clear()
        val master = Inbox.masterOn(this)
        val relayOn = Connections.relayEnabled(this) &&
            Connections.relayUrl(this).isNotBlank()
        val hasKey = RelayCrypto.hasKey(this)
        agentState.text = when {
            !master -> "Agent inbox: Paused"
            !relayOn -> "Agent inbox: Relay not configured"
            else -> "Agent inbox: Active"
        }
        agentState.setTextColor(if (master && relayOn) green else textSecondary)
        agentNote.text = when {
            !master -> "Turn on \u201CAccept voice instructions\u201D below to use the inbox."
            !relayOn -> "Set the relay URL and enable the cloud relay in the Relay tab."
            !hasKey -> "Set the encryption key in the Relay tab: instructions are always end-to-end encrypted."
            else -> ""
        }
        agentNote.visibility = if (agentNote.text.isEmpty()) View.GONE else View.VISIBLE
        val composerReady = master && relayOn && hasKey
        if (::composerField.isInitialized) {
            composerField.isEnabled = composerReady
            composerButton.isEnabled = composerReady
            composerButton.alpha = if (composerReady) 1f else 0.45f
        }
        if (agentMasterSwitch.isChecked != master) {
            agentMasterSwitch.setOnCheckedChangeListener(null)
            agentMasterSwitch.isChecked = master
            agentMasterSwitch.setOnCheckedChangeListener { _, on ->
                Inbox.setMaster(this, on)
                refreshAgent()
            }
        }
        val readAloud = Inbox.readAloud(this)
        if (readAloudSwitch.isChecked != readAloud) {
            readAloudSwitch.setOnCheckedChangeListener(null)
            readAloudSwitch.isChecked = readAloud
            readAloudSwitch.setOnCheckedChangeListener { _, on ->
                Inbox.setReadAloud(this, on)
            }
        }
        agentLabelValue.text = Inbox.agentLabel(this)
        if (::speechLangValue.isInitialized) {
            speechLangValue.text = Inbox.speechLangLabel(Inbox.speechLang(this))
        }
        if (::bubbleSwitch.isInitialized) {
            bubbleSwitch.isChecked =
                VoiceBubble.isEnabled(this) && VoiceBubble.canDraw(this)
        }

        // History list.
        agentHistoryBox.removeAllViews()
        val items = Inbox.history(this)
        if (items.length() == 0) {
            agentHistoryBox.addView(TextView(this).apply {
                text = "No instructions yet."
                textSize = 13f
                setTextColor(textSecondary)
            })
            return
        }
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (i > 0) agentHistoryBox.addView(divider())
            agentHistoryBox.addView(historyItem(
                instrText = item.optString("text"),
                status = item.optString("status"),
                reply = item.optString("reply"),
                itemId = item.optString("id")
            ))
        }
    }

    private fun historyItem(
        instrText: String,
        status: String,
        reply: String,
        itemId: String
    ): LinearLayout {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        top.addView(TextView(this).apply {
            text = instrText
            textSize = 14f
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val (pillLabel, tone) = when (status) {
            "claimed" -> "Received" to accent
            "done" -> "Done" to green
            "failed" -> "Failed" to red
            else -> "Waiting" to amber
        }
        top.addView(TextView(this).apply {
            text = pillLabel
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(tone)
            background = pillDrawable(
                Color.argb(38, Color.red(tone), Color.green(tone), Color.blue(tone)),
                Color.TRANSPARENT
            )
            setPadding(dp(9), dp(3), dp(9), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
        })
        block.addView(top)
        if (reply.isNotEmpty()) {
            val replyRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(0, dp(6), 0, 0)
            }
            replyRow.addView(TextView(this).apply {
                text = reply
                textSize = 13f
                setTextColor(textSecondary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val playing = Inbox.isSpeaking(itemId)
            replyRow.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_speaker)
                setColorFilter(if (playing) accent else textSecondary)
                isClickable = true
                setPadding(dp(6), dp(2), dp(2), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginStart = dp(6) }
                if (playing) {
                    // Pulse while this reply is being read aloud.
                    val anim = android.animation.ValueAnimator.ofFloat(1f, 1.3f).apply {
                        duration = 420
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        addUpdateListener { a ->
                            val v = a.animatedValue as Float
                            scaleX = v
                            scaleY = v
                        }
                        start()
                    }
                    speakerAnimators.add(anim)
                }
                setOnClickListener {
                    // Tap while playing stops the audio; otherwise replay.
                    if (Inbox.isSpeaking(itemId)) {
                        Inbox.stopSpeaking()
                    } else {
                        Inbox.speak(this@MainActivity, reply, itemId)
                    }
                }
            })
            block.addView(replyRow)
        }
        return block
    }

    /** The bubble needs the draw-over-other-apps permission; without it
     *  the toggle routes to the system settings screen and completes on
     *  return (see onResume). */
    private fun onBubbleToggle(on: Boolean) {
        if (!on) {
            VoiceBubble.setEnabled(this, false)
            VoiceBubble.sync()
            return
        }
        if (!VoiceBubble.canDraw(this)) {
            pendingBubbleEnable = true
            bubbleSwitch.isChecked = false
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                pendingBubbleEnable = false
            }
            refreshAgent()
            return
        }
        VoiceBubble.setEnabled(this, true)
        BridgeService.start(this)
        VoiceBubble.sync()
    }

    private fun showSpeechLangSheet() {
        bottomSheet("Speech language") { sheet ->
            val current = Inbox.speechLang(this@MainActivity)
            for (code in listOf("system", "es-MX", "en-US")) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(0, dp(12), 0, dp(12))
                    setOnClickListener {
                        Inbox.setSpeechLang(this@MainActivity, code)
                        dismissSheetOf(it)
                        refreshAgent()
                    }
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = Inbox.speechLangLabel(code)
                    textSize = 15f
                    setTextColor(textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                if (code == current) {
                    row.addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(accent)
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    })
                }
                sheet.addView(row)
            }
        }
    }

    private fun showAgentLabelSheet() {
        bottomSheet("Agent label") { sheet ->
            val field = sheetField("Label").apply {
                setText(Inbox.agentLabel(this@MainActivity))
            }
            sheet.addView(field)
            sheet.addView(buttonRow(
                pillButton("Cancel") { dismissSheetOf(it) },
                pillButton("Save", primary = true) {
                    val value = field.text.toString().trim()
                    if (value.isNotEmpty()) Inbox.setAgentLabel(this@MainActivity, value)
                    dismissSheetOf(it)
                    refreshAgent()
                }
            ))
        }
    }

    // --- composer: push-to-talk + typed instructions ----------------------

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BLE) {
            val retry = blePermRetry
            blePermRetry = null
            if (BleClient.hasPermissions(this)) {
                retry?.invoke()
            }
            refreshPermissions()
        }
        if (requestCode == REQ_NEARBY_WIFI) {
            val retry = wifiPermRetry
            wifiPermRetry = null
            if (android.os.Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(
                    android.Manifest.permission.NEARBY_WIFI_DEVICES
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                retry?.invoke()
            }
            refreshPermissions()
        }
        if (requestCode == REQ_RECORD_AUDIO && pendingTalk) {
            pendingTalk = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                setComposerStatus("Microphone ready: tap the mic button to talk.", accent)
            } else {
                audioDenied = true
                setComposerStatus("Microphone off: type your instruction instead.", amber)
            }
        }
    }

    private fun setComposerStatus(text: String, color: Int) {
        if (!::composerStatus.isInitialized) return
        composerStatus.text = text
        composerStatus.setTextColor(color)
        composerStatus.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateComposerButton() {
        if (!::composerButton.isInitialized) return
        val hasText = !composerField.text.isNullOrBlank()
        composerButton.setImageResource(
            when {
                listening -> R.drawable.ic_stop
                hasText -> R.drawable.ic_send
                else -> R.drawable.ic_mic
            }
        )
    }

    /** Debounce: a second tap within 700 ms of toggling is ignored, so a
     *  doubled tap event can't start and instantly stop the recording. */
    private fun micToggleAllowed(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMicToggleMs < 700) return false
        lastMicToggleMs = now
        return true
    }

    private fun composerBlockedReason(): String? {
        if (!Inbox.masterOn(this)) return "The inbox is paused."
        if (!Connections.relayEnabled(this) || Connections.relayUrl(this).isBlank()) {
            return "Configure and enable the cloud relay first."
        }
        if (!RelayCrypto.hasKey(this)) return "Set the encryption key in the Relay tab first."
        return null
    }

    private fun sendTypedInstruction() {
        val text = composerField.text.toString().trim()
        if (text.isEmpty()) return
        composerBlockedReason()?.let {
            setComposerStatus(it, amber)
            return
        }
        sendInstruction(text, clearField = true)
    }

    private fun sendInstruction(text: String, clearField: Boolean) {
        setComposerStatus("Sending\u2026", textSecondary)
        Inbox.send(this, text) { ok, err ->
            runOnUiThread {
                if (ok) {
                    if (clearField && ::composerField.isInitialized) composerField.text.clear()
                    setComposerStatus("Sent.", green)
                    logOk("Instruction sent to the agent.")
                    refreshAgent()
                } else {
                    setComposerStatus(err ?: "Send failed.", amber)
                }
            }
        }
    }

    private fun startListening() {
        composerBlockedReason()?.let {
            setComposerStatus(it, amber)
            return
        }
        val granted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            if (!audioDenied) {
                pendingTalk = true
                requestPermissions(
                    arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO
                )
            } else {
                setComposerStatus("Microphone off: type your instruction instead.", amber)
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setComposerStatus(
                "Speech recognition is not available on this device; type instead.", amber
            )
            return
        }
        // A new session starts the walk clean: if a past language
        // rejection stepped the recognizer down, rebuild it at the
        // best service with the chosen language back on.
        if (recognizerKindIndex != 0 || recognizerLangDropped) {
            recognizerKindIndex = 0
            recognizerLangDropped = false
            recognizer?.destroy()
            recognizer = null
        }
        listening = true
        startPulse()
        updateComposerButton()
        setComposerStatus("Listening\u2026 tap again to stop.", accent)
        // One recognizer instance is reused across sessions, built by
        // RecognizerFactory with the most reliable service on the
        // device: destroying and recreating it on every tap, on the
        // platform-default service, is what made the mic inconsistent.
        val freshRecognizer = recognizer == null
        if (freshRecognizer) {
            if (recognizerKinds.isEmpty()) {
                recognizerKinds = RecognizerFactory.availableKinds(this)
            }
            recognizer = RecognizerFactory.create(
                this, recognizerKinds[recognizerKindIndex]
            ).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    listening = false
                    stopPulse()
                    updateComposerButton()
                    val best = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!best.isNullOrBlank()) {
                        // Transcribe into the field; sending stays manual so
                        // the user can review or edit before it goes out.
                        composerField.setText(best.trim())
                        composerField.setSelection(composerField.text.length)
                        updateComposerButton()
                        setComposerStatus("Transcribed. Review it, then tap send.", green)
                    } else {
                        setComposerStatus("Didn't catch that. Try again, or type it.", amber)
                    }
                }

                override fun onPartialResults(partial: Bundle?) {
                    val best = partial
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!best.isNullOrBlank()) {
                        setComposerStatus("Listening: $best", accent)
                    }
                }

                override fun onError(error: Int) {
                    // Language rejected by this service: walk down the
                    // fallback chain (the next services WITH the
                    // language, then without it) instead of dying.
                    // Error 12 is exactly this, and it is what a service
                    // that cannot do the selected language answers.
                    if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) &&
                        listening && stepDownRecognizer()
                    ) {
                        logWarn(
                            "Speech: ${Inbox.speechLang(this@MainActivity)} " +
                                "rejected by ${RecognizerFactory.lastChoice} " +
                                "(error $error)"
                        )
                        setComposerStatus(
                            "That speech service can't do your language; switching…",
                            amber
                        )
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ if (listening) startListening() }, 300)
                        return
                    }
                    // Transient service failures (busy, too many requests,
                    // an instant no-match from a service hiccup): restart
                    // the session instead of dying, bounded, and only
                    // while the user has not cancelled. The default
                    // service on Samsung phones fails this way at random,
                    // which is what made the mic feel inconsistent.
                    if (listening && recognizerRetries < 2 &&
                        (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == 10 || error == 11)
                    ) {
                        recognizerRetries++
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ if (listening) startListening() }, 400)
                        return
                    }
                    // Unrecoverable errors wedge the instance; drop it so
                    // the next tap builds a fresh one.
                    if (error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    ) {
                        recognizer?.destroy()
                        recognizer = null
                    }
                    stopPulse()
                    listening = false
                    recognizerRetries = 0
                    updateComposerButton()
                    setComposerStatus(
                        "Didn't catch that (error $error). Try again, or type it.", amber
                    )
                }

                override fun onReadyForSpeech(params: Bundle?) {
                    recognizerRetries = 0
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(composerIntent())
            }
        }
        if (!freshRecognizer) {
            recognizer?.startListening(composerIntent())
        } else {
            log("Speech service: ${RecognizerFactory.lastChoice}")
        }
    }

    /**
     * Fallback chain for language rejections: walk the remaining
     * services WITH the chosen language first (another service may
     * accept it), and only when every service has rejected it, walk
     * them again without it. The old order dropped the language on
     * the first service, whose default (English on many phones) then
     * won the session and stuck for later ones. False when the chain
     * is exhausted.
     */
    private fun stepDownRecognizer(): Boolean {
        if (!recognizerLangDropped &&
            recognizerKindIndex + 1 < recognizerKinds.size
        ) {
            recognizerKindIndex++
            recognizer?.destroy()
            recognizer = null
            return true
        }
        if (!recognizerLangDropped && Inbox.speechLang(this) != "system") {
            recognizerLangDropped = true
            recognizerKindIndex = 0
            recognizer?.destroy()
            recognizer = null
            return true
        }
        if (recognizerKindIndex + 1 < recognizerKinds.size) {
            recognizerKindIndex++
            recognizer?.destroy()
            recognizer = null
            return true
        }
        return false
    }

    private fun composerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // NOTE: no EXTRA_PREFER_OFFLINE. Forcing offline made the
            // session die instantly whenever the selected language had
            // no offline model installed (e.g. Spanish), which looked
            // exactly like the mic tap toggling itself back off.
            // The recognizer falls back to English on many devices when
            // no language is passed; send the user's pick explicitly.
            val lang = Inbox.speechLang(this@MainActivity)
            if (lang != "system" && !recognizerLangDropped) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            }
        }

    private fun stopListening() {
        stopPulse()
        listening = false
        updateComposerButton()
        setComposerStatus("Transcribing\u2026", textSecondary)
        try {
            recognizer?.stopListening()
        } catch (e: Exception) {
            // Results may still arrive; nothing to do if it already stopped.
        }
    }

    /** Expanding ring inside the reserved 58dp box while listening. */
    private fun startPulse() {
        composerButton.background = pillDrawable(Color.rgb(140, 40, 52), Color.TRANSPARENT)
        pulseAnimator?.cancel()
        pulseRing.scaleX = 0.79f
        pulseRing.scaleY = 0.79f
        pulseAnimator = android.animation.ValueAnimator.ofFloat(0.79f, 1f).apply {
            duration = 900
            repeatMode = android.animation.ValueAnimator.RESTART
            repeatCount = android.animation.ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                pulseRing.scaleX = v
                pulseRing.scaleY = v
                pulseRing.alpha = 1.1f - v
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (::pulseRing.isInitialized) {
            pulseRing.alpha = 0f
            pulseRing.scaleX = 0.79f
            pulseRing.scaleY = 0.79f
        }
        if (::composerButton.isInitialized) {
            composerButton.background = pillDrawable(Color.rgb(30, 39, 53), cardStroke)
        }
    }

    private fun permState(): TextView = TextView(this).apply {
        textSize = 12f
        setTextColor(textSecondary)
    }

    private fun refreshPermissions() {
        fun state(view: TextView?, granted: Boolean) {
            view?.apply {
                text = if (granted) "Granted" else "Not granted"
                setTextColor(if (granted) green else amber)
            }
        }
        state(
            notifPermState,
            android.os.Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        )
        state(overlayPermState, VoiceBubble.canDraw(this))
        val pm = getSystemService(android.os.PowerManager::class.java)
        state(batteryPermState, pm?.isIgnoringBatteryOptimizations(packageName) == true)
        state(
            wifiPermState,
            android.os.Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(
                    android.Manifest.permission.NEARBY_WIFI_DEVICES
                ) == PackageManager.PERMISSION_GRANTED
        )
        state(alarmPermState, ScheduleAlarms.canScheduleExact(this))
        state(
            micPermState,
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
        state(installPermState, Updater.canInstall(this))
        state(listenerPermState, Senses.listenerGranted(this))
        state(blePermState, BleClient.hasPermissions(this))
        fun onOff(view: TextView?, on: Boolean) {
            view?.apply {
                text = if (on) "On" else "Off"
                setTextColor(if (on) green else amber)
            }
        }
        onOff(notifEventsState, Senses.notificationsEnabled(this))
        onOff(approvalsState, ApprovalGate.enabled(this))
        presenceState?.apply {
            if (!Presence.homeSet(this@MainActivity)) {
                text = "Not set"
                setTextColor(amber)
            } else {
                val s = Presence.state(this@MainActivity)
                text = when (s) {
                    "home" -> "Home"
                    "away" -> "Away"
                    else -> "Unknown"
                }
                setTextColor(if (s == "home") green else amber)
            }
        }
    }

    private fun showPresenceSheet() {
        bottomSheet("Home network") { sheet ->
            val label = Presence.homeLabel(this@MainActivity)
            sheet.addView(TextView(this@MainActivity).apply {
                text = if (label != null) {
                    "Home: $label"
                } else {
                    "Presence is derived from the Wi-Fi network you mark " +
                        "as home. Only the home or away state is reported."
                }
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, dp(6))
            })
            val (ssid, _) = Presence.currentWifi(this@MainActivity)
            val markRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setPadding(0, dp(12), 0, dp(12))
                setOnClickListener {
                    it.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                    if (!Presence.locationGranted(this@MainActivity)) {
                        requestPermissions(
                            arrayOf(
                                android.Manifest.permission
                                    .ACCESS_FINE_LOCATION
                            ),
                            REQ_LOCATION
                        )
                        logError(
                            "Location permission is needed to read the " +
                                "network name. Grant it and tap again."
                        )
                    } else {
                        val marked = Presence.markHome(this@MainActivity)
                        if (marked != null) {
                            logOk("Home network marked: $marked")
                            refreshPermissions()
                            activeSheet?.dismiss()
                        } else {
                            logError("Connect to your home Wi-Fi first.")
                        }
                    }
                }
            }
            markRow.addView(TextView(this@MainActivity).apply {
                text = if (ssid != null) {
                    "Mark \"$ssid\" as home"
                } else {
                    "Mark current network as home"
                }
                textSize = 15f
                setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            sheet.addView(markRow)
            if (label != null) {
                val clearRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(0, dp(12), 0, dp(12))
                    setOnClickListener {
                        it.performHapticFeedback(
                            android.view.HapticFeedbackConstants.VIRTUAL_KEY
                        )
                        Presence.clearHome(this@MainActivity)
                        refreshPermissions()
                        activeSheet?.dismiss()
                    }
                }
                clearRow.addView(TextView(this@MainActivity).apply {
                    text = "Clear home network"
                    textSize = 15f
                    setTextColor(textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                sheet.addView(clearRow)
            }
        }
    }

    private fun showUpdateChannelSheet() {
        bottomSheet("Update channel") { sheet ->
            val current = Updater.channel(this@MainActivity)
            val options = listOf(
                Triple(Updater.CHANNEL_STABLE, "Stable", "Curated releases"),
                Triple(Updater.CHANNEL_TESTS, "Tests", "Per-PR test builds")
            )
            for ((code, label, _) in options) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(0, dp(12), 0, dp(12))
                    setOnClickListener {
                        Updater.setChannel(this@MainActivity, code)
                        dismissSheetOf(it)
                        updateChannelValue?.text = label
                        fetchUpdates()
                    }
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 15f
                    setTextColor(textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                if (code == current) {
                    row.addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(accent)
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    })
                }
                sheet.addView(row)
            }
        }
    }

    private var showAllStables = false
    private var lastStableBuild: Updater.Build? = null
    private var lastStables: List<Updater.Build> = emptyList()
    private var lastTests: List<Updater.Build> = emptyList()

    private fun fetchUpdates() {
        if (updatesBusy) return
        updatesBusy = true
        updatesStatus?.text = "Checking…"
        Updater.fetch { stable, stables, tests, error ->
            runOnUiThread {
                updatesBusy = false
                renderUpdates(stable, stables, tests, error)
            }
        }
    }

    private fun renderUpdates(
        stable: Updater.Build?,
        stables: List<Updater.Build>,
        tests: List<Updater.Build>,
        error: String?
    ) {
        val body = updatesBody ?: return
        body.removeAllViews()
        lastStableBuild = stable
        lastStables = stables
        lastTests = tests
        if (error != null) {
            updatesStatus?.text = "Could not check for updates."
            logError("Update check failed: $error")
            return
        }
        if (Updater.channel(this) == Updater.CHANNEL_TESTS) {
            if (tests.isEmpty()) {
                updatesStatus?.text = "No test builds published yet."
                return
            }
            updatesStatus?.text = "${tests.size} test build(s) available"
            for (build in tests) body.addView(updateBuildRow(build))
        } else {
            // Only the latest stable shows by default (Luis,
            // 2026-12-14); a button expands the full history. Older
            // rows say plainly that Android refuses a downgrade
            // install; the installed one is marked.
            if (stable == null) {
                updatesStatus?.text = "No stable release found."
                return
            }
            updatesStatus?.text = when {
                Updater.isNewer(stable, this) -> "Update available"
                Updater.isAheadOf(stable, this) ->
                    "Ahead of the latest stable " +
                        "(${stable.versionName ?: stable.tag}): " +
                        "this is a test build."
                else ->
                    "You are on the latest stable " +
                        "(${Updater.installedVersionName(this)})."
            }
            val shown = if (showAllStables) stables else stables.take(1)
            for (build in shown) body.addView(updateBuildRow(build))
            if (stables.size > 1) {
                val toggle = pillButton(
                    if (showAllStables) {
                        "Show only the latest"
                    } else {
                        "See all ${stables.size} stable releases"
                    }
                ) {
                    showAllStables = !showAllStables
                    renderUpdates(
                        lastStableBuild, lastStables, lastTests, null
                    )
                }
                body.addView(buttonRow(toggle))
            }
        }
    }

    private fun updateBuildRow(build: Updater.Build): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val title = when {
            build.prNumber != null -> "PR #${build.prNumber} · ${build.name}"
            build.prerelease -> build.name
            else -> "Bifröst ${build.versionName ?: build.tag}"
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(textPrimary)
        })
        val installable = Updater.isInstallable(build, this)
        val meta = StringBuilder(build.sizeText())
        build.versionCode?.let { meta.append(" · versionCode ").append(it) }
        if (build.versionCode != null &&
            build.versionCode == Updater.installedVersionCode(this)
        ) {
            meta.append(" · installed")
        }
        if (!installable) {
            meta.append(" · older than your current version, Android will refuse it")
        }
        box.addView(TextView(this).apply {
            text = meta.toString()
            textSize = 12f
            setTextColor(if (installable) textSecondary else amber)
        })
        val installButton = pillButton("Install", primary = installable) { v ->
            startInstall(build, v as Button)
        }
        box.addView(buttonRow(installButton))
        return box
    }

    private fun startInstall(build: Updater.Build, button: Button) {
        if (!Updater.canInstall(this)) {
            Updater.openInstallPermissionSettings(this)
            logWarn("Allow Bifröst to install updates, then tap Install again.")
            return
        }
        button.isEnabled = false
        button.text = "Downloading… 0%"
        Updater.download(this, build,
            progress = { pct ->
                runOnUiThread { button.text = "Downloading… $pct%" }
            },
            done = { file, error ->
                runOnUiThread {
                    button.isEnabled = true
                    button.text = "Install"
                    if (file != null) {
                        logOk("Update ${build.tag} downloaded and verified. " +
                            "Confirm the install to finish; reopen Bifröst afterwards.")
                        try {
                            Updater.install(this, file)
                        } catch (e: Exception) {
                            logError("Could not open the installer: ${e.message}")
                        }
                    } else {
                        logError("Update download failed: $error")
                    }
                }
            })
    }

    private fun buildMorePage(): ScrollView = page { root ->
        val security = card(root, "SECURITY")
        security.addView(actionRow(
            icon = R.drawable.ic_refresh,
            title = "Rotate token",
            subtitle = "Invalidate the current bridge token and mint a new one",
            onClick = {
                confirm(
                    "Rotate the bridge token?",
                    "The old token stops working immediately. The agent loses access until it receives the new token, and the relay's stored token hash must be updated to match.",
                    "Rotate"
                ) {
                    Connections.regenerateToken(this@MainActivity)
                    Notifier.security(this@MainActivity, "Token rotated")
                    tokenShown = false
                    logOk("Token rotated. Show the new token and share it with the agent.")
                    refreshStatus()
                }
            }
        ))
        security.addView(divider())
        security.addView(actionRow(
            icon = R.drawable.ic_shield,
            title = "Panic command",
            subtitle = "Remote self-destruct: relay off, ADB identity wiped, token rotated",
            onClick = {
                confirm(
                    "About the panic command",
                    "Panic is sent by the agent, not from this screen, so a thief holding the phone cannot trigger or block it. On panic the bridge confirms, then disables the relay, disconnects both devices, wipes its ADB identity (pairings become useless), clears the encryption key, rotates the token and stops the service.",
                    "Got it"
                ) {}
            }
        ))

        val permissionsCard = card(root, "PERMISSIONS")
        notifPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Notifications",
            subtitleView = notifPermState,
            onClick = {
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                ) {
                    if (!notifRequestTried) {
                        notifRequestTried = true
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            REQ_NOTIFICATIONS
                        )
                    } else {
                        try {
                            startActivity(
                                Intent(
                                    android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                ).putExtra(
                                    android.provider.Settings.EXTRA_APP_PACKAGE, packageName
                                )
                            )
                        } catch (e: Exception) {
                            logError("Could not open notification settings.")
                        }
                    }
                } else {
                    logOk("Notifications already granted.")
                }
            }
        ))
        permissionsCard.addView(divider())
        overlayPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_eye,
            title = "Display over other apps",
            subtitleView = overlayPermState,
            onClick = {
                if (VoiceBubble.canDraw(this@MainActivity)) {
                    logOk("Overlay permission already granted.")
                } else {
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        logError("Could not open overlay settings.")
                    }
                }
            }
        ))
        permissionsCard.addView(divider())
        wifiPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_serial,
            title = "Nearby Wi-Fi",
            subtitleView = wifiPermState,
            onClick = {
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(
                        android.Manifest.permission.NEARBY_WIFI_DEVICES
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(
                        arrayOf(
                            android.Manifest.permission.NEARBY_WIFI_DEVICES
                        ),
                        REQ_NEARBY_WIFI
                    )
                } else {
                    logOk("Nearby Wi-Fi permission is already granted.")
                }
            }
        ))
        permissionsCard.addView(divider())
        batteryPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_power,
            title = "Battery unrestricted",
            subtitleView = batteryPermState,
            onClick = {
                val pm = getSystemService(android.os.PowerManager::class.java)
                if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
                    logOk("Battery is already unrestricted.")
                } else {
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings
                                    .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        try {
                            startActivity(
                                Intent(
                                    android.provider.Settings
                                        .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                )
                            )
                        } catch (e2: Exception) {
                            logError("Could not open battery settings.")
                        }
                    }
                }
            }
        ))
        permissionsCard.addView(divider())
        alarmPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_refresh,
            title = "Exact alarms",
            subtitleView = alarmPermState,
            onClick = {
                if (ScheduleAlarms.canScheduleExact(this@MainActivity)) {
                    logOk("Exact alarms already granted.")
                } else if (android.os.Build.VERSION.SDK_INT >= 31) {
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings
                                    .ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        logError("Could not open alarm settings.")
                    }
                }
            }
        ))
        permissionsCard.addView(divider())
        micPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_mic,
            title = "Microphone",
            subtitleView = micPermState,
            onClick = {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    logOk("Microphone already granted.")
                } else {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO
                    )
                }
            }
        ))
        permissionsCard.addView(divider())
        installPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Install updates",
            subtitleView = installPermState,
            onClick = {
                if (Updater.canInstall(this@MainActivity)) {
                    logOk("Update installs already allowed.")
                } else {
                    Updater.openInstallPermissionSettings(this@MainActivity)
                }
            }
        ))
        permissionsCard.addView(divider())
        listenerPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_eye,
            title = "Notification access",
            subtitleView = listenerPermState,
            onClick = {
                if (Senses.listenerGranted(this@MainActivity)) {
                    logOk("Notification access already granted.")
                } else {
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings
                                    .ACTION_NOTIFICATION_LISTENER_SETTINGS
                            )
                        )
                    } catch (e: Exception) {
                        logError("Could not open notification access settings.")
                    }
                }
            }
        ))
        permissionsCard.addView(divider())
        blePermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Bluetooth",
            subtitleView = blePermState,
            onClick = {
                if (BleClient.hasPermissions(this@MainActivity)) {
                    logOk("Bluetooth already granted.")
                } else if (android.os.Build.VERSION.SDK_INT >= 31) {
                    requestPermissions(
                        arrayOf(
                            android.Manifest.permission.BLUETOOTH_SCAN,
                            android.Manifest.permission.BLUETOOTH_CONNECT
                        ),
                        REQ_BLE
                    )
                } else {
                    @Suppress("DEPRECATION")
                    requestPermissions(
                        arrayOf(
                            android.Manifest.permission.BLUETOOTH,
                            android.Manifest.permission
                                .ACCESS_FINE_LOCATION
                        ),
                        REQ_BLE
                    )
                }
            }
        ))
        permissionsCard.addView(divider())
        notifEventsState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Notification events",
            subtitleView = notifEventsState,
            onClick = {
                if (!Senses.listenerGranted(this@MainActivity)) {
                    try {
                        startActivity(
                            Intent(
                                android.provider.Settings
                                    .ACTION_NOTIFICATION_LISTENER_SETTINGS
                            )
                        )
                    } catch (e: Exception) {
                        logError("Could not open notification access settings.")
                    }
                } else {
                    Senses.setNotificationsEnabled(
                        this@MainActivity,
                        !Senses.notificationsEnabled(this@MainActivity)
                    )
                    refreshPermissions()
                }
            }
        ))
        permissionsCard.addView(divider())
        approvalsState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_shield,
            title = "Destructive approvals",
            subtitleView = approvalsState,
            onClick = {
                ApprovalGate.setEnabled(
                    this@MainActivity,
                    !ApprovalGate.enabled(this@MainActivity)
                )
                refreshPermissions()
            }
        ))
        permissionsCard.addView(divider())
        presenceState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Home network",
            subtitleView = presenceState,
            onClick = { showPresenceSheet() }
        ))

        val updates = card(root, "UPDATES")
        updates.addView(TextView(this).apply {
            text = "Installed: Bifröst ${Updater.installedVersionName(this@MainActivity)}" +
                " (${Updater.installedVersionCode(this@MainActivity)})"
            textSize = 13f
            setTextColor(textSecondary)
        })
        val channelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(10), 0, dp(2))
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                showUpdateChannelSheet()
            }
        }
        val channelTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        channelTexts.addView(TextView(this).apply {
            text = "Update channel"
            textSize = 15f
            setTextColor(textPrimary)
        })
        updateChannelValue = TextView(this).apply {
            text = if (Updater.channel(this@MainActivity) == Updater.CHANNEL_TESTS) {
                "Tests"
            } else {
                "Stable"
            }
            textSize = 12f
            setTextColor(textSecondary)
        }
        channelTexts.addView(updateChannelValue)
        channelRow.addView(channelTexts)
        channelRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        updates.addView(channelRow)
        updatesBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        updates.addView(updatesBody)
        // The status lives down here with the button (Luis,
        // 2026-12-14): with a long list, a "Checking..." at the
        // top of the card is feedback nobody sees.
        updatesStatus = TextView(this).apply {
            text = "Not checked yet"
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, dp(10), 0, dp(2))
        }
        updates.addView(updatesStatus)
        updates.addView(actionRow(
            icon = R.drawable.ic_refresh,
            title = "Check for updates",
            subtitle = "Reads the releases of the public repo"
        ) {
            fetchUpdates()
        })
        fetchUpdates()

        val about = card(root, "ABOUT")
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        about.addView(TextView(this).apply {
            text = "Bifröst $version · mx.xcv.bifrost"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        about.addView(TextView(this).apply {
            text = "Hosts a token-gated HTTP bridge on port ${BridgeServer.PORT} and drives this phone and a TV over ADB (TLS, own pairing identity)."
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, dp(6), 0, 0)
        })
        about.addView(buttonRow(
            pillButton("README") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/LuisAnaya/bifrost/blob/main/README.md")))
            }
        ))
        about.addView(TextView(this).apply {
            text = "ADB client: libadb-android (Apache-2.0 election) · Conscrypt bundled for Android 17 pairing"
            textSize = 11f
            setTextColor(textSecondary)
            setPadding(0, dp(8), 0, 0)
        })
    }

    // --- view factories ------------------------------------------------------

    private fun card(parent: LinearLayout, title: String?): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardFill)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), cardStroke)
            }
            setPadding(dp(18), dp(18), dp(18), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        if (title != null) {
            c.addView(TextView(this).apply {
                text = title
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.18f
                setTextColor(textSecondary)
                setPadding(0, 0, 0, dp(14))
            })
        }
        parent.addView(c)
        return c
    }

    private fun pillDrawable(fill: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(999).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun fieldDrawable(): GradientDrawable = GradientDrawable().apply {
        setColor(fieldFill)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), cardStroke)
    }

    /**
     * A square icon-only button (Luis, 2026-12-14): the app's actions
     * move to iconography, power for connect/disconnect and server
     * start/stop, eye and copy beside secret fields, a pencil for
     * edit mode. The content description carries the words.
     */
    private fun iconButton(
        icon: Int,
        desc: String,
        sizeDp: Int = 40,
        onClick: () -> Unit
    ): ImageView {
        val btn = ImageView(this).apply {
            setImageResource(icon)
            contentDescription = desc
            isClickable = true
            setColorFilter(textPrimary)
            background = GradientDrawable().apply {
                setColor(cardFill)
                setStroke(dp(1), cardStroke)
                cornerRadius = dp(sizeDp / 2).toFloat()
            }
            val pad = dp((sizeDp - 20) / 2)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        return btn
    }

    private fun pillButton(label: String, primary: Boolean = false, danger: Boolean = false, onClick: (View) -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            // One line, always: a wrapped label grows the pill and clips
            // against the row (the 1.5.0 "Connect port" bug).
            maxLines = 1
            setTextColor(
                when {
                    danger -> red
                    primary -> accent
                    else -> textPrimary
                }
            )
            background = pillDrawable(
                if (primary) Color.argb(38, 56, 225, 255) else Color.rgb(30, 39, 53),
                if (primary) accent else cardStroke
            )
            setPadding(dp(14), dp(4), dp(14), dp(4))
            // Every element answers the tap (Luis, 2026-12-14):
            // a light haptic tick lives in the shared builders, so
            // every button built from them has it.
            setOnClickListener { v ->
                v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick(v)
            }
        }
    }

    private fun buttonRow(vararg buttons: Button): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        buttons.forEachIndexed { i, b ->
            b.layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { if (i > 0) marginStart = dp(8) }
            row.addView(b)
        }
        return row
    }

    private fun dot(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            marginEnd = dp(10)
            topMargin = dp(5)
        }
    }

    private fun setDot(view: View, color: Int) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun deviceState(): TextView = TextView(this).apply {
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun deviceDetail(): TextView = TextView(this).apply {
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(textSecondary)
    }

    private fun deviceBlock(
        icon: Int,
        dotView: View,
        name: String,
        detail: TextView,
        editValue: TextView,
        powerView: ImageView,
        onHeaderTap: (View) -> Unit,
        onEdit: () -> Unit,
        editLabel: String
    ): LinearLayout {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(14))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        header.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(10)
                topMargin = dp(1)
            }
        })
        header.addView(dotView)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        nameRow.addView(TextView(this).apply {
            text = name
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            // The name gives way, never the state (Luis, 2026-12-14):
            // CONNECTED must not wrap under a long device name.
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        texts.addView(nameRow)
        detail.setPadding(0, dp(4), 0, 0)
        texts.addView(detail)
        header.addView(texts)
        // No Test button (UX audit finding 5): the status dot already
        // shows the passive truth, and tapping the header re-checks on
        // demand.
        header.isClickable = true
        header.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            onHeaderTap(it)
        }
        header.addView(powerView)
        block.addView(header)
        // The editable value is a tappable line of its own (pencil icon),
        // not a third button crowding the action row: the value is visible
        // at a glance and its editor opens on tap.
        val editRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(30), dp(12), 0, dp(2))
            setOnClickListener { onEdit() }
        }
        editRow.addView(TextView(this).apply {
            text = "$editLabel: "
            textSize = 12f
            setTextColor(textSecondary)
        })
        editValue.textSize = 12f
        editValue.typeface = Typeface.MONOSPACE
        editValue.setTextColor(textPrimary)
        editRow.addView(editValue)
        editRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_edit)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(6) }
        })
        block.addView(editRow)
        return block
    }

    /** A tappable settings-style row: icon, title, subtitle, chevron. */
    private fun actionRow(
        icon: Int,
        title: String,
        subtitle: String? = null,
        subtitleView: TextView? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(11), 0, dp(11))
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        row.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(accent)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) }
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(textPrimary)
        })
        if (subtitleView != null) {
            texts.addView(subtitleView)
        } else if (subtitle != null) {
            texts.addView(TextView(this).apply {
                text = subtitle
                textSize = 12f
                setTextColor(textSecondary)
            })
        }
        row.addView(texts)
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(textSecondary)
            rotation = -90f
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        return row
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(cardStroke)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(16)
            bottomMargin = dp(16)
        }
    }

    private fun sheetField(hint: String, number: Boolean = false, password: Boolean = false): EditText = EditText(this).apply {
        this.hint = hint
        if (number) inputType = InputType.TYPE_CLASS_NUMBER
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        textSize = 14f
        setTextColor(textPrimary)
        setHintTextColor(textSecondary)
        background = fieldDrawable()
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun simpleWatcher(after: () -> Unit): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = after()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }

    // --- dialogs and sheets ----------------------------------------------------

    /** Dark-styled confirmation dialog for state-breaking actions. */
    private fun confirm(title: String, message: String, confirmLabel: String, onConfirm: () -> Unit) {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
        }
        view.addView(TextView(this).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        view.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(textSecondary)
            setPadding(0, dp(8), 0, 0)
        })
        val dialog = android.app.AlertDialog.Builder(this)
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(confirmLabel) { _, _ -> onConfirm() }
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.rgb(22, 28, 38))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), cardStroke)
            })
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(textSecondary)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
        }
        dialog.show()
    }

    /** Bottom sheet with the glass card look; returns the dialog. */
    private fun bottomSheet(title: String, build: (LinearLayout) -> Unit): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.rgb(19, 25, 34))
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), cardStroke)
            }
            setPadding(dp(20), dp(10), dp(20), dp(24))
        }
        sheet.addView(View(this).apply {
            background = pillDrawable(Color.rgb(52, 64, 82), Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        })
        sheet.addView(TextView(this).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        build(sheet)
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        activeSheet = dialog
        dialog.show()
        return dialog
    }

    /** Custom select: a field-styled row that opens an option sheet. */
    private fun selectRow(
        parent: LinearLayout,
        label: String,
        options: List<String>,
        selected: Int,
        onSelect: (Int) -> Unit
    ) {
        val value = TextView(this).apply {
            text = options[selected]
            textSize = 14f
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = fieldDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            isClickable = true
        }
        row.addView(value)
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        row.setOnClickListener {
            var current = options.indexOf(value.text.toString())
            bottomSheet(label) { sheet ->
                options.forEachIndexed { i, option ->
                    val opt = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(13), 0, dp(13))
                        isClickable = true
                    }
                    opt.addView(TextView(this).apply {
                        text = option
                        textSize = 15f
                        setTextColor(textPrimary)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val check = ImageView(this).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(accent)
                        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                        visibility = if (i == current) View.VISIBLE else View.INVISIBLE
                    }
                    opt.addView(check)
                    opt.setOnClickListener {
                        value.text = option
                        onSelect(i)
                        dismissSheetOf(opt)
                    }
                    sheet.addView(opt)
                    if (i < options.size - 1) sheet.addView(divider())
                }
            }
        }
        parent.addView(row)
    }

    private var activeSheet: Dialog? = null

    private fun dismissSheetOf(view: View) {
        activeSheet?.dismiss()
        activeSheet = null
    }

    /** Pairing entry point: pick the kind of device, then its form. */
    private fun showPairTypeSheet() {
        bottomSheet("Pair a device") { sheet ->
            sheet.addView(actionRow(
                R.drawable.ic_tv, "Android device or TV",
                "Wireless debugging pairing code"
            ) {
                activeSheet?.dismiss()
                showPairSheet()
            })
            sheet.addView(actionRow(
                R.drawable.ic_camera, "Camera",
                "ONVIF camera: scan, address and password"
            ) {
                activeSheet?.dismiss()
                showCameraPairingSheet()
            })
            sheet.addView(actionRow(
                R.drawable.ic_bluetooth, "Bluetooth device",
                "BLE and classic serial: scan and pair"
            ) {
                activeSheet?.dismiss()
                showBlePairingSheet()
            })
            sheet.addView(actionRow(
                R.drawable.ic_serial, "Serial link",
                "OBD and serial devices over Wi-Fi TCP"
            ) {
                activeSheet?.dismiss()
                showLinkPairingSheet()
            })
        }
    }

    /**
     * Paired Bluetooth devices in Linked devices: one block per
     * record, rebuilt on every refresh. A block exists only while
     * the device is paired, like the camera's.
     */
    private fun refreshBleRows() {
        if (!::bleDevicesBox.isInitialized) return
        bleDevicesBox.removeAllViews()
        val list = Connections.bleDevices(this)
        val connected = BleClient.currentConnection()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val address = item.optString("address")
            if (address.isBlank()) continue
            val name = item.optString("name").ifBlank { "Bluetooth device" }
            val isConnected = connected != null &&
                connected.equals(address, ignoreCase = true)
            bleDevicesBox.addView(divider())
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            header.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_bluetooth)
                setColorFilter(textSecondary)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                    .apply {
                        marginEnd = dp(10)
                        topMargin = dp(1)
                    }
            })
            val dotView = dot()
            header.addView(dotView)
            setDot(dotView, when {
                isConnected -> green
                BleClient.connectFailed(address) -> red
                else -> amber
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val nameRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            nameRow.addView(TextView(this).apply {
                text = name
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            texts.addView(nameRow)
            val detailView = deviceDetail()
            detailView.text = address
            texts.addView(detailView)
            header.addView(texts)
            header.isClickable = true
            header.setOnClickListener { v ->
                v.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                val word = when {
                    isConnected -> "Connected"
                    BleClient.connectFailed(address) ->
                        "Last attempt failed"
                    else -> "Paired, not connected"
                }
                showDeviceLog(v, name, "ble:$address", "$word \u00b7 $address")
            }
            val blePower = iconButton(
                R.drawable.ic_power,
                if (isConnected) "Disconnect this device" else "Connect this device"
            ) {
                thread {
                    val r = BleClient.command(
                        this@MainActivity,
                        org.json.JSONObject()
                            .put(
                                "action",
                                if (isConnected) "disconnect" else "connect"
                            )
                            .put("address", address)
                    )
                    runOnUiThread {
                        if (isConnected) {
                            logOk("Disconnected.", "ble:$address")
                        } else if (r.optBoolean("ok")) {
                            logOk("Connected.", "ble:$address")
                        } else {
                            logError(
                                "Connect failed: " +
                                    r.optString("error", ""),
                                "ble:$address"
                            )
                        }
                        refreshStatus()
                    }
                }
            }
            blePower.setColorFilter(if (isConnected) green else textSecondary)
            header.addView(blePower)
            block.addView(header)
            block.addView(buttonRow(
                pillButton("Forget", danger = true) {
                    confirm(
                        "Forget this device?",
                        "Removes the device's address from this phone. " +
                            "The device itself is unchanged.",
                        "Forget"
                    ) {
                        thread {
                            if (isConnected) {
                                BleClient.command(
                                    this@MainActivity,
                                    org.json.JSONObject()
                                        .put("action", "disconnect")
                                )
                            }
                            Connections.removeBleDevice(
                                this@MainActivity, address
                            )
                            runOnUiThread {
                                logOk("Bluetooth device forgotten.", "ble:$address")
                                refreshStatus()
                            }
                        }
                    }
                }
            ))
            bleDevicesBox.addView(block)
        }
    }

    /**
     * Paired serial links in Linked devices: one block per record,
     * rebuilt on every refresh, mirroring the Bluetooth rows. A
     * block exists only while the target is paired.
     */
    private fun refreshLinkRows() {
        if (!::linkDevicesBox.isInitialized) return
        linkDevicesBox.removeAllViews()
        val list = Connections.linkTargets(this)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            val name = item.optString("name").ifBlank { "Serial link" }
            val transport = item.optString("transport")
            val detail = if (transport == "tcp") {
                val base = "Wi-Fi TCP \u00b7 ${item.optString("host")}:" +
                    "${item.optInt("port")}"
                val ssid = item.optString("ssid")
                if (ssid.isNotBlank()) "$base \u00b7 $ssid" else base
            } else {
                "Bluetooth classic \u00b7 ${item.optString("address")}"
            }
            val isOpen = StreamLinks.isOpen(id)
            val failed = StreamLinks.connectFailed(id)
            linkDevicesBox.addView(divider())
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            header.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_serial)
                setColorFilter(textSecondary)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                    .apply {
                        marginEnd = dp(10)
                        topMargin = dp(1)
                    }
            })
            val dotView = dot()
            header.addView(dotView)
            setDot(dotView, when {
                isOpen -> green
                failed -> red
                else -> amber
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val nameRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            nameRow.addView(TextView(this).apply {
                text = name
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            texts.addView(nameRow)
            val detailView = deviceDetail()
            detailView.text = detail
            texts.addView(detailView)
            header.addView(texts)
            header.isClickable = true
            header.setOnClickListener { v ->
                v.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                val word = when {
                    isOpen -> "Connected"
                    failed -> "Last attempt failed"
                    else -> "Paired, not connected"
                }
                showDeviceLog(v, name, "link:$id", "$word \u00b7 $detail")
            }
            val linkPower = iconButton(
                R.drawable.ic_power,
                if (isOpen) "Close this link" else "Open this link"
            ) {
                thread {
                    val r = StreamLinks.command(
                        this@MainActivity,
                        org.json.JSONObject()
                            .put(
                                "action",
                                if (isOpen) "close" else "open"
                            )
                            .put("target", id)
                    )
                    runOnUiThread {
                        if (isOpen) {
                            logOk("Link closed.", "link:$id")
                        } else if (r.optBoolean("ok")) {
                            logOk("Link open.", "link:$id")
                        } else {
                            val msg = r.optJSONObject("error")
                                ?.optString("message")
                                ?: r.optString("error")
                            logError(
                                "Open failed: $msg", "link:$id"
                            )
                        }
                        refreshStatus()
                    }
                }
            }
            linkPower.setColorFilter(if (isOpen) green else textSecondary)
            header.addView(linkPower)
            block.addView(header)
            block.addView(buttonRow(
                pillButton("Diagnostic", primary = true) {
                    showLinkDiagnostic(id, name)
                },
                pillButton("Forget", danger = true) {
                    confirm(
                        "Forget this link?",
                        "Removes the paired target from this phone. " +
                            "The device itself is unchanged.",
                        "Forget"
                    ) {
                        thread {
                            StreamLinks.command(
                                this@MainActivity,
                                org.json.JSONObject()
                                    .put("action", "close")
                                    .put("target", id)
                            )
                            Connections.removeLinkTarget(
                                this@MainActivity, id
                            )
                            runOnUiThread {
                                logOk(
                                    "Serial link forgotten.", "link:$id"
                                )
                                refreshStatus()
                            }
                        }
                    }
                }
            ))
            linkDevicesBox.addView(block)
        }
    }

    /**
     * On-device diagnostic for a paired serial link (Layer 9):
     * runs the matching profile over the link session with a live
     * terminal-style log; the structured report rides the event
     * outbox to the agent whenever delivery works again.
     */
    private fun showLinkDiagnostic(targetId: String, name: String) {
        lateinit var logView: TextView
        lateinit var scroll: android.widget.ScrollView
        lateinit var resultsBox: LinearLayout
        lateinit var runBtn: TextView
        val sb = SpannableStringBuilder()
        fun appendLine(text: String, tone: Int) {
            val start = sb.length
            sb.append(text).append("\n")
            val color = when (tone) {
                1 -> green
                2 -> red
                3 -> amber
                else -> null
            }
            if (color != null) {
                sb.setSpan(
                    ForegroundColorSpan(color), start, sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            logView.text = sb
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        fun startRun() {
            runBtn.isEnabled = false
            runBtn.alpha = 0.5f
            resultsBox.removeAllViews()
            resultsBox.visibility = View.GONE
            sb.clear()
            logView.text = ""
            thread {
                val report = LinkDiagnostic.diagnose(
                    this@MainActivity, targetId
                ) { line, tone ->
                    runOnUiThread { appendLine(line, tone) }
                }
                runOnUiThread {
                    runBtn.isEnabled = true
                    runBtn.alpha = 1f
                    runBtn.text = "Run again"
                    showDiagnosticResults(resultsBox, report)
                    refreshStatus()
                }
            }
        }
        bottomSheet("Diagnostic") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Runs the diagnostic profile for $name on " +
                    "this phone, step by step. The report is queued " +
                    "for your agent and leaves with the event outbox " +
                    "when the phone is back online."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            logView = TextView(this).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(textSecondary)
            }
            scroll = android.widget.ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                ).apply { topMargin = dp(10) }
                addView(logView)
            }
            sheet.addView(scroll)
            resultsBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            sheet.addView(resultsBox)
            runBtn = pillButton("Run diagnostic", primary = true) {
                startRun()
            }
            sheet.addView(buttonRow(runBtn))
        }
        Handler(Looper.getMainLooper()).postDelayed({ startRun() }, 350)
    }

    private fun showDiagnosticResults(
        box: LinearLayout, report: org.json.JSONObject
    ) {
        box.removeAllViews()
        if (!report.optBoolean("ok")) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        fun row(label: String, value: String) {
            box.addView(TextView(this).apply {
                text = "$label  $value"
                textSize = 13f
                setTextColor(textPrimary)
                setPadding(0, dp(3), 0, 0)
            })
        }
        box.addView(TextView(this).apply {
            text = "Results"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(0, dp(12), 0, dp(2))
        })
        report.optString("adapter").takeIf { it.isNotBlank() }
            ?.let { row("Adapter", it) }
        report.optString("vin").takeIf { it.isNotBlank() }
            ?.let { row("VIN", it) }
        val dtc = report.optJSONArray("dtc")
        if (dtc != null) {
            val codes = (0 until dtc.length()).map { dtc.optString(it) }
            row(
                "Fault codes",
                if (codes.isEmpty()) "None stored"
                else codes.joinToString(", ")
            )
        }
        val pids = report.optJSONArray("supported_pids")
        if (pids != null) row("Supported PIDs", "${pids.length()}")
    }

    /** BLE pairing: scan, tap a result, the record is stored. */
    private fun showBlePairingSheet() {
        var classicMode = false
        var toggleBox: LinearLayout? = null
        val found = LinkedHashMap<String, Pair<String, Int>>()
        var scanner: android.bluetooth.le.BluetoothLeScanner? = null
        var resultsBox: LinearLayout? = null
        var statusView: TextView? = null
        var scanBtn: Button? = null
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                val self = this
                val device = result.device ?: return
                val address = try {
                    device.address
                } catch (e: Exception) {
                    return
                }
                val name = (try {
                    device.name
                } catch (e: Exception) {
                    null
                }) ?: result.scanRecord?.deviceName ?: "Unknown device"
                val prev = found[address]
                if (prev == null || result.rssi > prev.second) {
                    found[address] = name to result.rssi
                }
                runOnUiThread {
                    val box = resultsBox ?: return@runOnUiThread
                    box.removeAllViews()
                    for ((addr, pair) in found) {
                        box.addView(actionRow(
                            R.drawable.ic_bluetooth, pair.first,
                            "$addr \u00b7 ${pair.second} dBm"
                        ) {
                            try {
                                scanner?.stopScan(self)
                            } catch (e: Exception) {
                                // Already stopped.
                            }
                            Connections.addBleDevice(
                                this@MainActivity, addr, pair.first
                            )
                            EventOutbox.emit(
                                this@MainActivity, "ble.paired",
                                device = "ble",
                                data = org.json.JSONObject()
                                    .put("name", pair.first)
                                    .put("address", addr)
                            )
                            activeSheet?.dismiss()
                            logOk("Bluetooth device paired: ${pair.first}.", "ble:$addr")
                            refreshStatus()
                        })
                    }
                }
            }
        }
        val dialog = bottomSheet("Pair a Bluetooth device") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Pairing only stores the device's name and address. " +
                    "The bridge connects when your agent uses the device " +
                    "and lets go when idle, so the device's own app keeps " +
                    "working."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            val tBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            toggleBox = tBox
            sheet.addView(tBox)
            val status = TextView(this).apply {
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(10), 0, 0)
            }
            statusView = status
            sheet.addView(status)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            resultsBox = box
            sheet.addView(box)
            fun renderToggle() {
                val tb = toggleBox ?: return
                tb.removeAllViews()
                tb.addView(buttonRow(
                    pillButton("BLE", primary = !classicMode) {
                        classicMode = false
                        renderToggle()
                        box.removeAllViews()
                        status.text = ""
                    },
                    pillButton("Classic (serial)", primary = classicMode) {
                        classicMode = true
                        renderToggle()
                        box.removeAllViews()
                        status.text = "Classic Bluetooth serial devices " +
                            "(SPP), like a Bluetooth OBD adapter. They " +
                            "pair as serial links and appear in Linked " +
                            "devices as serial links."
                    }
                ))
            }
            fun attemptClassicScan() {
                val manager = getSystemService(
                    BluetoothManager::class.java
                )
                val adapter = manager?.adapter
                when {
                    adapter == null -> status.text =
                        "This phone has no Bluetooth adapter."
                    !BleClient.hasPermissions(this@MainActivity) -> {
                        status.text =
                            "Asking for the Bluetooth permission\u2026"
                        blePermRetry = { attemptClassicScan() }
                        if (android.os.Build.VERSION.SDK_INT >= 31) {
                            requestPermissions(
                                arrayOf(
                                    android.Manifest.permission
                                        .BLUETOOTH_SCAN,
                                    android.Manifest.permission
                                        .BLUETOOTH_CONNECT
                                ),
                                REQ_BLE
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            requestPermissions(
                                arrayOf(
                                    android.Manifest.permission.BLUETOOTH,
                                    android.Manifest.permission
                                        .ACCESS_FINE_LOCATION
                                ),
                                REQ_BLE
                            )
                        }
                    }
                    !adapter.isEnabled -> status.text =
                        "Bluetooth is off on this phone."
                    else -> {
                        box.removeAllViews()
                        status.text = "Scanning\u2026"
                        scanBtn?.isEnabled = false
                        thread {
                            val r = StreamLinks.command(
                                this@MainActivity,
                                org.json.JSONObject()
                                    .put("action", "scan_classic")
                                    .put("seconds", 8)
                            )
                            runOnUiThread {
                                scanBtn?.isEnabled = true
                                val devices = r.optJSONArray("devices")
                                if (!r.optBoolean("ok") ||
                                    devices == null ||
                                    devices.length() == 0
                                ) {
                                    status.text = "No classic Bluetooth " +
                                        "devices found. Keep the device " +
                                        "awake and nearby, then scan again."
                                } else {
                                    status.text =
                                        "Tap a device to pair it."
                                    for (i in 0 until devices.length()) {
                                        val d = devices.optJSONObject(i)
                                            ?: continue
                                        val addr = d.optString("address")
                                        val nm = d.optString("name")
                                            .ifBlank { addr }
                                        val bonded = d.optBoolean("bonded")
                                        box.addView(actionRow(
                                            R.drawable.ic_bluetooth, nm,
                                            "$addr \u00b7 " +
                                                if (bonded) "paired"
                                                else "nearby"
                                        ) {
                                            thread {
                                                val pr = StreamLinks.command(
                                                    this@MainActivity,
                                                    org.json.JSONObject()
                                                        .put("action", "pair")
                                                        .put(
                                                            "transport", "spp"
                                                        )
                                                        .put("address", addr)
                                                        .put("name", nm)
                                                )
                                                runOnUiThread {
                                                    if (pr.optBoolean("ok")) {
                                                        val t = pr.optJSONObject(
                                                            "target"
                                                        )
                                                        val id = t?.optString(
                                                            "id"
                                                        ) ?: ""
                                                        activeSheet?.dismiss()
                                                        logOk(
                                                            "Bluetooth classic device paired: $nm.",
                                                            "link:$id"
                                                        )
                                                        refreshStatus()
                                                    } else {
                                                        status.text = pr
                                                            .optJSONObject("error")
                                                            ?.optString(
                                                                "message"
                                                            )
                                                            ?: "Pairing failed."
                                                    }
                                                }
                                            }
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            }
            fun attemptScan() {
                val manager = getSystemService(
                    BluetoothManager::class.java
                )
                val adapter = manager?.adapter
                when {
                    adapter == null -> status.text =
                        "This phone has no Bluetooth adapter."
                    !BleClient.hasPermissions(this@MainActivity) -> {
                        // Ask in place instead of routing the user to
                        // the Permissions section (UX audit finding 3);
                        // the result callback re-runs the scan.
                        status.text =
                            "Asking for the Bluetooth permission\u2026"
                        blePermRetry = { attemptScan() }
                        if (android.os.Build.VERSION.SDK_INT >= 31) {
                            requestPermissions(
                                arrayOf(
                                    android.Manifest.permission
                                        .BLUETOOTH_SCAN,
                                    android.Manifest.permission
                                        .BLUETOOTH_CONNECT
                                ),
                                REQ_BLE
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            requestPermissions(
                                arrayOf(
                                    android.Manifest.permission.BLUETOOTH,
                                    android.Manifest.permission
                                        .ACCESS_FINE_LOCATION
                                ),
                                REQ_BLE
                            )
                        }
                    }
                    !adapter.isEnabled -> status.text =
                        "Bluetooth is off on this phone."
                    else -> {
                        found.clear()
                        box.removeAllViews()
                        status.text = "Scanning for 6 seconds\u2026"
                        scanBtn?.isEnabled = false
                        scanner = adapter.bluetoothLeScanner
                        try {
                            scanner?.startScan(callback)
                        } catch (e: Exception) {
                            status.text = "Scan failed: ${e.message}"
                            scanBtn?.isEnabled = true
                        }
                        Handler(Looper.getMainLooper()).postDelayed({
                            try {
                                scanner?.stopScan(callback)
                            } catch (e: Exception) {
                                // Already stopped.
                            }
                            status.text = if (found.isEmpty()) {
                                "No devices found. Keep the device " +
                                    "awake and nearby, then scan again."
                            } else {
                                "Tap a device to pair it."
                            }
                            scanBtn?.isEnabled = true
                        }, 6_000)
                    }
                }
            }
            renderToggle()
            val btn = pillButton("Scan", primary = true) {
                if (classicMode) attemptClassicScan() else attemptScan()
            }
            scanBtn = btn
            sheet.addView(buttonRow(btn))
        }
        dialog.setOnDismissListener {
            try {
                scanner?.stopScan(callback)
            } catch (e: Exception) {
                // Already stopped.
            }
        }
    }

    private fun showPairSheet() {
        var target = 0
        lateinit var portField: EditText
        lateinit var codeField: EditText
        lateinit var statusRow: LinearLayout
        lateinit var statusIcon: ImageView
        lateinit var statusText: TextView
        lateinit var pairBtn: TextView
        val dialog = bottomSheet("Pair a device") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Open Wireless debugging on the target and choose “Pair device with pairing code”. Enter the port and code it shows."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            selectRow(sheet, "Target", listOf("This phone", "TV"), 0) { target = it }
            portField = sheetField("Pairing port", number = true)
            sheet.addView(portField)
            codeField = sheetField("6-digit pairing code", number = true)
            sheet.addView(codeField)
            statusRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, 0)
                visibility = View.GONE
            }
            statusIcon = ImageView(this).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(accent)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            }
            statusRow.addView(statusIcon)
            statusText = TextView(this).apply {
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            statusRow.addView(statusText)
            sheet.addView(statusRow)
            pairBtn = pillButton("Pair device", primary = true) {
                val port = portField.text.toString().toIntOrNull()
                val code = codeField.text.toString().trim()
                if (port == null || code.length != 6) {
                    statusIcon.visibility = View.GONE
                    statusText.text = "Enter the pairing port and the 6-digit code."
                    statusText.setTextColor(amber)
                    statusRow.visibility = View.VISIBLE
                } else {
                    pairBtn.isEnabled = false
                    pairBtn.alpha = 0.5f
                    portField.isEnabled = false
                    codeField.isEnabled = false
                    statusIcon.visibility = View.GONE
                    statusText.text = "Pairing…"
                    statusText.setTextColor(textSecondary)
                    statusRow.visibility = View.VISIBLE
                    pair(target == 0, port, code) { ok ->
                        if (ok) {
                            statusIcon.visibility = View.VISIBLE
                            statusText.text = "Connected"
                            statusText.setTextColor(accent)
                            refreshStatus()
                            android.os.Handler(android.os.Looper.getMainLooper())
                                .postDelayed({ activeSheet?.dismiss() }, 1200)
                        } else {
                            statusIcon.visibility = View.GONE
                            statusText.text =
                                "Pairing failed. Check the code and port, then try again."
                            statusText.setTextColor(red)
                            pairBtn.isEnabled = true
                            pairBtn.alpha = 1f
                            portField.isEnabled = true
                            codeField.isEnabled = true
                        }
                    }
                }
            }
            sheet.addView(buttonRow(pairBtn))
        }
        activeSheet = dialog
    }

    private fun showPhonePortDialog() {
        lateinit var field: EditText
        val dialog = bottomSheet("Phone connect port") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Blank means auto: the app finds the phone's wireless-debugging port itself (cached port first, then discovery). Set it only when auto fails; the port is on the Wireless debugging screen and changes when the toggle flips."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            field = sheetField("Connect port (blank = auto)", number = true)
            phoneManualPort?.let { field.setText(it.toString()) }
            sheet.addView(field)
            val save = pillButton("Save", primary = true) {
                phoneManualPort = field.text.toString().toIntOrNull()
                logOk("Phone connect port set to ${phoneManualPort?.toString() ?: "auto"}.", "phone")
                activeSheet?.dismiss()
            }
            sheet.addView(buttonRow(save))
        }
        activeSheet = dialog
    }

    private fun showTvEndpointDialog() {
        lateinit var field: EditText
        val dialog = bottomSheet("TV endpoint") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "The TV's wireless-debugging address, host:port. It survives reboots on most TVs; if the TV rotates it, read the new one from its Wireless debugging screen."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            field = sheetField("host:port").apply {
                setText(Connections.tvEndpoint(this@MainActivity))
                typeface = Typeface.MONOSPACE
            }
            sheet.addView(field)
            val save = pillButton("Save endpoint", primary = true) {
                Connections.setTvEndpoint(this@MainActivity, field.text.toString().trim())
                logOk("TV endpoint saved.", "tv")
                activeSheet?.dismiss()
                refreshStatus()
            }
            sheet.addView(buttonRow(save))
        }
        activeSheet = dialog
    }

    /**
     * Camera pairing (UX audit findings 1 and 2): discovery runs by
     * itself when the sheet opens, and Save probes the camera before
     * persisting anything, so a saved pairing is always a verified
     * one and always carries the label the probe read. There is no
     * separate Test step.
     */
    /**
     * Serial link pairing (Layer 9): Wi-Fi TCP targets. Classic
     * Bluetooth serial devices pair from the Bluetooth sheet
     * instead, next to BLE. Saving stores the target; nothing is
     * opened until the agent (or the row's power button) opens it.
     */
    private fun showLinkPairingSheet() {
        lateinit var nameField: EditText
        lateinit var hostField: EditText
        lateinit var portField: EditText
        lateinit var ssidField: EditText
        lateinit var wpaField: EditText
        lateinit var statusView: TextView

        fun doSave() {
            val name = nameField.text.toString().trim()
            val host = hostField.text.toString().trim()
            val port = portField.text.toString().trim()
                .toIntOrNull() ?: 0
            if (host.isBlank() || port !in 1..65535) {
                statusView.text =
                    "A host and a valid port are required."
                return
            }
            val body = org.json.JSONObject()
                .put("action", "pair")
                .put("transport", "tcp")
                .put("host", host)
                .put("port", port)
            if (name.isNotBlank()) body.put("name", name)
            val ssid = ssidField.text.toString().trim()
            if (ssid.isNotBlank()) body.put("ssid", ssid)
            val wpa = wpaField.text.toString()
            if (wpa.isNotBlank()) body.put("wpa", wpa)
            if (ssidField.text.toString().trim().isNotBlank() &&
                android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(
                    android.Manifest.permission.NEARBY_WIFI_DEVICES
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                statusView.text =
                    "Asking for the nearby Wi-Fi permission\u2026"
                wifiPermRetry = { doSave() }
                requestPermissions(
                    arrayOf(
                        android.Manifest.permission.NEARBY_WIFI_DEVICES
                    ),
                    REQ_NEARBY_WIFI
                )
                return
            }
            thread {
                val r = StreamLinks.command(this@MainActivity, body)
                runOnUiThread {
                    if (r.optBoolean("ok")) {
                        val t = r.optJSONObject("target")
                        val id = t?.optString("id") ?: ""
                        val nm = t?.optString("name") ?: name
                        logOk("Serial link paired: $nm.", "link:$id")
                        activeSheet?.dismiss()
                        refreshStatus()
                    } else {
                        statusView.text = r.optJSONObject("error")
                            ?.optString("message")
                            ?: "Could not save the link."
                    }
                }
            }
        }

        bottomSheet("Pair a serial link") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "A serial link is a paired byte-stream " +
                    "target on your network: a Wi-Fi OBD-II adapter " +
                    "or another serial-over-TCP device. The agent " +
                    "can only open links paired here. The adapter's " +
                    "network name is optional: fill it in and the " +
                    "app binds the session to that network without " +
                    "leaving your main Wi-Fi; its password is stored " +
                    "encrypted on this phone. Bluetooth serial " +
                    "devices pair from the Bluetooth sheet instead."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            nameField = sheetField("Name (e.g. OBD adapter)")
            sheet.addView(nameField)
            hostField = sheetField("Host (e.g. 192.168.0.10)")
            hostField.setText("192.168.0.10")
            sheet.addView(hostField)
            portField = sheetField("Port", number = true)
            portField.setText("35000")
            sheet.addView(portField)
            ssidField = sheetField("Adapter Wi-Fi name (optional)")
            sheet.addView(ssidField)
            wpaField = sheetField(
                "Adapter Wi-Fi password (optional)", password = true
            )
            sheet.addView(wpaField)
            statusView = TextView(this).apply {
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(8), 0, 0)
            }
            sheet.addView(statusView)
            sheet.addView(buttonRow(
                pillButton("Save", primary = true) { doSave() }
            ))
        }
    }

    private fun showCameraPairingSheet() {
        lateinit var addressField: EditText
        lateinit var passwordField: EditText
        lateinit var resultView: TextView
        lateinit var resultsBox: LinearLayout
        fun runDiscovery() {
            resultView.text = "Scanning the network\u2026"
            thread {
                val found = WsDiscovery.scan(this@MainActivity)
                runOnUiThread {
                    resultsBox.removeAllViews()
                    when {
                        found.isEmpty() -> resultView.text =
                            "No ONVIF cameras answered. " +
                                "Type the address instead."
                        found.size == 1 -> {
                            addressField.setText(found[0].host)
                            resultView.text =
                                "Found ${found[0].host}. " +
                                    "Address filled in automatically."
                        }
                        else -> {
                            resultView.text = "Tap a found camera to use it:"
                            for (item in found) {
                                resultsBox.addView(TextView(
                                    this@MainActivity
                                ).apply {
                                    text = "\u2022 ${item.host}"
                                    textSize = 14f
                                    setTextColor(textPrimary)
                                    setPadding(0, dp(6), 0, dp(6))
                                    isClickable = true
                                    setOnClickListener {
                                        addressField.setText(item.host)
                                    }
                                })
                            }
                        }
                    }
                }
            }
        }
        val dialog = bottomSheet("Pair a camera") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "The app scans the network for ONVIF cameras " +
                    "automatically. The password is the camera's " +
                    "local-access password (the one its app asks for " +
                    "to enable ONVIF/NVR access); it is stored " +
                    "encrypted on this phone. Saving tests the camera " +
                    "first: nothing is stored unless it answers."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            resultsBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            sheet.addView(resultsBox)
            addressField = sheetField("Camera address (e.g. 192.168.1.50)")
            val savedHost = Connections.cameraHost(this@MainActivity)
            if (savedHost.isNotBlank()) addressField.setText(savedHost)
            sheet.addView(addressField)
            passwordField = sheetField("Local-access password", password = true)
            sheet.addView(passwordField)
            resultView = TextView(this).apply {
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(8), 0, 0)
            }
            sheet.addView(resultView)
            sheet.addView(buttonRow(
                pillButton("Scan again") { runDiscovery() },
                pillButton("Save", primary = true) {
                    val host = addressField.text.toString().trim()
                    val typed = passwordField.text.toString()
                    if (host.isBlank()) {
                        resultView.text = "Type the camera's address first."
                    } else {
                        resultView.text = "Testing the camera\u2026"
                        // A blank password field keeps the saved one,
                        // so changing only the address stays possible.
                        val effective = typed.ifEmpty {
                            Connections.cameraPassword(this@MainActivity)
                        }
                        thread {
                            val result = CameraClient.testPairing(
                                this@MainActivity, host, effective
                            )
                            runOnUiThread {
                                if (result.optBoolean("ok")) {
                                    val label = listOfNotNull(
                                        result.optString("manufacturer", "")
                                            .ifBlank { null },
                                        result.optString("model", "")
                                            .ifBlank { null }
                                    ).joinToString(" ")
                                    Connections.setCameraHost(
                                        this@MainActivity, host
                                    )
                                    if (typed.isNotEmpty()) {
                                        Connections.setCameraPassword(
                                            this@MainActivity, typed
                                        )
                                    }
                                    val prefs = getSharedPreferences(
                                        "bifrost_camera", MODE_PRIVATE
                                    )
                                    val editor = prefs.edit()
                                    for (key in prefs.all.keys) {
                                        if (key.startsWith("svc_")) {
                                            editor.remove(key)
                                        }
                                    }
                                    if (label.isNotBlank()) {
                                        editor.putString("label", label)
                                    }
                                    editor.apply()
                                    EventOutbox.emit(
                                        this@MainActivity, "camera.paired",
                                        device = "camera",
                                        data = org.json.JSONObject()
                                            .put("host", host)
                                            .put("label", label)
                                    )
                                    logOk("Camera paired: $host.", "camera")
                                    activeSheet?.dismiss()
                                    refreshStatus()
                                } else {
                                    resultView.text = "Failed: " +
                                        result.optString("error", "") +
                                        " Nothing was saved."
                                }
                            }
                        }
                    }
                }
            ))
        }
        activeSheet = dialog
        runDiscovery()
    }

    /** The camera target the user picked last (UX audit finding 6). */
    private fun lastCameraTarget(): String =
        getSharedPreferences("bifrost_camera", MODE_PRIVATE)
            .getString("last_target", "tv") ?: "tv"

    private fun runCameraTarget(target: String) {
        getSharedPreferences("bifrost_camera", MODE_PRIVATE)
            .edit().putString("last_target", target).apply()
        when (target) {
            "phone" -> startActivity(
                android.content.Intent(
                    this@MainActivity, CameraViewActivity::class.java
                )
            )
            "pc" -> thread {
                val live = CameraClient.execute(
                    this@MainActivity,
                    org.json.JSONObject().put("action", "live_start")
                )
                val rtsp = CameraClient.currentRtspUrl(this@MainActivity)
                runOnUiThread {
                    val pcDialog = bottomSheet("Watch on a PC") { pc ->
                        pc.addView(TextView(this@MainActivity).apply {
                            text = "On a computer on this network:"
                            textSize = 13f
                            setTextColor(textSecondary)
                            setPadding(0, dp(6), 0, 0)
                        })
                        if (live.optBoolean("ok")) {
                            pc.addView(TextView(this@MainActivity).apply {
                                text = "Live (HLS): " +
                                    live.optString("url", "")
                                textSize = 13f
                                typeface = Typeface.MONOSPACE
                                setTextColor(textPrimary)
                                setTextIsSelectable(true)
                                setPadding(0, dp(8), 0, 0)
                            })
                        }
                        if (rtsp != null) {
                            pc.addView(TextView(this@MainActivity).apply {
                                text = "Stream (RTSP, for VLC): $rtsp"
                                textSize = 13f
                                typeface = Typeface.MONOSPACE
                                setTextColor(textPrimary)
                                setTextIsSelectable(true)
                                setPadding(0, dp(8), 0, 0)
                            })
                        }
                    }
                    activeSheet = pcDialog
                }
            }
            else -> thread {
                val result = CameraClient.execute(
                    this@MainActivity,
                    org.json.JSONObject().put("action", "show_tv")
                )
                runOnUiThread {
                    if (result.optBoolean("ok")) {
                        logOk("Camera is live on the TV.", "camera")
                    } else {
                        logError(
                            "Show on TV failed: " +
                                result.optString("error", ""),
                            "camera"
                        )
                    }
                }
            }
        }
    }

    private fun showCameraTargetsSheet() {
        val dialog = bottomSheet("Show camera on") { sheet ->
            sheet.addView(actionRow(
                R.drawable.ic_tv, "TV",
                "Live, on the paired TV"
            ) {
                activeSheet?.dismiss()
                runCameraTarget("tv")
            })
            sheet.addView(actionRow(
                R.drawable.ic_nav_devices, "This phone",
                "The in-app viewer"
            ) {
                activeSheet?.dismiss()
                runCameraTarget("phone")
            })
            sheet.addView(actionRow(
                R.drawable.ic_camera, "A PC",
                "A stream address for this network"
            ) {
                activeSheet?.dismiss()
                runCameraTarget("pc")
            })
        }
        activeSheet = dialog
    }

    // --- state ---------------------------------------------------------------

    private fun refreshStatus() {
        val running = BridgeService.isRunning()
        serverPill.text = if (running) "RUNNING · ${BridgeServer.PORT}" else "STOPPED"
        setDot(serverDot, if (running) green else gray)
        heroDots.forEach { setDot(it, if (running) green else gray) }
        heroState.text = if (running) "Bridge running" else "Bridge stopped"
        heroDetail.text = if (running) {
            "Listening on port ${BridgeServer.PORT} · token-gated"
        } else {
            "Start the server so the agent can reach this phone and the TV."
        }
        serverPower?.setColorFilter(if (running) green else textSecondary)
        serverPower?.contentDescription =
            if (running) "Stop the server" else "Start the server"
        val token = Connections.token(this)
        tokenView.text = if (tokenShown) token else "••••••••••••••••••••••••"

        // Color carries the state (Luis, 2026-12-14): green =
        // connected, amber = paired, red = the last attempt failed.
        val phoneUp = Connections.phoneIsUp()
        setDot(phoneDot, when {
            phoneUp -> green
            Connections.phoneHadError() -> red
            else -> amber
        })
        phoneDetail.text = listOfNotNull(
            Connections.phoneEndpoint ?: "127.0.0.1 (auto)",
            phoneModel
        ).joinToString(" · ")
        if (::phonePower.isInitialized) {
            phonePower.setColorFilter(if (phoneUp) green else textSecondary)
        }
        if (::phoneEditValue.isInitialized) {
            phoneEditValue.text = phoneManualPort?.toString() ?: "Auto"
        }

        val tvUp = Connections.tvIsUp()
        if (::tvPower.isInitialized) {
            tvPower.setColorFilter(if (tvUp) green else textSecondary)
        }
        setDot(tvDot, when {
            tvUp -> green
            Connections.tvHadError() -> red
            else -> amber
        })
        tvDetail.text = listOfNotNull(
            Connections.tvEndpoint(this),
            tvModel
        ).joinToString(" · ")
        if (::tvEditValue.isInitialized) {
            tvEditValue.text = Connections.tvEndpoint(this)
        }

        if (::cameraDot.isInitialized) {
            val camHost = Connections.cameraHost(this)
            val paired = !camHost.isNullOrBlank()
            if (::cameraDivider.isInitialized) {
                cameraDivider.visibility =
                    if (paired) View.VISIBLE else View.GONE
            }
            cameraPaired.visibility =
                if (paired) View.VISIBLE else View.GONE
            if (paired) {
                val label = getSharedPreferences(
                    "bifrost_camera", MODE_PRIVATE
                ).getString("label", null)
                // Paired is amber; green only while a live view
                // is actually running off this camera.
                setDot(cameraDot, if (HlsLive.isRunning()) green else amber)
                cameraDetail.text = listOfNotNull(camHost, label)
                    .joinToString(" · ")
                if (::cameraMotionDetail.isInitialized) {
                    cameraMotionDetail.text = CameraEvents.statusSummary()
                }
                cameraMotionSwitch?.let { sw ->
                    motionSyncing = true
                    sw.isChecked = CameraEvents.isRunning()
                    motionSyncing = false
                }
            }
        }
        refreshBleRows()
        refreshLinkRows()

        val relayOn = Connections.relayEnabled(this)
        relayState.text = (if (relayOn) "ON · ${RelayClient.status}" else "OFF") +
            if (RelayCrypto.hasKey(this)) " · E2E" else ""
        relayState.setTextColor(if (relayOn) green else textSecondary)
        if (::relayAddress.isInitialized) {
            val url = Connections.relayUrl(this)
            if (url.isBlank()) {
                relayAddress.text =
                    "No relay configured yet. Set it up so your agent " +
                        "can reach this bridge from anywhere."
                relayAddress.setTextColor(textSecondary)
            } else {
                relayAddress.text = url
                relayAddress.setTextColor(textPrimary)
            }
        }
        refreshAgent()
    }

    /** Read-only until the pencil says otherwise (Luis, 2026-12-14). */
    private fun setKeyEditing(on: Boolean) {
        keyEditing = on
        if (!::relayKeyField.isInitialized) return
        relayKeyField.keyListener = if (on) keyListener else null
        relayKeyField.isFocusable = on
        relayKeyField.isFocusableInTouchMode = on
        relayKeyField.isCursorVisible = on
        keyEditBtn?.setImageResource(
            if (on) R.drawable.ic_check else R.drawable.ic_edit
        )
        keyEditBtn?.contentDescription =
            if (on) "Save the key" else "Edit the key"
    }

    private fun delayedRefresh() {
        logView.postDelayed({ refreshStatus() }, 900)
    }

    // --- actions ---------------------------------------------------------------

    private fun pair(isPhone: Boolean, port: Int, code: String, onDone: (Boolean) -> Unit) {
        val host = if (isPhone) "127.0.0.1" else Connections.tvEndpoint(this).substringBefore(":")
        val conn = if (isPhone) Connections.phone else Connections.tv
        log("Pairing ${if (isPhone) "phone" else "TV"} at $host:$port ...", if (isPhone) "phone" else "tv")
        thread {
            try {
                val ok = conn.pair(host, port, code)
                if (ok) logOk("Pair result: $ok", if (isPhone) "phone" else "tv") else logError("Pair result: $ok", if (isPhone) "phone" else "tv")
                runOnUiThread { onDone(ok) }
                if (ok) {
                    Notifier.security(this, "Pairing completed")
                    if (isPhone) testPhone() else testTv()
                }
            } catch (e: Exception) {
                logError("Pair failed: ${e.javaClass.simpleName}: ${e.message}", if (isPhone) "phone" else "tv")
                runOnUiThread { onDone(false) }
            }
        }
    }

    private fun testPhone() {
        val manualPort = phoneManualPort
        log("Connecting to this phone ...", "phone")
        thread {
            try {
                val endpoint: String?
                if (manualPort != null) {
                    val ok = Connections.connectPhone(this, manualPort)
                    if (ok) logOk("Manual connect result: $ok", "phone") else logError("Manual connect result: $ok", "phone")
                    endpoint = if (ok) "127.0.0.1:$manualPort" else null
                } else {
                    endpoint = Connections.ensurePhone(this)
                    log("Auto connect endpoint: $endpoint", "phone")
                }
                if (endpoint != null) {
                    val r = Connections.exec(
                        Connections.phone,
                        listOf("shell", "echo BIFROST_OK; getprop ro.product.model; getprop ro.build.version.release"),
                        binary = false, timeoutSec = 30
                    )
                    val lines = String(r.stdout, Charsets.UTF_8).trim().lines()
                    phoneModel = lines.getOrNull(1)?.let { "$it · Android ${lines.getOrNull(2) ?: ""}" }
                    if (r.rc == 0) logOk("Phone shell rc=${r.rc}:\n${String(r.stdout, Charsets.UTF_8)}${r.stderr}", "phone") else logError("Phone shell rc=${r.rc}:\n${String(r.stdout, Charsets.UTF_8)}${r.stderr}", "phone")
                }
                runOnUiThread { refreshStatus() }
            } catch (e: Exception) {
                logError("Phone test failed: ${e.javaClass.simpleName}: ${e.message}", "phone")
            }
        }
    }

    private fun testTv() {
        log("Connecting to TV ...", "tv")
        thread {
            try {
                val endpoint = Connections.ensureTv(this)
                if (endpoint != null) logOk("TV endpoint: $endpoint", "tv") else logError("TV endpoint: $endpoint", "tv")
                if (endpoint != null) {
                    val r = Connections.exec(
                        Connections.tv,
                        listOf("shell", "echo BIFROST_TV_OK; getprop ro.product.model; getprop ro.build.version.release"),
                        binary = false, timeoutSec = 30
                    )
                    val lines = String(r.stdout, Charsets.UTF_8).trim().lines()
                    tvModel = lines.getOrNull(1)?.let { "$it · Android ${lines.getOrNull(2) ?: ""}" }
                    if (r.rc == 0) logOk("TV shell rc=${r.rc}:\n${String(r.stdout, Charsets.UTF_8)}${r.stderr}", "tv") else logError("TV shell rc=${r.rc}:\n${String(r.stdout, Charsets.UTF_8)}${r.stderr}", "tv")
                }
                runOnUiThread { refreshStatus() }
            } catch (e: Exception) {
                logError("TV test failed: ${e.javaClass.simpleName}: ${e.message}", "tv")
            }
        }
    }

    private fun linkStateLine(
        up: Boolean, error: Boolean, endpoint: String?, model: String?
    ): String {
        val word = when {
            up -> "Connected"
            error -> "Last attempt failed"
            else -> "Paired, not connected"
        }
        return listOfNotNull(word, endpoint, model)
            .joinToString(" \u00b7 ")
    }

    /** Tap a device header: a tooltip with that device's own recent
     * log lines, in the same terminal tones (Luis, 2026-12-14). */
    private fun showDeviceLog(
        anchor: View, title: String, device: String, stateLine: String
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Glass: a translucent fill over a blurred backdrop
            // (Luis, 2026-12-14); the blur is what keeps the text
            // readable over whatever sits behind the tooltip. The
            // fill must stay translucent enough for the blur to
            // read through it (at 215/255 it was invisible).
            background = GradientDrawable().apply {
                setColor(
                    Color.argb(
                        160,
                        Color.red(cardFill),
                        Color.green(cardFill),
                        Color.blue(cardFill)
                    )
                )
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), cardStroke)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        box.addView(TextView(this).apply {
            text = stateLine
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, dp(8))
        })
        val body = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(textSecondary)
        }
        val lines = DeviceLog.lines(device).takeLast(10)
        if (lines.isEmpty()) {
            body.text = "No activity yet."
        } else {
            val sb = SpannableStringBuilder()
            for ((msg, tone) in lines) {
                val start = sb.length
                sb.append(msg).append("\n")
                val color = when (tone) {
                    1 -> green
                    2 -> red
                    3 -> amber
                    else -> null
                }
                if (color != null) {
                    sb.setSpan(
                        ForegroundColorSpan(color), start, sb.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            if (sb.isNotEmpty()) sb.delete(sb.length - 1, sb.length)
            body.text = sb
        }
        box.addView(body)
        // Real glass, drawn by the app itself (Luis, 2026-12-14):
        // the system blur-behind flag never engaged on his phone
        // across three builds, so the tooltip is now an overlay in
        // the activity's own window. The activity is snapshotted,
        // blurred with a RenderEffect and darkened; the card sits
        // on top in the same coordinate space as the tapped header,
        // so it lands exactly under the name with no offset drift.
        // The blur is isolated to the card's own area (Luis,
        // 2026-12-14): the overlay stays transparent, and only a
        // holder the size of the card shows the blurred snapshot,
        // offset so the region under the card lines up, clipped
        // to the card's rounded outline. The rest of the screen
        // stays sharp.
        val decor = window.decorView as ViewGroup
        decor.findViewWithTag<View>("deviceTooltip")?.let {
            decor.removeView(it)
        }
        val shot = android.graphics.Bitmap.createBitmap(
            decor.width, decor.height,
            android.graphics.Bitmap.Config.ARGB_8888
        )
        decor.draw(android.graphics.Canvas(shot))
        val cardWidth =
            resources.displayMetrics.widthPixels - dp(48)
        box.measure(
            View.MeasureSpec.makeMeasureSpec(
                cardWidth, View.MeasureSpec.EXACTLY
            ),
            View.MeasureSpec.makeMeasureSpec(
                0, View.MeasureSpec.UNSPECIFIED
            )
        )
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        var top = loc[1] + anchor.height + dp(6)
        if (top + box.measuredHeight > decor.height - dp(16)) {
            top = (loc[1] - box.measuredHeight - dp(6))
                .coerceAtLeast(dp(16))
        }
        val cardX = (decor.width - cardWidth) / 2
        val holder = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object :
                android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: View, outline: android.graphics.Outline
                ) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height,
                        dp(18).toFloat()
                    )
                }
            }
        }
        val blurred = ImageView(this).apply {
            setImageBitmap(shot)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                setRenderEffect(
                    android.graphics.RenderEffect.createBlurEffect(
                        30f, 30f,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                )
            }
            translationX = -cardX.toFloat()
            translationY = -top.toFloat()
        }
        holder.addView(
            blurred,
            FrameLayout.LayoutParams(decor.width, decor.height)
        )
        holder.addView(
            View(this).apply {
                setBackgroundColor(Color.argb(90, 0, 0, 0))
            },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        box.background = null
        holder.addView(
            box,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        holder.addView(
            View(this).apply {
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), cardStroke)
                }
            },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val overlay = FrameLayout(this).apply {
            tag = "deviceTooltip"
            isClickable = true
        }
        overlay.addView(
            holder,
            FrameLayout.LayoutParams(
                cardWidth, box.measuredHeight
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = top
            }
        )
        box.isClickable = true
        overlay.setOnClickListener {
            decor.removeView(overlay)
            shot.recycle()
        }
        decor.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    // The log reads like a terminal (Luis, 2026-12-14): neutral
    // lines stay gray, successes land green, failures red, and
    // warnings amber. Callers pick the tone; the text is unchanged.
    private fun log(message: String, device: String? = null) =
        logTone(message, null, device)
    private fun logOk(message: String, device: String? = null) =
        logTone(message, green, device)
    private fun logError(message: String, device: String? = null) =
        logTone(message, red, device)
    private fun logWarn(message: String, device: String? = null) =
        logTone(message, amber, device)

    private fun logTone(message: String, color: Int?, device: String?) {
        if (device != null) {
            DeviceLog.add(device, message, when (color) {
                green -> 1
                red -> 2
                amber -> 3
                else -> 0
            })
        }
        runOnUiThread {
            // Follow new lines only when the user is already at the
            // bottom; never yank the log away while they are reading
            // earlier lines.
            val wasAtBottom = !logScroll.canScrollVertically(1)
            if (color == null) {
                logView.append(message + "\n")
            } else {
                val span = SpannableString(message + "\n")
                span.setSpan(
                    ForegroundColorSpan(color), 0, span.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                logView.append(span)
            }
            if (wasAtBottom) {
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }
}
