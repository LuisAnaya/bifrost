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
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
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
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    private val cardFill = Color.rgb(22, 28, 38)
    private val cardStroke = Color.rgb(42, 52, 68)
    private val fieldFill = Color.rgb(16, 21, 29)
    private val navFill = Color.rgb(15, 20, 27)
    private val sheetFill = Color.rgb(19, 25, 34)
    private val textPrimary = Color.rgb(234, 242, 250)
    private val textSecondary = Color.rgb(147, 164, 184)
    private val accent = Color.rgb(56, 225, 255)
    private val green = DeviceState.GREEN
    private val amber = DeviceState.AMBER
    private val red = DeviceState.RED
    private val gray = DeviceState.GRAY
    // The bridge trio (revamp, from the app icon's three arcs):
    // cyan = connection, violet = devices, pink = relay.
    private val violet = Color.rgb(157, 107, 255)
    private val pink = Color.rgb(240, 107, 216)
    private val tabColors = listOf(accent, violet, pink, textPrimary)

    /**
     * A flat, opaque tint: [color] at [alpha] pre-blended over
     * [base] (the card surface by default). No translucent fills:
     * Android draws no real backdrop blur here, so washes are
     * baked to solid colors instead of pretending to be glass.
     */
    private fun solidTint(color: Int, alpha: Int, base: Int = cardFill): Int {
        val r = (Color.red(color) * alpha + Color.red(base) * (255 - alpha)) / 255
        val g = (Color.green(color) * alpha + Color.green(base) * (255 - alpha)) / 255
        val b = (Color.blue(color) * alpha + Color.blue(base) * (255 - alpha)) / 255
        return Color.rgb(r, g, b)
    }

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var serverPill: TextView
    private var heroArcs: BridgeArcsView? = null
    private lateinit var heroState: TextView
    private lateinit var heroDetail: TextView
    private var serverPower: ImageView? = null
    private lateinit var tokenView: TextView
    // Revamp Status widgets (now playing, activity stats, presence).
    private var npCardView: LinearLayout? = null
    private var npControlsRow: LinearLayout? = null
    private lateinit var npTitle: TextView
    private lateinit var npSub: TextView
    private lateinit var npPlayback: TextView
    private lateinit var npElapsed: TextView
    private var npPlayBtn: ImageView? = null
    private var npPosMs = -1L
    private var npPosAt = 0L
    private var npSpeed = 0f
    private var npPlaying = false
    private val npHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val npTicker = object : Runnable {
        override fun run() {
            updateNpElapsed()
            npHandler.postDelayed(this, 1000)
        }
    }
    private lateinit var statusTvDot: View
    private lateinit var statusPhoneDot: View
    private lateinit var statusTvText: TextView
    private lateinit var statusPhoneText: TextView
    private lateinit var presenceTitle: TextView
    private lateinit var presenceDetail: TextView
    private lateinit var presenceDotV: View
    private var tvPowerOn = false
    private var powerTileLabel: TextView? = null
    private var powerTileIcon: ImageView? = null
    private var powerTile: LinearLayout? = null
    private var remoteTile: LinearLayout? = null
    private var castTile: LinearLayout? = null
    private var activityFetchAt = 0L
    private var activityFetching = false
    private var activityFetchGen = 0
    private var tokenEye: ImageView? = null
    private lateinit var phoneDot: View
    private lateinit var phoneDetail: TextView
    private lateinit var tvDot: View
    private lateinit var tvDetail: TextView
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
    private lateinit var relayDotV: View
    private lateinit var tokenStateV: TextView
    private lateinit var e2eStateV: TextView
    private lateinit var relayDetail: TextView
    private lateinit var e2eChip: TextView
    private var lastCmdCard: LinearLayout? = null
    private lateinit var lastCmdTitle: TextView
    private lateinit var lastCmdDetail: TextView
    private lateinit var lastCmdState: TextView
    private lateinit var executorDetail: TextView
    private lateinit var executorSpans: TextView
    private lateinit var executorState: TextView
    private lateinit var relayKeyField: EditText
    @Volatile private var remotePinCode: String? = null
    @Volatile private var remotePinLatch: CountDownLatch? = null
    private var keyEditing = false
    private var keyShown = false
    private var keyListener: android.text.method.KeyListener? = null
    private var keyEditBtn: ImageView? = null
    private var keyEyeBtn: ImageView? = null
    private lateinit var agentState: TextView
    private lateinit var agentNote: TextView
    private lateinit var agentMasterSwitch: Switch
    private lateinit var pulseRing: View
    private var pulseAnimator: android.animation.ValueAnimator? = null
    private val speakerAnimators = mutableListOf<android.animation.ValueAnimator>()
    private var listening = false
    private lateinit var readAloudSwitch: Switch
    private lateinit var bubbleSwitch: Switch
    private var notifPermState: TextView? = null
    private var batteryPermState: TextView? = null
    private var wifiPermState: TextView? = null
    private var alarmPermState: TextView? = null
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
    private val REQ_NOTIFICATIONS = 4102
    private val REQ_BLE = 4103
    private val REQ_NEARBY_WIFI = 4104
    private val REQ_LOCATION = 4105
    private val REQ_PROFILE_FILE = 4106
    private val REQ_CAST_FILE = 4107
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

        val root = FrameLayout(this)
        root.addView(BackdropView(this))
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(column)

        // Header: title + live status pill. Built here, but NOT
        // added to the column: buildStatusPage puts it at the top
        // of the Status page's own content, homologated with the
        // other tabs' in-page titles (1.36.6; it used to live in
        // the layout flow, and every Status crossing moved the
        // pages frame by its height).
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(0), dp(16), dp(0), dp(12))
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
        header.addView(titles)
        serverPill = headerChip("", textPrimary, cardFill, cardStroke)
        header.addView(serverPill)
        headerView = header

        // Pages.
        val frame = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        frame.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        column.addView(frame)
        pagesFrame = frame
        frame.addView(buildStatusPage())
        frame.addView(buildDevicesPage())
        frame.addView(buildRelayPage())
        frame.addView(buildMorePage())
        pages.forEachIndexed { i, p -> p.visibility = if (i == 0) View.VISIBLE else View.GONE }

        // Bottom navigation: a pill bar docked in the layout flow
        // under the pages (never floating over content).
        column.addView(buildNav())
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            column.setPadding(0, bars.top, 0, 0)
            insets
        }
        // The docked nav lifts over the gesture bar.
        navBar.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            val lp = v.layoutParams as LinearLayout.LayoutParams
            lp.bottomMargin = bars.bottom + dp(12)
            v.layoutParams = lp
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
        npHandler.removeCallbacks(npTicker)
        npHandler.post(npTicker)
        refreshPermissions()
        Updater.maybeNotify(this)
        refreshStatus()
        refreshActivityCards(force = true)
    }

    override fun onPause() {
        npHandler.removeCallbacks(npTicker)
        super.onPause()
    }

    private lateinit var navBar: LinearLayout
    private lateinit var pagesFrame: FrameLayout
    private lateinit var headerView: LinearLayout

    private fun buildNav(): LinearLayout {
        navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pillDrawable(cardFill, cardStroke)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(70)
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(8)
                bottomMargin = dp(12)
            }
        }
        val tabs = listOf(
            Triple(R.drawable.ic_nav_status, "Status", 0),
            Triple(R.drawable.ic_nav_devices, "Devices", 1),
            Triple(R.drawable.ic_nav_relay, "Relay", 2),
            Triple(R.drawable.ic_nav_more, "More", 3)
        )
        for ((icon, label, index) in tabs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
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
        val entering = index != currentTab
        currentTab = index
        pages.forEachIndexed { i, p -> p.visibility = if (i == index) View.VISIBLE else View.GONE }
        // One header per tab (Luis, 2026-12-16): the Bifröst
        // header is the Status page's own first element, like
        // every other tab's title, so nothing is toggled here
        // (homologated in 1.36.6).
        navItems.forEachIndexed { i, item ->
            val active = i == index
            item.background = if (active) {
                GradientDrawable().apply {
                    setColor(solidTint(tabColors[i], 38))
                    cornerRadius = dp(26).toFloat()
                }
            } else null
            navIcons[i].setColorFilter(if (active) tabColors[i] else textSecondary)
            navLabels[i].setTextColor(if (active) tabColors[i] else textSecondary)
            navLabels[i].typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        // Landing on Status syncs it live (Luis, 2026-12-16):
        // changes made on other tabs show here at once.
        if (index == 0 && entering) {
            refreshStatus()
            refreshActivityCards(force = true)
        }
    }

    // --- tab swipe navigation -------------------------------------
    // Drag-based (Luis, 2026-12-16): the page follows the finger,
    // and past a threshold the release completes the switch, the
    // same feel as the sheets' swipe-to-dismiss. Observed in
    // dispatchTouchEvent, which only ever sees this window's
    // touches: sheets are dialogs in their own window and the
    // camera viewer is its own activity, so neither can drag tabs.
    // Events are never consumed, so vertical scrolling and every
    // child control work as before.

    private var tabSettling = false
    private var dragTracking = false
    private var dragActive = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragTab = 0
    private var dragVelocity: VelocityTracker? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        handleTabTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun handleTabTouch(ev: MotionEvent) {
        if (tabSettling) return
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Text entry owns its gestures (selection handles).
                dragTracking = currentFocus !is EditText
                dragActive = false
                dragStartX = ev.x
                dragStartY = ev.y
                dragTab = currentTab
                dragVelocity?.recycle()
                dragVelocity = VelocityTracker.obtain()
                dragVelocity?.addMovement(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragTracking) return
                dragVelocity?.addMovement(ev)
                val dx = ev.x - dragStartX
                val dy = ev.y - dragStartY
                if (!dragActive) {
                    val slop = dp(10).toFloat()
                    if (kotlin.math.abs(dx) > slop &&
                        kotlin.math.abs(dx) >
                            kotlin.math.abs(dy) * 1.5f
                    ) {
                        dragActive = true
                        // The gesture is a tab swipe now, not a
                        // tap: cancel the stream for the children
                        // so the control under the finger releases
                        // instead of firing its click when the
                        // finger lifts over another tab. The page
                        // rides with the finger, so in the child's
                        // own coordinates the finger never leaves
                        // it and the platform's move-off cancel
                        // never triggers on its own (1.36.7). The
                        // same pattern a ScrollView uses when it
                        // takes a gesture over for scrolling.
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    } else if (kotlin.math.abs(dy) > slop &&
                        kotlin.math.abs(dy) > kotlin.math.abs(dx)
                    ) {
                        // Vertical gesture: the scroll owns it.
                        dragTracking = false
                        return
                    } else {
                        return
                    }
                }
                applyTabDrag(dx)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragTracking) return
                dragTracking = false
                dragVelocity?.addMovement(ev)
                dragVelocity?.computeCurrentVelocity(1000)
                val vx = dragVelocity?.xVelocity ?: 0f
                dragVelocity?.recycle()
                dragVelocity = null
                if (!dragActive) return
                dragActive = false
                settleTabDrag(ev.x - dragStartX, vx)
            }
        }
    }

    private fun tabNeighbor(direction: Int): ScrollView? {
        val i = dragTab + direction
        return if (i in pages.indices) pages[i] else null
    }

    /** Both pages ride the finger: the current one by dx, the
     *  neighbor it reveals parked one width over. At an edge with
     *  no neighbor, the page rubber-bands instead. */
    private fun applyTabDrag(dx: Float) {
        val current = pages[dragTab]
        val width = current.width.toFloat()
        if (width <= 0f) return
        val next = tabNeighbor(1)
        val prev = tabNeighbor(-1)
        when {
            dx < 0f && next != null -> {
                prev?.visibility = View.GONE
                next.visibility = View.VISIBLE
                next.translationX = dx + width
                current.translationX = dx
            }
            dx > 0f && prev != null -> {
                next?.visibility = View.GONE
                prev.visibility = View.VISIBLE
                prev.translationX = dx - width
                current.translationX = dx
            }
            else -> {
                next?.visibility = View.GONE
                prev?.visibility = View.GONE
                current.translationX = dx * 0.35f
            }
        }
    }

    /** Release decision: a quarter of the width travelled, or a
     *  shorter drag released with real fling speed, completes the
     *  switch; anything else settles both pages back. All state
     *  still goes through selectTab, at the end of a completed
     *  switch. Since 1.36.6 every page carries its own header in
     *  its content, so a switch is a pure horizontal slide and
     *  needs no vertical compensation of any kind. */
    private fun settleTabDrag(dx: Float, vx: Float) {
        val current = pages[dragTab]
        val width = current.width.toFloat()
        if (width <= 0f) return
        val distance = width * 0.25f
        val flingSpeed = dp(600).toFloat()
        val target = when {
            dx < 0f && tabNeighbor(1) != null &&
                (dx < -distance ||
                    (dx < -dp(40).toFloat() && vx < -flingSpeed)) ->
                dragTab + 1
            dx > 0f && tabNeighbor(-1) != null &&
                (dx > distance ||
                    (dx > dp(40).toFloat() && vx > flingSpeed)) ->
                dragTab - 1
            else -> dragTab
        }
        val complete = target != dragTab
        val currentEndX = when {
            complete && target > dragTab -> -width
            complete -> width
            else -> 0f
        }
        val travel = kotlin.math.abs(currentEndX - current.translationX)
        val duration = (travel / width * 220).toLong()
            .coerceIn(80, 220)
        tabSettling = true
        current.animate().translationX(currentEndX)
            .setDuration(duration)
            .withEndAction {
                // Cancel the animators started alongside this one
                // before resetting transforms directly: an animator
                // that lands after this action runs would otherwise
                // overwrite the resets with its own target value
                // and strand a page offset by that much.
                pages.forEach { it.animate().cancel() }
                if (complete) {
                    selectTab(target)
                } else {
                    // Hide whichever neighbor the drag revealed;
                    // it is not always the one the final dx names
                    // (a release exactly at the start point).
                    pages.forEachIndexed { i, p ->
                        if (i != dragTab) {
                            p.visibility = View.GONE
                        }
                    }
                }
                pages.forEach { it.translationX = 0f }
                tabSettling = false
            }
            .start()
        if (complete) {
            pages[target].animate().translationX(0f)
                .setDuration(duration)
                .start()
        } else {
            tabNeighbor(1)
                ?.takeIf { it.visibility == View.VISIBLE }
                ?.animate()?.translationX(width)
                ?.setDuration(duration)?.start()
            tabNeighbor(-1)
                ?.takeIf { it.visibility == View.VISIBLE }
                ?.animate()?.translationX(-width)
                ?.setDuration(duration)?.start()
        }
        if (complete) {
            current.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
        }
    }

    private fun page(build: (LinearLayout) -> Unit): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(20))
        }
        build(content)
        val scroll = ScrollView(this).apply {
            addView(content)
        }
        pages.add(scroll)
        return scroll
    }

    // --- pages ---------------------------------------------------------------

    private fun buildStatusPage(): ScrollView = page { root ->
        // The header (Bifröst + status pill) is this page's
        // title row, like every other tab's in-page title.
        headerView.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        root.addView(headerView)
        // Hero (revamp): the bridge mark over the server state, the
        // power action riding the corner, activity stats under a
        // hairline.
        val hero = card(root, null)
        hero.isClickable = true
        hero.setOnClickListener { v ->
            v.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
            showLogSheet()
        }
        val heroWrap = FrameLayout(this)
        val heroCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val arcsView = BridgeArcsView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(204), dp(80)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(2)
            }
        }
        heroArcs = arcsView
        heroCol.addView(arcsView)
        heroState = TextView(this).apply {
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        heroCol.addView(heroState)
        heroDetail = TextView(this).apply {
            textSize = 13f
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        heroCol.addView(heroDetail)
        heroCol.addView(View(this).apply {
            setBackgroundColor(solidTint(cardStroke, 180, bg))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(10); bottomMargin = dp(10) }
        })
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun stat(dotInit: (View) -> Unit, textInit: (TextView) -> Unit) {
            val g = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(10), 0)
            }
            val d = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                    marginEnd = dp(7)
                }
            }
            dotInit(d)
            g.addView(d)
            val tv = TextView(this).apply {
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(textPrimary)
            }
            textInit(tv)
            g.addView(tv)
            statsRow.addView(g)
        }
        stat({ statusTvDot = it }, { statusTvText = it })
        stat({ statusPhoneDot = it }, { statusPhoneText = it })
        heroCol.addView(statsRow)
        heroWrap.addView(heroCol)
        serverPower = iconButton(R.drawable.ic_power, "Start or stop the server", sizeDp = 44) {
            if (BridgeService.isRunning()) {
                confirm("Stop the bridge server?", "The agent loses control of this phone and the TV until the server is started again.", "Stop") {
                    BridgeService.stop(this@MainActivity)
                    logOk("Server stopped.")
                    refreshSettle()
                }
            } else {
                BridgeService.start(this@MainActivity)
                log("Server start requested.")
                refreshSettle()
            }
        }
        serverPower?.layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.TOP)
        heroWrap.addView(serverPower)
        hero.addView(heroWrap)

        // Now playing on the TV (revamp): fed by the activity
        // sampler, hidden when nothing reports media.
        val np = card(root, null)
        npCardView = np
        val npTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        npTop.addView(TextView(this).apply {
            text = "ON TV"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.16f
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        npPlayback = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
        }
        npTop.addView(npPlayback)
        np.addView(npTop)
        npTitle = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
            setPadding(0, dp(6), 0, 0)
        }
        np.addView(npTitle)
        npSub = deviceDetail().apply {
            setPadding(0, dp(3), 0, 0)
        }
        np.addView(npSub)
        val npControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        npElapsed = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(textSecondary)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        npControls.addView(npElapsed)
        npControls.addView(iconButton(R.drawable.ic_prev, "Previous", 40) {
            tvMediaKey(88)
        })
        npPlayBtn = iconButton(R.drawable.ic_play, "Play or pause", 48) {
            npPlaying = !npPlaying
            npPosAt = android.os.SystemClock.elapsedRealtime()
            npPlayBtn?.setImageResource(
                if (npPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            tvMediaKey(85)
        }
        (npPlayBtn?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            marginStart = dp(10)
            marginEnd = dp(10)
        }
        npControls.addView(npPlayBtn)
        npControls.addView(iconButton(R.drawable.ic_next, "Next", 40) {
            tvMediaKey(87)
        })
        npControlsRow = npControls
        np.addView(npControls)
        np.visibility = View.GONE

        // Quick actions (revamp).
        val qaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        fun qaTile(icon: Int, label: String, onClick: () -> Unit): LinearLayout {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(cardFill)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), cardStroke)
                }
                setPadding(0, dp(11), 0, dp(10))
                isClickable = true
                setOnClickListener {
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
            }
            tile.addView(ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(textPrimary)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
            tile.addView(TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(textPrimary)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.CENTER_HORIZONTAL }
                setPadding(0, dp(7), 0, 0)
            })
            return tile
        }
        val qaWake = qaTile(R.drawable.ic_power, "Turn on") { tvPowerAction() }
        powerTileLabel = qaWake.getChildAt(1) as? TextView
        powerTileIcon = qaWake.getChildAt(0) as? ImageView
        paintPowerTile()
        powerTile = qaWake
        qaWake.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        qaRow.addView(qaWake)
        val qaRemote = qaTile(R.drawable.ic_remote, "Remote") { showTvRemoteSheet() }
        remoteTile = qaRemote
        qaRemote.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        qaRow.addView(qaRemote)
        val qaCast = qaTile(R.drawable.ic_cast, "Cast") { showCastSheet() }
        castTile = qaCast
        qaCast.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        qaRow.addView(qaCast)
        root.addView(qaRow)

        // Presence (revamp): the home/away fact, one tap to its sheet.
        val pres = card(root, null)
        val presRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                showPresenceSheet()
            }
        }
        presRow.addView(iconChip(R.drawable.ic_home, violet, 38))
        val presTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        presenceTitle = TextView(this).apply {
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
        }
        presTexts.addView(presenceTitle)
        presenceDetail = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        presTexts.addView(presenceDetail)
        presRow.addView(presTexts)
        presenceDotV = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
        }
        presRow.addView(presenceDotV)
        pres.addView(presRow)

        // Log: no card on the page (Luis, 2026-12-16). The views
        // live detached as the canonical buffer; the hero tap opens
        // the log sheet, which adopts them.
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
    }

    /** The console, behind the hero card, with a copy action. */
    private fun showLogSheet() {
        val copyBtn = iconButton(R.drawable.ic_copy, "Copy the log") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(
                ClipData.newPlainText(
                    "bifrost log", logView.text.toString()
                )
            )
            logOk("Log copied to clipboard.")
        }
        bottomSheet("Log", headerAction = copyBtn) { sheet ->
            (logScroll.parent as? ViewGroup)?.removeView(logScroll)
            sheet.addView(logScroll)
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private val heroDots = mutableListOf<View>()

    private fun buildDevicesPage(): ScrollView = page { root ->
        pageTitle(root, "Devices")
        // Pair a device (revamp): the proposal's top row card.
        val pairCard = card(root, null)
        val pairRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                showPairTypeSheet()
            }
        }
        pairRow.addView(iconChip(R.drawable.ic_plus, violet, 38))
        val pairTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        pairTexts.addView(TextView(this).apply {
            text = "Pair a device"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
        })
        pairTexts.addView(TextView(this).apply {
            text = "TV, camera, Bluetooth or serial link"
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        })
        pairRow.addView(pairTexts)
        pairRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(textSecondary)
            rotation = -90f
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        pairCard.addView(pairRow)

        val devicesCard = card(root, "LINKED DEVICES")
        phoneDot = dot()
        phoneDetail = deviceDetail()
        devicesCard.addView(deviceBlock(
            icon = R.drawable.ic_nav_devices,
            dotView = phoneDot, name = "This phone", detail = phoneDetail,
            tintColor = violet,
            onTap = { showPhoneSheet() }
        ))
        devicesCard.addView(divider())
        tvDot = dot()
        tvDetail = deviceDetail()
        devicesCard.addView(deviceBlock(
            icon = R.drawable.ic_tv,
            dotView = tvDot, name = "TV", detail = tvDetail,
            tintColor = accent,
            onTap = { showTvSheet() }
        ))

        cameraDivider = divider()
        cameraDivider.visibility = View.GONE
        devicesCard.addView(cameraDivider)
        cameraPaired = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            setOnClickListener { v ->
                v.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                showCameraSheet()
            }
        }
        val cameraHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cameraHeader.addView(iconChip(R.drawable.ic_camera, pink))
        cameraDot = dot()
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
        (cameraDot.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = 0
            marginEnd = 0
            marginStart = dp(6)
        }
        cameraHeader.addView(cameraDot)
        cameraPaired.addView(cameraHeader)
        devicesCard.addView(cameraPaired)
        bleDevicesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        devicesCard.addView(bleDevicesBox)
        linkDevicesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        devicesCard.addView(linkDevicesBox)

    }

    private fun togglePhone() {
        if (Connections.phoneIsUp()) {
            confirm("Disconnect phone?", "Drops the live ADB connection to this phone. The bridge server keeps running and can reconnect.", "Disconnect") {
                thread {
                    Connections.disconnectPhone(this@MainActivity)
                    phoneModel = null
                    logOk("Phone disconnected.", "phone")
                    runOnUiThread {
                        refreshStatus()
                        refreshActivityCards(force = true)
                    }
                }
            }
        } else {
            testPhone()
        }
    }

    private fun showPhoneSheet() {
        showDeviceSheet(
            "This phone", "phone",
            linkStateLine(
                DeviceState.phoneLink(),
                Connections.phoneEndpoint ?: "127.0.0.1 (auto)",
                phoneModel
            )
        ) { sheet ->
            sheet.addView(buttonRow(
                pillButton(
                    if (Connections.phoneIsUp()) "Disconnect" else "Connect",
                    primary = !Connections.phoneIsUp()
                ) {
                    activeSheet?.dismiss()
                    togglePhone()
                },
                pillButton("Connect port") {
                    activeSheet?.dismiss()
                    showPhonePortDialog()
                }
            ))
        }
    }

    private fun toggleTv() {
        if (Connections.tvIsUp()) {
            confirm("Disconnect TV?", "Drops the live ADB connection to the TV. The bridge server keeps running and can reconnect.", "Disconnect") {
                thread {
                    Connections.disconnectTv(this@MainActivity)
                    tvModel = null
                    logOk("TV disconnected.", "tv")
                    runOnUiThread {
                        refreshStatus()
                        refreshActivityCards(force = true)
                    }
                }
            }
        } else {
            testTv()
        }
    }

    private fun showTvSheet() {
        showDeviceSheet(
            "TV", "tv",
            linkStateLine(
                DeviceState.tvLink(),
                Connections.tvEndpoint(this@MainActivity),
                tvModel
            )
        ) { sheet ->
            sheet.addView(buttonRow(
                pillButton(
                    if (Connections.tvIsUp()) "Disconnect" else "Connect",
                    primary = !Connections.tvIsUp()
                ) {
                    activeSheet?.dismiss()
                    toggleTv()
                },
                pillButton("Endpoint") {
                    activeSheet?.dismiss()
                    showTvEndpointDialog()
                }
            ))
            // Hybrid transport (design: REMOTE-TRANSPORT-
            // DESIGN.md): the remote control tier pairs once
            // here; afterwards it connects on demand under the
            // normal TV controls. There is no separate key
            // panel: power, volume and navigation already live
            // on the tiles and cards, and the seam routes them.
            sheet.addView(TextView(this).apply {
                text = "Remote control"
                textSize = 15f
                setTextColor(textPrimary)
                setPadding(0, dp(14), 0, 0)
            })
            val remoteDetail = deviceDetail()
            remoteDetail.text =
                RemoteTransport.stateLine(this@MainActivity)
            sheet.addView(remoteDetail)
            sheet.addView(buttonRow(
                pillButton(
                    if (RemoteTransport.isPaired(this)) {
                        "Pair remote again"
                    } else {
                        "Pair remote"
                    },
                    primary = !RemoteTransport.isPaired(this)
                ) {
                    thread {
                        val result = RemoteTransport.pair(
                            this@MainActivity
                        ) {
                            val latch = CountDownLatch(1)
                            remotePinLatch = latch
                            remotePinCode = null
                            runOnUiThread { showRemotePinSheet() }
                            latch.await(180, TimeUnit.SECONDS)
                            remotePinCode
                        }
                        runOnUiThread {
                            logOk(result, "tv")
                            remoteDetail.text =
                                RemoteTransport.stateLine(
                                    this@MainActivity
                                )
                        }
                    }
                }
            ))
            sheet.addView(buttonRow(
                pillButton("Forget TV", danger = true) {
                    activeSheet?.dismiss()
                    confirm(
                        "Forget TV?",
                        "Disconnects the TV and resets its endpoint to the default. To fully revoke this app, also forget Bifröst on the TV itself: Wireless debugging \u2192 Paired devices.",
                        "Forget"
                    ) {
                        thread {
                            Connections.forgetTv(this@MainActivity)
                            tvModel = null
                            logOk("TV forgotten on the app side.", "tv")
                            runOnUiThread {
                        refreshStatus()
                        refreshActivityCards(force = true)
                    }
                        }
                    }
                }
            ))
        }
    }

    /** One-line state of the remote spike for the TV sheet. */
    /**
     * The pairing-code sheet for the remote transport: the TV
     * shows the code, the user types it here, and the
     * pairing thread waiting on the latch picks it up.
     */
    private fun showRemotePinSheet() {
        lateinit var field: EditText
        lateinit var dialog: Dialog
        dialog = bottomSheet(
            "Remote pairing code",
            onDismissExtra = {
                // Any dismissal releases the pairing thread;
                // a code already submitted stays submitted.
                remotePinLatch?.countDown()
            }
        ) { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Enter the code shown on the TV. " +
                    "It is 6 hexadecimal characters."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            field = sheetField("Code").apply {
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            }
            sheet.addView(field)
            sheet.addView(buttonRow(
                pillButton("Send code", primary = true) {
                    remotePinCode = field.text.toString()
                    remotePinLatch?.countDown()
                    dialog.dismiss()
                },
                pillButton("Cancel") {
                    remotePinCode = null
                    remotePinLatch?.countDown()
                    dialog.dismiss()
                }
            ))
        }
        activeSheet = dialog
    }

    private fun showCameraSheet() {
        val label = getSharedPreferences(
            "bifrost_camera", MODE_PRIVATE
        ).getString("label", null)
        val word = if (HlsLive.isRunning()) {
            "Live now"
        } else {
            DeviceState.linkLabel(DeviceState.Link.PAIRED)
        }
        val state = listOfNotNull(
            word, Connections.cameraHost(this@MainActivity), label
        ).joinToString(" \u00b7 ")
        showDeviceSheet("Camera", "camera", state) { sheet ->
            sheet.addView(buttonRow(
                pillButton("Show on device", primary = true) {
                    activeSheet?.dismiss()
                    showCameraTargetsSheet()
                }
            ))
            val motionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(2))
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
            cameraMotionDetail.text = CameraEvents.statusSummary()
            motionRow.addView(motionTexts)
            cameraMotionSwitch = Switch(this).apply {
                isChecked = CameraEvents.isRunning()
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
            sheet.addView(motionRow)
            sheet.addView(buttonRow(
                pillButton("Forget camera", danger = true) {
                    activeSheet?.dismiss()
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
        }
    }

    private fun buildRelayPage(): ScrollView = page { root ->
        // Header: title left, E2E chip right (mockup).
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(12))
        }
        headerRow.addView(TextView(this).apply {
            text = "Relay"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        e2eChip = headerChip(
            "E2E ENCRYPTED", pink,
            solidTint(pink, 36), solidTint(pink, 90)
        )
        headerRow.addView(e2eChip)
        root.addView(headerRow)

        // Connected hero: tapping the card opens the setup sheet,
        // which carries Save and enable and Disable relay.
        val relayCard = card(root, null)
        relayCard.isClickable = true
        relayCard.setOnClickListener { v ->
            v.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
            showRelaySetupSheet()
        }
        val relayHeroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        relayHeroRow.addView(iconChip(R.drawable.ic_nav_relay, pink))
        val relayHeroTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        relayState = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
        }
        relayHeroTexts.addView(relayState)
        relayAddress = deviceDetail().apply {
            setPadding(0, dp(3), 0, 0)
        }
        relayHeroTexts.addView(relayAddress)
        relayDetail = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        relayHeroTexts.addView(relayDetail)
        relayHeroRow.addView(relayHeroTexts)
        relayDotV = dot()
        (relayDotV.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = 0
            marginEnd = 0
            marginStart = dp(6)
        }
        relayHeroRow.addView(relayDotV)
        relayCard.addView(relayHeroRow)

        // Access rows: each one opens its own sheet (mockup).
        val access = card(root, null)
        tokenStateV = permState()
        access.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Token",
            subtitle = "Gates every request",
            stateView = tokenStateV, plain = true
        ) { showTokenSheet() })
        access.addView(divider())
        e2eStateV = permState()
        access.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "E2E key",
            subtitle = "Never leaves this phone",
            stateView = e2eStateV, plain = true
        ) { showE2eSheet() })

        // Observability group header: same label style as the More tab's
        // card titles (SECURITY, PERMISSIONS), above all three cards.
        root.addView(TextView(this).apply {
            text = "OBSERVABILITY"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.18f
            setTextColor(textSecondary)
            setPadding(dp(4), dp(16), 0, dp(6))
        })

        // Last command: the newest audit entry.
        val lc = card(root, null)
        lastCmdCard = lc
        val lcRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lcRow.addView(iconChip(R.drawable.ic_clock, pink, 38))
        val lcTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        lastCmdTitle = TextView(this).apply {
            text = "Last command"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
        }
        lcTexts.addView(lastCmdTitle)
        lastCmdDetail = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        lcTexts.addView(lastCmdDetail)
        lcRow.addView(lcTexts)
        lastCmdState = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        lcRow.addView(lastCmdState)
        lc.addView(lcRow)
        lc.visibility = View.GONE

        // Executor health (observability phase 3): the poll loop's
        // heartbeat and the newest command's spans, both kept by
        // RelayClient. Always visible, unlike Last command: an idle
        // executor still proves it is alive by its last poll.
        val ec = card(root, null)
        val ecRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ecRow.addView(iconChip(R.drawable.ic_nav_relay, pink, 38))
        val ecTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        ecTexts.addView(TextView(this).apply {
            text = "Executor"
            textSize = 14.5f
            typeface = Typeface.create(
                "sans-serif-medium", Typeface.NORMAL
            )
            setTextColor(textPrimary)
        })
        executorState = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.create(
                "sans-serif-medium", Typeface.NORMAL
            )
            setPadding(0, dp(2), 0, 0)
        }
        ecTexts.addView(executorState)
        executorDetail = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        ecTexts.addView(executorDetail)
        executorSpans = TextView(this).apply {
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        ecTexts.addView(executorSpans)
        ecRow.addView(ecTexts)
        ec.addView(ecRow)

        val obsCard = card(root, null)
        obsCard.isClickable = true
        val obsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        obsRow.addView(iconChip(R.drawable.ic_file, pink, 38))
        val obsTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        obsTexts.addView(TextView(this).apply {
            text = "Command log"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
        })
        obsEntrySubtitle = TextView(this).apply {
            text = "0 commands · on this phone only"
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }
        obsTexts.addView(obsEntrySubtitle)
        obsRow.addView(obsTexts)
        obsCard.addView(obsRow)
        obsCard.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            showObservabilitySheet()
        }
    }

    private var obsEntrySubtitle: TextView? = null


    private fun showObservabilitySheet() {
        val refresh = ImageView(this).apply {
            setImageResource(R.drawable.ic_refresh)
            setColorFilter(accent)
            contentDescription = "Refresh"
            isClickable = true
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        bottomSheet("Observability", headerAction = refresh, fillHeight = true) { sheet ->
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                ).apply { topMargin = dp(8) }
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(18))
            }
            scroll.addView(content)
            sheet.addView(scroll)
            var shown = 0
            var exhausted = false
            var historyRows: LinearLayout? = null
            var moreButton: TextView? = null
            lateinit var rebuild: (Boolean) -> Unit
            val clearHistory = TextView(this).apply {
                text = "Clear history"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(red)
                setPadding(dp(12), dp(16), dp(12), dp(10))
                isClickable = true
                setOnClickListener {
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    isEnabled = false
                    thread(name = "bifrost-clear-history-approval") {
                        val approved = ApprovalGate.await(this@MainActivity, "Clear command history")
                        runOnUiThread {
                            if (approved) {
                                CommandRecordStore.clear(this@MainActivity)
                                rebuild(true)
                            }
                            isEnabled = true
                        }
                    }
                }
            }
            rebuild = { reset ->
                if (reset) {
                    shown = 0
                    exhausted = false
                    content.removeAllViews()
                    buildObservabilitySummary(content)
                    buildObservabilityFlow(content)
                    addSectionTitle(content, "History")
                    val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    historyRows = rows
                    content.addView(rows)
                }
                moreButton?.let { content.removeView(it) }
                val records = CommandRecordStore.list(this, 20, shown)
                if (records.size < 20) exhausted = true
                if (shown == 0 && records.isEmpty()) addInfoRow(historyRows!!, "No command records yet")
                records.forEach { record ->
                    addRecordRow(historyRows!!, record) { showCommandDetail(record) }
                }
                shown += records.size
                if (!exhausted) {
                    val more = TextView(this).apply {
                        text = "Show more"
                        textSize = 13f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(accent)
                        gravity = Gravity.CENTER
                        setPadding(0, dp(14), 0, dp(14))
                        isClickable = true
                        setOnClickListener {
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            rebuild(false)
                        }
                    }
                    moreButton = more
                    content.addView(more)
                }
                content.removeView(clearHistory)
                content.addView(clearHistory)
            }
            refresh.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                rebuild(true)
            }
            rebuild(true)
        }
    }

    private fun buildObservabilitySummary(root: LinearLayout) {
        addSectionTitle(root, "Summary")
        val card = card(root, null)
        val enabled = RelayClient.isEnabled(this) && RelayClient.status != "off"
        val (verdict, verdictColor) = when {
            !enabled -> "Off" to gray
            RelayClient.healthy() -> "Connected" to green
            RelayClient.status.startsWith("error") -> "Error" to red
            else -> "Stalled" to amber
        }
        addInfoRow(card, "Executor · $verdict", verdictColor)
        val socketPoll = when (RelayClient.status) {
            "socket" -> "Socket connected"
            "polling" -> "Polling · last ${relativeTime(RelayClient.lastPollOkAt)}"
            else -> "Relay ${RelayClient.status.ifBlank { "Off" }}"
        }
        addInfoRow(card, socketPoll, if (RelayClient.status == "socket") green else textSecondary)
        val (fast, slow) = RelayClient.queueDepths()
        val count = CommandRecordStore.size(this)
        val inFlight = CommandRecordStore.list(this, 200, 0).count {
            it.status in setOf("received", "queued", "running")
        }
        addInfoRow(card, "Fast $fast · Slow $slow · $inFlight in flight")
        addInfoRow(card, "$count commands stored · on this phone only")
        if (CommandRecordStore.droppedSnapshots > 0) {
            addInfoRow(card, "${CommandRecordStore.droppedSnapshots} snapshots dropped", amber)
        }
    }

    private fun buildObservabilityFlow(root: LinearLayout) {
        addSectionTitle(root, "Live flow")
        val localActive = BridgeService.isRunning()
        val active = when (RelayClient.status) {
            "socket" -> "Socket"
            "polling" -> "Poll"
            else -> if (localActive) "Local" else "Off"
        }
        val connected = RelayClient.isEnabled(this) && RelayClient.status != "off" && RelayClient.healthy()
        val (verdict, verdictColor) = when {
            !RelayClient.isEnabled(this) || RelayClient.status == "off" -> "Off" to gray
            RelayClient.healthy() -> "Connected" to green
            RelayClient.status.startsWith("error") -> "Error" to red
            else -> "Stalled" to amber
        }
        val (fast, slow) = RelayClient.queueDepths()
        val records = CommandRecordStore.list(this, 200, 0)
        val inFlight = records.filter {
            it.status in setOf("received", "queued", "running")
        }.take(10)
        val now = System.currentTimeMillis()
        val recentFinishedByLane = records.filter { record ->
            record.status in setOf("done", "failed", "rejected", "post_failed", "budget_exceeded") &&
                record.finished_at_ms != null && now - record.finished_at_ms <= 15_000L &&
                (record.lane == "fast" || record.lane == "slow" || record.lane == "local")
        }.groupBy { it.lane }.mapValues { (_, laneRecords) -> laneRecords.maxOf { it.finished_at_ms ?: 0L } }
        val fastBusy = inFlight.any { it.lane == "fast" }
        val slowBusy = inFlight.any { it.lane == "slow" || it.lane == "local" }
        val fastActive = fastBusy || recentFinishedByLane.containsKey("fast")
        val slowActive = slowBusy || recentFinishedByLane.containsKey("slow") || recentFinishedByLane.containsKey("local")
        val flowActive = fastActive || slowActive || inFlight.isNotEmpty()
        val nodes = mutableListOf(
            FlowChartView.Node("source", 0, "Source", active, if (connected) green else gray),
            FlowChartView.Node("intake", 1, "Intake", "decrypt", textSecondary),
            FlowChartView.Node("lane_fast", 2, "Fast", "depth $fast", if (fast > 0 || fastBusy) accent else gray),
            FlowChartView.Node("lane_slow", 2, "Slow", "depth $slow · wake here", if (slow > 0 || slowBusy) accent else gray)
        )
        if (inFlight.isEmpty()) {
            nodes.add(FlowChartView.Node("cmd_idle", 3, "Idle", "no commands in flight", gray))
        } else inFlight.forEach { record ->
            val status = record.status ?: "received"
            val lane = record.lane ?: "—"
            nodes.add(FlowChartView.Node(
                "cmd_${record.id}", 3, record.kind ?: "Command",
                "$lane · $status · ${recordAgeSeconds(record)}s",
                when (status) { "running" -> green; "queued" -> amber; else -> gray }
            ))
        }
        nodes.add(FlowChartView.Node("executor", 4, "Executor", verdict, verdictColor))
        val links = mutableListOf(
            FlowChartView.Link("source", "intake", flowActive),
            FlowChartView.Link("intake", "lane_fast", fastActive),
            FlowChartView.Link("intake", "lane_slow", slowActive)
        )
        if (inFlight.isEmpty()) {
            links += FlowChartView.Link("lane_fast", "cmd_idle", false)
            links += FlowChartView.Link("lane_slow", "cmd_idle", false)
            links += FlowChartView.Link("cmd_idle", "executor", false)
        } else inFlight.forEach { record ->
            val commandId = "cmd_${record.id}"
            val laneId = if (record.lane == "fast") "lane_fast" else "lane_slow"
            links += FlowChartView.Link(laneId, commandId, true)
            links += FlowChartView.Link(commandId, "executor", true)
        }
        val chart = FlowChartView(this).apply {
            setModel(nodes, links)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320))
        }
        root.addView(chart)
    }

    private fun addSectionTitle(root: LinearLayout, title: String) {
        root.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
            setPadding(0, dp(16), 0, dp(8))
        })
    }

    private fun addInfoRow(root: LinearLayout, text: String, color: Int = textSecondary, indent: Int = 0) {
        root.addView(TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(color)
            setPadding(indent, dp(4), 0, dp(4))
        })
    }

    private fun addRecordRow(root: LinearLayout, record: CommandRecord, click: () -> Unit) {
        val row = commandRowView(record, false)
        row.isClickable = true
        row.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            click()
        }
        root.addView(row)
    }

    private fun commandRowView(record: CommandRecord, live: Boolean): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardFill); cornerRadius = dp(12).toFloat(); setStroke(dp(1), cardStroke)
            }
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val status = record.status?.replace('_', ' ')?.replaceFirstChar { it.uppercase() } ?: "—"
        val color = commandStatusColor(record.status)
        val ms = spanValue(record, "total") ?: record.spans_ms?.let { obj ->
            obj.keys().asSequence().mapNotNull { obj.optLong(it).takeIf { v -> obj.has(it) } }.maxOrNull()
        }
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        line.addView(TextView(this).apply {
            text = record.kind ?: "Command"; textSize = 13.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        line.addView(TextView(this).apply { text = status; textSize = 12f; setTextColor(color) })
        row.addView(line)
        val clock = record.created_at_ms?.let { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it)) } ?: "—"
        val meta = if (live) listOf(record.source ?: "—", record.lane ?: "—", status, "${recordAgeSeconds(record)} s")
            else listOf(record.lane ?: "—", ms?.let { "$it ms" } ?: "—", clock)
        addInfoRow(row, meta.joinToString(" · "))
        return row
    }

    private fun commandStatusColor(status: String?): Int = when (status) {
        "done" -> green
        "failed", "rejected", "post_failed" -> red
        "budget_exceeded" -> amber
        "running", "queued", "received", "decrypting" -> amber
        else -> textSecondary
    }

    private fun spanValue(record: CommandRecord, key: String): Long? = record.spans_ms?.let {
        if (it.has(key) && !it.isNull(key)) it.optLong(key) else null
    }

    private fun recordAgeSeconds(record: CommandRecord): Long {
        val at = record.offered_at_ms ?: record.created_at_ms ?: System.currentTimeMillis()
        return ((System.currentTimeMillis() - at).coerceAtLeast(0) / 1000)
    }

    private fun relativeTime(at: Long): String = if (at <= 0) "never" else "${((System.currentTimeMillis() - at).coerceAtLeast(0) / 1000)} s ago"

    private fun showCommandDetail(record: CommandRecord) {
        bottomSheet(record.kind ?: "Command") { sheet ->
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1,
                    (resources.displayMetrics.heightPixels - dp(150)).coerceAtLeast(dp(320)))
            }
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10), 0, dp(14)) }
            scroll.addView(body); sheet.addView(scroll)
            val detail = card(body, null)
            addInfoRow(detail, "Status · ${record.status ?: "—"}", commandStatusColor(record.status))
            addInfoRow(detail, "Source · ${record.source ?: "—"} · Lane · ${record.lane ?: "—"}")
            addSectionTitle(detail, "Timing · ms")
            listOf("pickup", "queue", "decrypt", "exec", "return", "total").forEach { key ->
                addInfoRow(detail, "$key · ${spanValue(record, key)?.toString() ?: "—"}")
            }
            addSectionTitle(detail, "Timestamps")
            listOf("created" to record.created_at_ms, "offered" to record.offered_at_ms, "claimed" to record.claimed_at_ms,
                "decrypted" to record.decrypted_at_ms, "started" to record.started_at_ms, "finished" to record.finished_at_ms,
                "returned" to record.returned_at_ms).forEach { (name, at) ->
                val value = at?.let { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it)) } ?: "—"
                addInfoRow(detail, "$name · $value")
            }
            if (!record.error.isNullOrBlank()) addInfoRow(detail, "Error · ${record.error}", red)
            if (record.budget_exceeded) addInfoRow(detail, "Budget exceeded", amber)
            addRevealSection(body, "Payload", record.payload, record.payload_truncated)
            addRevealSection(body, "Result", record.result, record.result_truncated)
        }
    }

    private fun addRevealSection(root: LinearLayout, title: String, json: JSONObject?, truncated: Boolean) {
        addSectionTitle(root, title)
        val box = card(root, null)
        if (json == null) {
            addInfoRow(box, "Not stored")
            if (truncated) addInfoRow(box, "Content was truncated or omitted", amber)
            return
        }
        val toggle = TextView(this).apply {
            text = "Hidden · tap to reveal"
            textSize = 13f; setTextColor(accent); setPadding(0, dp(4), 0, dp(8)); isClickable = true
        }
        val caption = TextView(this).apply { text = "On this phone only"; textSize = 11f; setTextColor(textSecondary) }
        val data = TextView(this).apply { textSize = 12f; setTextColor(textPrimary); visibility = View.GONE; setTextIsSelectable(true); typeface = Typeface.MONOSPACE }
        toggle.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            val reveal = data.visibility != View.VISIBLE
            data.visibility = if (reveal) View.VISIBLE else View.GONE
            toggle.text = if (reveal) "Tap to hide" else "Hidden · tap to reveal"
            if (reveal) data.text = json.toString(2)
        }
        box.addView(toggle); box.addView(caption); box.addView(data)
        if (truncated) addInfoRow(box, "Some content was truncated or omitted", amber)
    }

    /** The bridge token, behind its Relay row. */
    private fun showTokenSheet() {
        bottomSheet("Bridge token") { sheet ->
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
            sheet.addView(tokenRow)
            sheet.addView(TextView(this).apply {
                text = "Anyone with this token can drive the bridge on a reachable network. Rotation lives under More \u2192 Security."
                textSize = 12f
                setTextColor(textSecondary)
                setPadding(0, dp(10), 0, 0)
            })
            refreshStatus()
        }
    }

    /** The E2E key editor, behind its Relay row. */
    private fun showE2eSheet() {
        bottomSheet("End-to-end encryption") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "With a key set, relay commands and results travel as AES-256-GCM ciphertext; the relay never sees plaintext, and plaintext commands are refused. The key is shared only between this app and the agent."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            relayKeyField = sheetField(
                "Base64 key shared with the agent (blank = off)",
                password = true, inRow = true
            )
            relayKeyField.setText(Connections.relayKey(this))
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
            sheet.addView(keyRow)
        }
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
                            if (!keyEditing && ::relayKeyField.isInitialized) {
                                relayKeyField.setText(key)
                            }
                            logOk("Relay set up and enabled.")
                            activeSheet?.dismiss()
                            refreshStatus()
                        }
                    }
                }
            ))
            sheet.addView(buttonRow(
                pillButton("Disable relay", danger = true) {
                    confirm("Disable the cloud relay?", "The agent will only reach this bridge through the local network or VPN until it is enabled again.", "Disable") {
                        RelayClient.setEnabled(this@MainActivity, false)
                        logOk("Relay disabled.")
                        activeSheet?.dismiss()
                        refreshStatus()
                    }
                }
            ))
        }
        activeSheet = dialog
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



    /** The bubble needs the draw-over-other-apps permission; without it
     *  the toggle routes to the system settings screen and completes on
     *  return (see onResume). */



    // --- composer: push-to-talk + typed instructions ----------------------

    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAST_FILE) {
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (e: Exception) {
                    }
                    showCastDestinationSheet {
                        thread {
                            val url = try {
                                MediaServer.serve(this@MainActivity, uri)
                            } catch (e: Exception) {
                                null
                            }
                            if (url == null) {
                                runOnUiThread {
                                    logError("Could not serve that file.")
                                }
                            } else {
                                castLoad(url)
                            }
                        }
                    }
                }
            }
            return
        }
        if (requestCode != REQ_PROFILE_FILE) return
        val targetId = profilePickTargetId ?: return
        val targetName = profilePickName
        profilePickTargetId = null
        profilePickName = ""
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread {
            val text = try {
                contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.readText()
            } catch (e: Exception) {
                null
            }
            val profile = text?.let {
                try {
                    org.json.JSONObject(it)
                } catch (e: Exception) {
                    null
                }
            }
            val stored = profile != null &&
                LinkProfiles.store(this@MainActivity, profile)
            runOnUiThread {
                if (stored && profile != null) {
                    Connections.setLinkProfile(
                        this@MainActivity, targetId,
                        profile.optString("id")
                    )
                    activeSheet?.dismiss()
                    showLinkDiagnostic(targetId, targetName)
                } else {
                    activeSheet?.dismiss()
                    showLinkDiagnostic(
                        targetId, targetName,
                        "That file is not a valid diagnostic profile."
                    )
                }
            }
        }
    }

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
    }













    private fun permState(): TextView = TextView(this).apply {
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            val (ssid, _) = Presence.currentWifi(this@MainActivity)
            sheet.addView(TextView(this@MainActivity).apply {
                text = buildString {
                    if (label != null) {
                        append("Home: $label")
                        append(
                            "\nMarking another network adds it " +
                                "as home too (for example the " +
                                "2.4 GHz band of the same router)."
                        )
                    } else {
                        append(
                            "Presence is derived from the Wi-Fi " +
                                "network you mark as home. Only the " +
                                "home or away state is reported."
                        )
                    }
                    if (ssid != null) {
                        if (isNotEmpty()) append("\n")
                        append("Current network: $ssid")
                    }
                }
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, dp(6))
            })
            val buttons = mutableListOf<Button>()
            buttons.add(pillButton(
                "Mark as home",
                primary = true
            ) {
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
            })
            if (label != null) {
                buttons.add(pillButton(
                    "Clear", danger = true
                ) {
                    Presence.clearHome(this@MainActivity)
                    refreshPermissions()
                    activeSheet?.dismiss()
                })
            }
            sheet.addView(buttonRow(*buttons.toTypedArray()))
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
                sheet.addView(
                    optionRow(label, null, code == current) { v ->
                        Updater.setChannel(this@MainActivity, code)
                        dismissSheetOf(v)
                        updateChannelValue?.text = label
                        fetchUpdates()
                    }
                )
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
        pageTitle(root, "More")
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
            stateView = notifPermState, plain = true,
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
        wifiPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_serial,
            title = "Nearby Wi-Fi",
            stateView = wifiPermState, plain = true,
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
            stateView = batteryPermState, plain = true,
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
            stateView = alarmPermState, plain = true,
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
        installPermState = permState()
        permissionsCard.addView(actionRow(
            icon = R.drawable.ic_info,
            title = "Install updates",
            stateView = installPermState, plain = true,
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
            stateView = listenerPermState, plain = true,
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
            stateView = blePermState, plain = true,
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
            stateView = notifEventsState, plain = true,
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
            stateView = approvalsState, plain = true,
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
            stateView = presenceState, plain = true,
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
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textSecondary)
        }
        channelRow.addView(channelTexts)
        channelRow.addView(updateChannelValue)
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

    /** The proposal's per-page title (Devices, Relay, More). */
    private fun pageTitle(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(0, dp(16), 0, dp(12))
        })
    }

    private fun card(parent: LinearLayout, title: String?): LinearLayout {
        if (title != null) {
            parent.addView(TextView(this).apply {
                text = title
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.18f
                setTextColor(textSecondary)
                setPadding(dp(4), dp(16), 0, dp(6))
            })
        }
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardFill)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), cardStroke)
            }
            setPadding(dp(15), dp(14), dp(15), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = if (title != null) 0 else dp(16) }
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

    // One construction for the header tags (Luis, 2026-12-16):
    // the RUNNING tag and the E2E chip are the same view built by
    // the same code, so their size can never drift apart again.
    private fun headerChip(
        text: String, color: Int, fill: Int, stroke: Int
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(color)
            background = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), stroke)
            }
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
    }

    private fun paintServerChip(running: Boolean) {
        serverPill.text = if (running) {
            "RUNNING · ${BridgeServer.PORT}"
        } else {
            "STOPPED"
        }
        serverPill.setTextColor(if (running) green else textSecondary)
        serverPill.background = GradientDrawable().apply {
            setColor(
                if (running) solidTint(green, 36) else cardFill
            )
            cornerRadius = dp(999).toFloat()
            setStroke(
                dp(1),
                if (running) solidTint(green, 90) else cardStroke
            )
        }
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (running) green else gray)
            setSize(dp(7), dp(7))
        }
        serverPill.setCompoundDrawablesRelative(dot, null, null, null)
        serverPill.compoundDrawablePadding = dp(6)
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
                if (primary) solidTint(accent, 38) else Color.rgb(30, 39, 53),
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
                0, dp(44), 1f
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
        textSize = 12.5f
        setTextColor(textSecondary)
    }

    /** A tinted circular chip holding a device icon (revamp). */
    private fun iconChip(icon: Int, tintColor: Int, sizeDp: Int = 40): FrameLayout {
        val chip = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(solidTint(tintColor, 36))
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                marginEnd = dp(12)
            }
        }
        chip.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(tintColor)
            layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
        })
        return chip
    }

    private fun deviceBlock(
        icon: Int,
        dotView: View,
        name: String,
        detail: TextView,
        tintColor: Int = accent,
        onTap: () -> Unit
    ): LinearLayout {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onTap()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(iconChip(icon, tintColor))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        nameRow.addView(TextView(this).apply {
            text = name
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textPrimary)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        texts.addView(nameRow)
        detail.setPadding(0, dp(3), 0, 0)
        texts.addView(detail)
        header.addView(texts)
        (dotView.layoutParams as? LinearLayout.LayoutParams)?.apply {
            topMargin = 0
            marginEnd = 0
            marginStart = dp(6)
        }
        header.addView(dotView)
        block.addView(header)
        return block
    }

    /** A tappable settings-style row: icon, title, subtitle, chevron. */
    private fun actionRow(
        icon: Int,
        title: String,
        subtitle: String? = null,
        subtitleView: TextView? = null,
        stateView: TextView? = null,
        plain: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(9), 0, dp(9))
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        if (!plain) {
            row.addView(ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(accent)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) }
            })
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            textSize = if (plain) 14.5f else 15f
            if (plain) {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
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
        if (stateView != null) {
            row.addView(stateView)
        } else if (!plain) {
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron)
                setColorFilter(textSecondary)
                rotation = -90f
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            })
        }
        return row
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(cardStroke)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(10)
            bottomMargin = dp(10)
        }
    }

    private fun sheetField(
        hint: String, number: Boolean = false,
        password: Boolean = false, inRow: Boolean = false
    ): EditText = EditText(this).apply {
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
        layoutParams = if (inRow) {
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        } else {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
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
        dialog.window?.setWindowAnimations(R.style.BifrostSheetWindow)
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(cardFill)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), cardStroke)
            })
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(textSecondary)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
            val tick = View.OnTouchListener { v, e ->
                if (e.action == android.view.MotionEvent.ACTION_DOWN) {
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                }
                false
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)
                ?.setOnTouchListener(tick)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                ?.setOnTouchListener(tick)
        }
        dialog.show()
    }

    /** Bottom sheet with the glass card look; returns the dialog. */
    private fun bottomSheet(
        title: String,
        onDismissExtra: (() -> Unit)? = null,
        headerAction: View? = null,
        fillHeight: Boolean = false,
        build: (LinearLayout) -> Unit
    ): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(sheetFill)
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), cardStroke)
            }
            setPadding(dp(20), dp(10), dp(20), dp(24))
        }
        // The handle is a grab strip (Luis, 2026-12-16): drag the
        // sheet down past the threshold to dismiss it, with a tick
        // on the grab and another on the release.
        val grab = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
            ).apply { bottomMargin = dp(8) }
        }
        grab.addView(View(this).apply {
            background = pillDrawable(Color.rgb(52, 64, 82), Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER
            }
        })
        var grabY = 0f
        var dragged = 0f
        grab.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    grabY = e.rawY
                    dragged = 0f
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    dragged = (e.rawY - grabY).coerceAtLeast(0f)
                    sheet.translationY = dragged
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (dragged > dp(72)) {
                        v.performHapticFeedback(
                            android.view.HapticFeedbackConstants.VIRTUAL_KEY
                        )
                        dialog.dismiss()
                    } else {
                        sheet.animate().translationY(0f)
                            .setDuration(160).start()
                    }
                    true
                }
                else -> false
            }
        }
        sheet.addView(grab)
        if (headerAction != null) {
            // The action rides on the title's own line, at its
            // right end (Luis, 2026-12-16).
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(this).apply {
                text = title
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            titleRow.addView(headerAction)
            sheet.addView(titleRow)
        } else {
            sheet.addView(TextView(this).apply {
                text = title
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
            })
        }
        build(sheet)
        // The window spans the full screen (Luis, 2026-12-16): a
        // wrap-content window has no backdrop area, so the system
        // blur had nothing to show through. The panel rides at
        // the bottom of a transparent root; a tap on the backdrop
        // dismisses, and the swipe handle still drags the panel.
        val backdrop = FrameLayout(this)
        sheet.isClickable = true
        backdrop.addView(
            sheet,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (fillHeight) {
                    (resources.displayMetrics.heightPixels * 0.94f).toInt()
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                },
                Gravity.BOTTOM
            )
        )
        backdrop.setOnClickListener { dialog.dismiss() }
        // Keep the panel clear of the navigation bar: the
        // full-screen window no longer gets that inset for free
        // (Luis's clipped buttons, 2026-12-16).
        backdrop.setOnApplyWindowInsetsListener { _, insets ->
            val navBottom = if (
                android.os.Build.VERSION.SDK_INT >= 30
            ) {
                insets.getInsets(
                    android.view.WindowInsets.Type.navigationBars()
                ).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            (sheet.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.bottomMargin = navBottom
                sheet.layoutParams = it
            }
            insets
        }
        // Animated dim (Luis, 2026-12-16): no blur at all; the
        // backdrop is a plain dark scrim that fades in over the
        // page, and the window fade carries it out on dismiss.
        val scrim = View(this).apply {
            setBackgroundColor(Color.argb(150, 3, 5, 8))
            alpha = 0f
        }
        backdrop.addView(
            scrim, 0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        backdrop.post {
            scrim.animate().alpha(1f).setDuration(220).start()
        }
        dialog.setContentView(backdrop)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(R.style.BifrostSheetWindow)
            // Dim only (Luis, 2026-12-16): no blur anywhere; the
            // animated scrim inside the window darkens the page.
            setDimAmount(0f)
        }
        // Sheets form a stack (Luis, 2026-12-16): closing the top
        // one returns to the sheet beneath instead of closing all.
        sheetStack.addLast(dialog)
        dialog.setOnDismissListener {
            sheetStack.remove(dialog)
            if (activeSheet === dialog) {
                activeSheet = sheetStack.lastOrNull()
            }
            onDismissExtra?.invoke()
        }
        activeSheet = dialog
        dialog.show()
        return dialog
    }

    /** Custom select: a field-styled row that opens an option sheet. */
    // One option row for selection sheets: a label (plus an
    // optional sub-line), an accent check on the selected entry
    // and an optional trailing action. Shared by selectRow, the
    // update channel picker and the profile picker (audit
    // cleanup, 2026-12-16).
    private fun optionRow(
        label: String, sublabel: String?, checked: Boolean,
        trailing: View? = null, onClick: (View) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            isClickable = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        column.addView(TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(textPrimary)
        })
        if (sublabel != null) {
            column.addView(TextView(this).apply {
                text = sublabel
                textSize = 11.5f
                setTextColor(textSecondary)
            })
        }
        row.addView(column)
        if (trailing != null) row.addView(trailing)
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(accent)
            layoutParams = LinearLayout.LayoutParams(
                dp(20), dp(20)
            ).apply { marginStart = dp(8) }
            visibility = if (checked) {
                View.VISIBLE
            } else {
                View.INVISIBLE
            }
        })
        row.setOnClickListener {
            it.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
            onClick(row)
        }
        return row
    }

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
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            var current = options.indexOf(value.text.toString())
            bottomSheet(label) { sheet ->
                options.forEachIndexed { i, option ->
                    val opt = optionRow(option, null, i == current) { v ->
                        value.text = option
                        onSelect(i)
                        dismissSheetOf(v)
                    }
                    sheet.addView(opt)
                    if (i < options.size - 1) sheet.addView(divider())
                }
            }
        }
        parent.addView(row)
    }

    private var activeSheet: Dialog? = null
    private val sheetStack = ArrayDeque<Dialog>()
    private var pairTypeSheet: Dialog? = null
    private var profilePickTargetId: String? = null
    private var profilePickName: String = ""

    private fun dismissSheetOf(view: View) {
        // The stack listener restores activeSheet to the sheet
        // beneath; nulling it here would lose the parent sheet.
        activeSheet?.dismiss()
    }

    /** Pairing entry point: pick the kind of device, then its form. */
    private fun showPairTypeSheet() {
        // Already-linked targets leave the pairing flow (Luis,
        // 2026-12-16): with phone and TV both linked, the ADB
        // pairing entry disables itself. Forms stack over this
        // list now; closing a form returns here.
        val phoneUp = Connections.phoneIsUp()
        val tvUp = Connections.tvIsUp()
        val dialog = bottomSheet("Pair a device") { sheet ->
            val adbRow = actionRow(
                R.drawable.ic_tv, "Android device or TV",
                if (phoneUp && tvUp) {
                    "Phone and TV already linked"
                } else {
                    "Wireless debugging pairing code"
                }
            ) {
                showPairSheet()
            }
            if (phoneUp && tvUp) {
                adbRow.isEnabled = false
                adbRow.alpha = 0.45f
            }
            sheet.addView(adbRow)
            sheet.addView(actionRow(
                R.drawable.ic_camera, "Camera",
                "ONVIF camera: scan, address and password"
            ) {
                showCameraPairingSheet()
            })
            sheet.addView(actionRow(
                R.drawable.ic_bluetooth, "Bluetooth device",
                "BLE and classic serial: scan and pair"
            ) {
                showBlePairingSheet()
            })
            sheet.addView(actionRow(
                R.drawable.ic_serial, "Serial link",
                "OBD and serial devices over Wi-Fi TCP"
            ) {
                showLinkPairingSheet()
            })
        }
        pairTypeSheet = dialog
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
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                setOnClickListener { v ->
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                    val word = DeviceState.linkLabel(when {
                        isConnected -> DeviceState.Link.CONNECTED
                        BleClient.connectFailed(address) ->
                            DeviceState.Link.ERROR
                        else -> DeviceState.Link.PAIRED
                    })
                    showDeviceSheet(name, "ble:$address", "$word \u00b7 $address") { sheet ->
                        sheet.addView(buttonRow(
                            pillButton(
                                if (isConnected) "Disconnect" else "Connect",
                                primary = !isConnected
                            ) {
                                activeSheet?.dismiss()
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
                            },
                            pillButton("Forget", danger = true) {
                                activeSheet?.dismiss()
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
                    }
                }
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(iconChip(R.drawable.ic_bluetooth, accent))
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
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            val dotView = dot()
            setDot(dotView, DeviceState.color(when {
                isConnected -> DeviceState.Link.CONNECTED
                BleClient.connectFailed(address) -> DeviceState.Link.ERROR
                else -> DeviceState.Link.PAIRED
            }))
            (dotView.layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = 0
                marginEnd = 0
                marginStart = dp(6)
            }
            header.addView(dotView)
            block.addView(header)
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
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                setOnClickListener { v ->
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                    val word = DeviceState.linkLabel(when {
                        isOpen -> DeviceState.Link.CONNECTED
                        failed -> DeviceState.Link.ERROR
                        else -> DeviceState.Link.PAIRED
                    })
                    showDeviceSheet(name, "link:$id", "$word \u00b7 $detail") { sheet ->
                        sheet.addView(buttonRow(
                            pillButton(
                                if (isOpen) "Close" else "Open",
                                primary = !isOpen
                            ) {
                                activeSheet?.dismiss()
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
                            },
                            pillButton("Diagnostic") {
                                activeSheet?.dismiss()
                                showLinkDiagnostic(id, name)
                            }
                        ))
                        sheet.addView(buttonRow(
                            pillButton("Forget", danger = true) {
                                activeSheet?.dismiss()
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
                    }
                }
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(iconChip(R.drawable.ic_serial, violet))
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
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            val dotView = dot()
            setDot(dotView, DeviceState.color(when {
                isOpen -> DeviceState.Link.CONNECTED
                failed -> DeviceState.Link.ERROR
                else -> DeviceState.Link.PAIRED
            }))
            (dotView.layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = 0
                marginEnd = 0
                marginStart = dp(6)
            }
            header.addView(dotView)
            block.addView(header)
            linkDevicesBox.addView(block)
        }
    }

    /**
     * On-device diagnostic for a paired serial link (Layer 9): the
     * dialog lists the installed diagnostic profiles, the user
     * selects the one this link uses (the choice is stored on the
     * link's own record), stored profiles can be deleted, new ones
     * installed from a file, and the diagnostic runs here with a
     * live terminal-style log. The structured report rides the
     * event outbox to the agent whenever delivery works again. The
     * app bundles no profiles: they are data the user or the agent
     * supplies.
     */
    private fun showLinkDiagnostic(
        targetId: String, name: String, notice: String? = null
    ) {
        lateinit var logView: TextView
        lateinit var scroll: android.widget.ScrollView
        lateinit var resultsBox: LinearLayout
        lateinit var profileValue: TextView
        lateinit var runBtn: Button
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
        fun assignedId(): String =
            Connections.linkTarget(this, targetId)
                ?.optString("profile") ?: ""
        fun refreshRun() {
            val assigned = assignedId()
            val ready = assigned.isNotBlank() &&
                LinkProfiles.byId(this, assigned) != null
            runBtn.isEnabled = ready
            runBtn.alpha = if (ready) 1f else 0.5f
        }
        fun refreshField() {
            val assigned = assignedId()
            val profile = if (assigned.isBlank()) null
                else LinkProfiles.byId(this, assigned)
            if (profile != null) {
                profileValue.text = profile.optString("name")
                    .ifBlank { assigned }
                profileValue.setTextColor(textPrimary)
            } else {
                profileValue.text =
                    if (LinkProfiles.all(this).isEmpty()) {
                        "No profiles installed"
                    } else {
                        "No profile selected"
                    }
                profileValue.setTextColor(textSecondary)
            }
            refreshRun()
        }
        fun openProfilePicker() {
            bottomSheet("Profile") { sheet ->
                var listBox: LinearLayout? = null
                fun renderOptions() {
                    val box = listBox ?: return
                    box.removeAllViews()
                    val profiles = LinkProfiles.all(this)
                    val stored = LinkProfiles.storedIds(this)
                    val assigned = assignedId()
                    if (profiles.isEmpty()) {
                        box.addView(TextView(this).apply {
                            text = "No profiles installed"
                            textSize = 13f
                            setTextColor(amber)
                            setPadding(0, dp(8), 0, dp(2))
                        })
                        return
                    }
                    for (p in profiles) {
                        val pid = p.optString("id")
                        val pname = p.optString("name").ifBlank { pid }
                        val isAssigned = pid == assigned
                        val deleteBtn: View? = if (pid in stored) {
ImageView(this).apply {
                                setImageResource(
                                    R.drawable.ic_close
                                )
                                setColorFilter(textSecondary)
                                contentDescription =
                                    "Delete profile"
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        dp(22), dp(22)
                                    ).apply {
                                        marginStart = dp(8)
                                    }
                                setPadding(
                                    dp(3), dp(3), dp(3), dp(3)
                                )
                                setOnClickListener {
                                    confirm(
                                        "Delete profile",
                                        "Delete \u201c$pname\u201d? " +
                                            "Links using it will " +
                                            "need another profile " +
                                            "before they can run " +
                                            "a diagnostic.",
                                        "Delete"
                                    ) {
                                        if (LinkProfiles
                                                .deleteStored(
                                                    this@MainActivity,
                                                    pid
                                                )
                                        ) {
                                            if (assignedId() == pid) {
                                                Connections
                                                    .setLinkProfile(
                                                        this@MainActivity,
                                                        targetId, null
                                                    )
                                            }
                                            renderOptions()
                                            refreshField()
                                        }
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        val opt = optionRow(
                            pname, pid, isAssigned, deleteBtn
                        ) { v ->
                            Connections.setLinkProfile(
                                this@MainActivity, targetId, pid
                            )
                            refreshField()
                            dismissSheetOf(v)
                        }
                        box.addView(opt)
                    }
                }
                listBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                sheet.addView(listBox)
                renderOptions()
            }
        }
        fun startRun() {
            runBtn.isEnabled = false
            runBtn.alpha = 0.5f
            resultsBox.removeAllViews()
            resultsBox.visibility = View.GONE
            scroll.visibility = View.VISIBLE
            sb.clear()
            logView.text = ""
            thread {
                val report = LinkDiagnostic.diagnose(
                    this@MainActivity, targetId
                ) { line, tone ->
                    runOnUiThread { appendLine(line, tone) }
                }
                runOnUiThread {
                    runBtn.text = "Run again"
                    showDiagnosticResults(resultsBox, report)
                    refreshField()
                    refreshStatus()
                }
            }
        }
        bottomSheet("Diagnostic") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Profiles are data files with the steps this " +
                    "link runs. Select the profile for $name: the " +
                    "choice is saved on the link and used every " +
                    "time, until you change it. Install one from a " +
                    "file, or have your agent send one."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            if (notice != null) {
                sheet.addView(TextView(this).apply {
                    text = notice
                    textSize = 13f
                    setTextColor(amber)
                    setPadding(0, dp(8), 0, 0)
                })
            }
            val field = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = fieldDrawable()
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                isClickable = true
            }
            profileValue = TextView(this).apply {
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            field.addView(profileValue)
            field.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron)
                setColorFilter(textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    dp(18), dp(18)
                )
            })
            field.setOnClickListener {
                it.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                openProfilePicker()
            }
            sheet.addView(field)
            logView = TextView(this).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(textSecondary)
            }
            scroll = android.widget.ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                ).apply { topMargin = dp(10) }
                visibility = View.GONE
                addView(logView)
            }
            sheet.addView(scroll)
            resultsBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            sheet.addView(resultsBox)
            val installBtn = pillButton("Install profile") {
                profilePickTargetId = targetId
                profilePickName = name
                val intent = Intent(
                    Intent.ACTION_OPEN_DOCUMENT
                ).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(intent, REQ_PROFILE_FILE)
            }
            runBtn = pillButton("Run diagnostic", primary = true) {
                startRun()
            }
            sheet.addView(buttonRow(installBtn, runBtn))
            refreshField()
        }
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
        val dialog = bottomSheet(
            "Pair a Bluetooth device",
            onDismissExtra = {
                try {
                    scanner?.stopScan(callback)
                } catch (e: Exception) {
                    // Already stopped.
                }
            }
        ) { sheet ->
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
    }

    private fun showPairSheet() {
        // Targets already linked are not offered again.
        val targetIds = listOf(0, 1).filter {
            if (it == 0) {
                !Connections.phoneIsUp()
            } else {
                !Connections.tvIsUp()
            }
        }.ifEmpty { listOf(0, 1) }
        var target = targetIds.first()
        lateinit var hostField: EditText
        lateinit var portField: EditText
        lateinit var codeField: EditText
        lateinit var statusRow: LinearLayout
        lateinit var statusIcon: ImageView
        lateinit var statusText: TextView
        lateinit var pairBtn: TextView
        val dialog = bottomSheet("Pair a device") { sheet ->
            sheet.addView(TextView(this).apply {
                text = "Open Wireless debugging on the target and choose “Pair device with pairing code”. Enter the address, port and code it shows."
                textSize = 13f
                setTextColor(textSecondary)
                setPadding(0, dp(6), 0, 0)
            })
            hostField = sheetField("IP address")
            if (target == 0) {
                hostField.setText("127.0.0.1")
                hostField.isEnabled = false
            } else {
                hostField.setText(
                    Connections.tvEndpoint(this)
                        .substringBefore(":")
                )
            }
            selectRow(
                sheet, "Target",
                targetIds.map { if (it == 0) "This phone" else "TV" },
                targetIds.indexOf(target)
            ) { sel ->
                target = targetIds[sel]
                if (target == 0) {
                    hostField.setText("127.0.0.1")
                    hostField.isEnabled = false
                } else {
                    hostField.setText(
                        Connections.tvEndpoint(this)
                            .substringBefore(":")
                    )
                    hostField.isEnabled = true
                }
            }
            sheet.addView(hostField)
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
                val host = hostField.text.toString().trim()
                if (port == null || code.length != 6 ||
                    (target != 0 && host.isEmpty())
                ) {
                    statusIcon.visibility = View.GONE
                    statusText.text =
                        "Enter the address, the pairing port and the 6-digit code."
                    statusText.setTextColor(amber)
                    statusRow.visibility = View.VISIBLE
                } else {
                    pairBtn.isEnabled = false
                    pairBtn.alpha = 0.5f
                    portField.isEnabled = false
                    codeField.isEnabled = false
                    hostField.isEnabled = false
                    statusIcon.visibility = View.GONE
                    statusText.text = "Pairing…"
                    statusText.setTextColor(textSecondary)
                    statusRow.visibility = View.VISIBLE
                    pair(target == 0, host, port, code) { ok ->
                        if (ok) {
                            statusIcon.visibility = View.VISIBLE
                            statusText.text = "Connected"
                            statusText.setTextColor(accent)
                            refreshStatus()
                            android.os.Handler(android.os.Looper.getMainLooper())
                                .postDelayed({
                                    activeSheet?.dismiss()
                                    // A finished pairing closes the
                                    // type list too; it would come
                                    // back stale otherwise.
                                    if (activeSheet === pairTypeSheet) {
                                        activeSheet?.dismiss()
                                        pairTypeSheet = null
                                    }
                                }, 1200)
                        } else {
                            statusIcon.visibility = View.GONE
                            statusText.text =
                                "Pairing failed. Check the code and port, then try again."
                            statusText.setTextColor(red)
                            pairBtn.isEnabled = true
                            pairBtn.alpha = 1f
                            portField.isEnabled = true
                            codeField.isEnabled = true
                            hostField.isEnabled = target != 0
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

    /** Cast step 1: what to cast (Luis, 2026-12-16). */
    private fun showCastSheet() {
        val tvUp = Connections.tvIsUp()
        bottomSheet("Cast") { sheet ->
            val fileRow = actionRow(
                R.drawable.ic_file, "File",
                if (tvUp) {
                    "A video or audio file from this phone"
                } else {
                    "Needs a linked TV"
                }
            ) { pickCastFile() }
            if (!tvUp) {
                fileRow.isEnabled = false
                fileRow.alpha = 0.45f
            }
            sheet.addView(fileRow)
            sheet.addView(divider())
            val urlRow = actionRow(
                R.drawable.ic_link, "URL",
                if (tvUp) {
                    "A media link or a YouTube video"
                } else {
                    "Needs a linked TV"
                }
            ) { showCastUrlSheet() }
            if (!tvUp) {
                urlRow.isEnabled = false
                urlRow.alpha = 0.45f
            }
            sheet.addView(urlRow)
            sheet.addView(divider())
            sheet.addView(actionRow(
                R.drawable.ic_camera, "Camera",
                "The paired camera, live or stills"
            ) { showCameraTargetsSheet() })
        }
    }

    private fun pickCastFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*")
            )
        }
        startActivityForResult(intent, REQ_CAST_FILE)
    }

    private fun showCastUrlSheet() {
        lateinit var urlField: EditText
        bottomSheet("Cast a URL") { sheet ->
            urlField = sheetField("Media or YouTube URL (https://...)")
            sheet.addView(urlField)
            sheet.addView(buttonRow(
                pillButton("Continue", primary = true) {
                    val url = urlField.text.toString().trim()
                    if (url.isNotBlank()) {
                        showCastDestinationSheet {
                            thread { castLoad(url) }
                        }
                    }
                }
            ))
        }
    }

    /** Cast step 2: the destination. Media goes to the paired TV. */
    private fun showCastDestinationSheet(onCast: () -> Unit) {
        val tvUp = Connections.tvIsUp()
        bottomSheet("Cast to") { sheet ->
            val tvRow = actionRow(
                R.drawable.ic_tv, "TV",
                if (tvUp) "The paired TV, via Cast" else "TV not linked"
            ) {
                activeSheet?.dismiss()
                onCast()
            }
            if (!tvUp) {
                tvRow.isEnabled = false
                tvRow.alpha = 0.45f
            }
            sheet.addView(tvRow)
        }
    }

    /** Load media on the TV's Cast receiver. Call off the UI thread. */
    private fun castLoad(contentId: String) {
        val res = CastClient.execute(this, org.json.JSONObject().apply {
            put("action", "load")
            put("content_id", contentId)
        })
        runOnUiThread {
            if (res.optBoolean("ok")) {
                logOk("Casting to the TV.")
            } else {
                val msg = res.optJSONObject("error")
                    ?.optString("message")
                    ?: res.optString("error").ifBlank { "unknown error" }
                logError("Cast failed: $msg")
            }
        }
    }

    private fun showCameraTargetsSheet() {
        val dialog = bottomSheet("Show camera on") { sheet ->
            val tvUp = Connections.tvIsUp()
            val phoneUp = Connections.phoneIsUp()
            val tvRow = actionRow(
                R.drawable.ic_tv, "TV",
                if (tvUp) "Live, on the paired TV" else "TV not linked"
            ) {
                activeSheet?.dismiss()
                runCameraTarget("tv")
            }
            if (!tvUp) {
                tvRow.isEnabled = false
                tvRow.alpha = 0.45f
            }
            sheet.addView(tvRow)
            val phoneRow = actionRow(
                R.drawable.ic_nav_devices, "This phone",
                if (phoneUp) "The in-app viewer" else "Phone not linked"
            ) {
                activeSheet?.dismiss()
                runCameraTarget("phone")
            }
            if (!phoneUp) {
                phoneRow.isEnabled = false
                phoneRow.alpha = 0.45f
            }
            sheet.addView(phoneRow)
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

    /**
     * Paint the hero device stats from the last-known state (the
     * same prefs the widget renders), so the row is never blank
     * while a live snapshot is still in flight, and never stays
     * blank when a hung fetch blocks the live one. applyActivity
     * overwrites this with live values when its fetch lands.
     */
    private fun paintHeroStat(
        name: String, dot: View, text: TextView, screen: String?
    ) {
        val link = DeviceState.linkFor(name)
        setDot(dot, DeviceState.color(link))
        text.text = "$name \u00b7 " + DeviceState.lineLabel(link, screen)
    }

    private fun paintHeroStats() {
        if (!::statusTvText.isInitialized) return
        val prefs = getSharedPreferences("bifrost_activity", MODE_PRIVATE)
        paintHeroStat(
            "TV", statusTvDot, statusTvText,
            prefs.getString("screen_tv", null)
        )
        paintHeroStat(
            "Phone", statusPhoneDot, statusPhoneText,
            prefs.getString("screen_phone", null)
        )
    }

    private fun refreshStatus() {
        val running = BridgeService.isRunning()
        paintServerChip(running)
        paintHeroStats()
        heroDots.forEach { setDot(it, if (running) green else gray) }
        heroState.text = if (running) "Bridge active" else "Bridge stopped"
        heroDetail.text = if (running) {
            "Listening on port ${BridgeServer.PORT} · token-gated"
        } else {
            "Start the server so the agent can reach this phone and the TV."
        }
        heroArcs?.setMode(
            when {
                !running -> 0
                Connections.tvIsUp() || Connections.phoneIsUp() -> 2
                else -> 1
            }
        )
        paintTiles()
        StatusWidget.refresh(this)
        serverPower?.setColorFilter(if (running) green else textSecondary)
        serverPower?.contentDescription =
            if (running) "Stop the server" else "Start the server"
        val token = Connections.token(this)
        if (::tokenView.isInitialized) {
            tokenView.text = if (tokenShown) token else "••••••••••••••••••••••••"
        }

        // Color carries the state (Luis, 2026-12-14): green =
        // connected, amber = paired, red = the last attempt failed.
        val phoneUp = Connections.phoneIsUp()
        setDot(phoneDot, DeviceState.color(DeviceState.phoneLink()))
        phoneDetail.text = listOfNotNull(
            Connections.phoneEndpoint ?: "127.0.0.1 (auto)",
            phoneModel
        ).joinToString(" · ")

        val tvUp = Connections.tvIsUp()
        setDot(tvDot, DeviceState.color(DeviceState.tvLink()))
        tvDetail.text = listOfNotNull(
            Connections.tvEndpoint(this),
            tvModel
        ).joinToString(" · ")
        if (running) {
            heroDetail.text = when {
                tvUp && phoneUp -> "Phone and TV linked"
                tvUp -> "TV linked"
                phoneUp -> "Phone linked"
                else -> "No devices linked yet"
            }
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
                setDot(cameraDot, DeviceState.color(
                    if (HlsLive.isRunning()) DeviceState.Link.CONNECTED
                    else DeviceState.Link.PAIRED))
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
        val rStatus = RelayClient.status
        relayState.text = when {
            !relayOn -> "Off"
            rStatus.startsWith("error") ->
                DeviceState.linkLabel(DeviceState.Link.ERROR)
            else -> DeviceState.linkLabel(DeviceState.Link.CONNECTED)
        }
        relayState.setTextColor(when {
            !relayOn -> textSecondary
            rStatus.startsWith("error") -> red
            else -> textPrimary
        })
        if (::relayDotV.isInitialized) {
            setDot(relayDotV, DeviceState.color(when {
                !relayOn -> DeviceState.Link.ABSENT
                rStatus.startsWith("error") -> DeviceState.Link.ERROR
                else -> DeviceState.Link.CONNECTED
            }))
        }
        if (::relayDetail.isInitialized) {
            relayDetail.text = if (relayOn) rStatus else "Local network only"
        }
        if (::e2eChip.isInitialized) {
            e2eChip.visibility = if (relayOn && RelayCrypto.hasKey(this)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        if (::tokenStateV.isInitialized) {
            tokenStateV.text = "Configured"
            tokenStateV.setTextColor(green)
        }
        if (::e2eStateV.isInitialized) {
            val hasKey = RelayCrypto.hasKey(this)
            e2eStateV.text = if (hasKey) "On device" else "Not set"
            e2eStateV.setTextColor(if (hasKey) green else amber)
        }
        if (::lastCmdTitle.isInitialized) {
            val newest = CommandRecordStore.list(this, 1, 0).firstOrNull()
            val entries = if (newest == null) Audit.list(this, 1).optJSONArray("entries") else null
            val last = if (entries != null && entries.length() > 0) entries.optJSONObject(0) else null
            if (newest == null && last == null) {
                lastCmdCard?.visibility = View.GONE
            } else {
                lastCmdCard?.visibility = View.VISIBLE
                lastCmdTitle.text = "Last command"
                if (newest != null) {
                    val atMs = newest.created_at_ms ?: newest.offered_at_ms ?: 0L
                    val total = spanValue(newest, "total")?.let { "$it ms" } ?: "—"
                    lastCmdDetail.text = listOf(newest.kind ?: "Command", total, relativeTime(atMs))
                        .joinToString(" · ")
                    lastCmdState.text = newest.status?.replace('_', ' ')?.replaceFirstChar { it.uppercase() } ?: "—"
                    lastCmdState.setTextColor(commandStatusColor(newest.status))
                    lastCmdCard?.setOnClickListener {
                        it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        showCommandDetail(newest)
                    }
                } else {
                    val audit = last!!
                    val atMs = audit.optLong("at", 0L)
                    val whenStr = if (atMs > 0L) java.text.SimpleDateFormat(
                        "HH:mm:ss", java.util.Locale.getDefault()
                    ).format(java.util.Date(atMs)) else ""
                    lastCmdDetail.text = listOf(
                        audit.optString("label").ifBlank { "Command" },
                        audit.optString("transport"), whenStr
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    val okCmd = audit.optBoolean("ok", false)
                    lastCmdState.text = if (okCmd) "OK" else "Failed"
                    lastCmdState.setTextColor(if (okCmd) green else red)
                    lastCmdCard?.setOnClickListener {
                        it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        showObservabilitySheet()
                    }
                }
            }
        }
        obsEntrySubtitle?.text = "${CommandRecordStore.size(this)} commands · on this phone only"
        if (::executorDetail.isInitialized) {
            if (::executorState.isInitialized) {
                // The executor's health as one verdict line:
                // until now the card showed three clock times
                // and the reader had to do the math. The
                // verdict comes from RelayClient.healthy(),
                // the same fact the stall watchdog uses.
                val nowMs = System.currentTimeMillis()
                val pollAt = RelayClient.lastPollOkAt
                val ageMs = if (pollAt > 0L) {
                    nowMs - pollAt
                } else {
                    -1L
                }
                val ageText = when {
                    ageMs < 0L -> "no poll yet"
                    ageMs < 60_000L ->
                        "poll ${ageMs / 1000} s ago"
                    ageMs < 3_600_000L ->
                        "poll ${ageMs / 60_000} min ago"
                    else -> "poll ${ageMs / 3_600_000} h ago"
                }
                val flying = RelayClient.inFlightCount()
                val flightText = if (flying > 0) {
                    "$flying in flight"
                } else {
                    "idle"
                }
                val (word, color) = when {
                    !RelayClient.isEnabled(this) ||
                        RelayClient.status == "off" ->
                        "Off" to gray
                    RelayClient.healthy() ->
                        "Connected" to green
                    RelayClient.status.startsWith("error") ->
                        "Error" to red
                    else -> "Stalled" to amber
                }
                executorState.text =
                    listOf(word, ageText, flightText)
                        .joinToString(" · ")
                executorState.setTextColor(color)
            }
            fun hhmmss(ms: Long): String = if (ms > 0L) {
                java.text.SimpleDateFormat(
                    "HH:mm:ss", java.util.Locale.getDefault()
                ).format(java.util.Date(ms))
            } else {
                "\u2014"
            }
            executorDetail.text = listOf(
                "Poll ${hhmmss(RelayClient.lastPollOkAt)}",
                "Claim ${hhmmss(RelayClient.lastClaimAt)}",
                "Result ${hhmmss(RelayClient.lastResultAt)}"
            ).joinToString(" \u00b7 ")
            val sp = RelayClient.lastSpans
            executorSpans.text = if (sp == null) {
                "No relay command executed yet"
            } else {
                listOf(
                    sp.optString("kind").ifBlank { "command" },
                    "total ${sp.optLong("total_ms")} ms",
                    "queue ${sp.optLong("queue_ms")}",
                    "decrypt ${sp.optLong("decrypt_ms")}",
                    "exec ${sp.optLong("exec_ms")}",
                    "post ${sp.optLong("post_ms")}"
                ).joinToString(" \u00b7 ")
            }
        }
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

        // Presence card (Status).
        if (::presenceTitle.isInitialized) {
            val st = Presence.status(this)
            val pState = st.optString("state", "unknown")
            val homeSet = st.optBoolean("home_set", false)
            presenceTitle.text = when {
                !homeSet -> "Presence not set"
                pState == "home" -> "Home"
                pState == "away" -> "Away"
                else -> "Unknown"
            }
            val sinceMs = if (st.isNull("since")) 0L else st.optLong("since", 0L)
            presenceDetail.text = when {
                !homeSet -> "Mark this network as home"
                sinceMs > 0L -> "Home network \u00b7 since " + java.text.SimpleDateFormat(
                    "HH:mm", java.util.Locale.getDefault()
                ).format(java.util.Date(sinceMs))
                else -> "Home network"
            }
            setDot(presenceDotV, DeviceState.color(when {
                !homeSet -> DeviceState.Link.ABSENT
                pState == "home" -> DeviceState.Link.CONNECTED
                pState == "away" -> DeviceState.Link.PAIRED
                else -> DeviceState.Link.ABSENT
            }))
        }
        refreshActivityCards()
    }

    /**
     * The Status activity stats and the Now Playing card read the
     * activity sampler on a background thread (its snapshot runs
     * live dumpsys reads), throttled so refreshStatus can call this
     * freely.
     */
    private fun refreshActivityCards(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!::statusTvText.isInitialized) return
        // A fetch stuck behind slow device links must not swallow
        // every later refresh (Luis, 2026-12-17: leave and
        // re-enter the app and the hero stats stayed blank while
        // one hung fetch blocked every retry). After 45 s the
        // in-flight fetch counts as stale and a fresh one starts;
        // the generation counter keeps the stale thread from
        // painting over the fresh one when it finally returns.
        val staleFetch = activityFetching &&
            now - activityFetchAt > 45_000
        if (activityFetching && !staleFetch) return
        if (!force && !staleFetch && now - activityFetchAt < 20_000) {
            return
        }
        activityFetching = true
        activityFetchAt = now
        val gen = ++activityFetchGen
        thread {
            val tv = try {
                ActivityState.snapshot(this@MainActivity, "tv")
            } catch (e: Exception) { null }
            val ph = try {
                ActivityState.snapshot(this@MainActivity, "phone")
            } catch (e: Exception) { null }
            runOnUiThread {
                if (gen != activityFetchGen) return@runOnUiThread
                activityFetching = false
                applyActivity(tv, statusTvDot, statusTvText, "TV")
                applyActivity(ph, statusPhoneDot, statusPhoneText, "Phone")
                // The snapshots above just refreshed the widget's
                // screen prefs (ActivityState write-through);
                // re-render the widget from them so both surfaces
                // show the same word at the same moment.
                StatusWidget.refresh(this@MainActivity)
                val media = tv?.optJSONObject("media")
                if (media == null) {
                    // No media (Luis, 2026-12-16): the card stays
                    // and says so instead of disappearing.
                    npCardView?.visibility = View.VISIBLE
                    npTitle.text = "No media is playing"
                    npSub.text = ""
                    npSub.visibility = View.GONE
                    npPlayback.text = ""
                    npControlsRow?.visibility = View.GONE
                    npPlaying = false
                    npPosMs = -1
                } else {
                    npCardView?.visibility = View.VISIBLE
                    npSub.visibility = View.VISIBLE
                    npControlsRow?.visibility = View.VISIBLE
                    val rawTitle = media.optString("title")
                    npTitle.text = if (rawTitle.isBlank()) {
                        friendlyApp(media.optString("app"))
                    } else {
                        rawTitle
                    }
                    val artist = media.optString("artist")
                    npSub.text = listOf(
                        artist, friendlyApp(media.optString("app"))
                    ).filter { it.isNotBlank() }.distinct().joinToString(" \u00b7 ")
                    npPlayback.text = when (media.optString("state")) {
                        "playing" -> "Playing"
                        "paused" -> "Paused"
                        "buffering" -> "Buffering"
                        else -> ""
                    }
                    npPosMs = if (media.has("position_ms")) {
                        media.optLong("position_ms")
                    } else {
                        -1L
                    }
                    npSpeed = media.optDouble("speed", 0.0).toFloat()
                    npPlaying = media.optString("state") == "playing"
                    npPosAt = android.os.SystemClock.elapsedRealtime()
                    npPlayBtn?.setImageResource(
                        if (npPlaying) R.drawable.ic_pause
                        else R.drawable.ic_play
                    )
                    npElapsed.visibility = if (npPosMs >= 0) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                    updateNpElapsed()
                }
            }
        }
    }

    /** The elapsed clock under the On TV controls. */
    private fun updateNpElapsed() {
        if (!::npElapsed.isInitialized) return
        if (npCardView?.visibility != View.VISIBLE || npPosMs < 0) return
        var pos = npPosMs
        if (npPlaying && npSpeed > 0f) {
            pos += ((android.os.SystemClock.elapsedRealtime() - npPosAt) *
                npSpeed).toLong()
        }
        npElapsed.text = fmtElapsed(pos)
    }

    private fun fmtElapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec)
        else "%d:%02d".format(m, sec)
    }

    /** Media keys to the TV, then a forced activity refresh. */
    private fun tvMediaKey(code: Int) {
        thread {
            Connections.tvKey(this, code)
            Thread.sleep(700)
            runOnUiThread { refreshActivityCards(force = true) }
        }
    }

    private fun applyActivity(
        snap: org.json.JSONObject?, dotV: View, textV: TextView, name: String
    ) {
        if (snap == null || !snap.optBoolean("connected", false)) {
            val link = DeviceState.linkFor(name)
            setDot(dotV, DeviceState.color(link))
            textV.text = "$name \u00b7 " +
                DeviceState.lineLabel(link, null)
            if (name == "TV") {
                tvPowerOn = false
                paintPowerTile()
            }
            return
        }
        val screen = if (snap.isNull("screen")) {
            null
        } else {
            snap.optString("screen").ifBlank { null }
        }
        textV.text = "$name \u00b7 " +
            DeviceState.lineLabel(DeviceState.Link.CONNECTED, screen)
        // Reached only when the snapshot says connected, so the
        // link dot is green by definition; the screen state stays
        // in the text above, never in the dot.
        setDot(dotV, DeviceState.GREEN)
        if (name == "TV") {
            tvPowerOn = screen == "awake" || screen == "dreaming"
            paintPowerTile()
        }
    }

    private fun friendlyApp(pkg: String): String = when {
        pkg.contains("spotify") -> "Spotify"
        pkg.contains("youtube") -> "YouTube"
        pkg.isBlank() -> ""
        else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    /** The power tile's action, shared with the remote sheet's
     *  header button: off by key when the TV reports on, the
     *  full wake (Cast doorbell first) when it does not. */
    private fun tvPowerAction() {
        if (!tvPowerOn) {
            // A wake can take a while against a sleeping TV;
            // say so at press time instead of sitting silent
            // until the verdict (field report 2026-12-24: the
            // button read as dead while the wake was working).
            log("Waking the TV...", "tv")
        }
        thread {
            if (tvPowerOn) {
                val delivered = Connections.tvKey(this, 26)
                runOnUiThread {
                    if (delivered) logOk("TV off.", "tv")
                    else logError("Power off failed.", "tv")
                    delayedRefresh()
                    refreshActivityCards(force = true)
                }
            } else {
                val (ok, msg) = Connections.wakeTv(this)
                runOnUiThread {
                    if (ok) logOk("TV awake.", "tv")
                    else logError("Wake failed: $msg", "tv")
                    delayedRefresh()
                    refreshActivityCards(force = true)
                }
            }
        }
    }

    /** A press-and-hold key: one press on contact, then repeats
     *  while held (the volume rocker and the D-pad). */
    private fun repeatKeyListener(code: Int): View.OnTouchListener {
        val tick = object : Runnable {
            override fun run() {
                tvKeyEvent(code)
                npHandler.postDelayed(this, 110)
            }
        }
        return View.OnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.VIRTUAL_KEY
                    )
                    tvKeyEvent(code)
                    npHandler.postDelayed(tick, 400)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    npHandler.removeCallbacks(tick)
                    true
                }
                else -> false
            }
        }
    }

    /** An icon-only control cell for the remote sheet: a
     *  rounded plate with a centered glyph (and an optional
     *  symbol beside it, for the volume pair), one weight in
     *  its row. Luis, 2026-12-24: iconography over text for
     *  the control buttons. */
    private fun iconCell(
        icon: Int, code: Int, repeat: Boolean = false,
        primary: Boolean = false, symbol: String? = null
    ): LinearLayout {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillDrawable(
                if (primary) solidTint(accent, 38)
                else Color.rgb(30, 39, 53),
                if (primary) accent else cardStroke
            )
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            isClickable = true
        }
        cell.addView(ImageView(this).apply {
            setImageResource(icon)
            setColorFilter(if (primary) accent else textPrimary)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        if (symbol != null) {
            cell.addView(TextView(this).apply {
                text = symbol
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (primary) accent else textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(3) }
            })
        }
        if (repeat) {
            cell.setOnTouchListener(repeatKeyListener(code))
        } else {
            cell.setOnClickListener {
                it.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                tvKeyEvent(code)
            }
        }
        return cell
    }

    private fun padDirection(rotation: Float, code: Int): ImageView {
        return ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            this.rotation = rotation
            setColorFilter(textPrimary)
            setPadding(dp(13), dp(13), dp(13), dp(13))
            isClickable = true
            setOnTouchListener(repeatKeyListener(code))
        }
    }

    /**
     * The full TV remote (Luis, 2026-12-24), grown from the old
     * Volume sheet: a circular D-pad, Back and Home, the
     * volume rocker, and a keyboard area that opens on its own
     * when the TV asks for text (remote IME show request). When
     *  the phone keyboard is up, the sheet compacts down to the
     *  text area so the field stays visible above it. Keys ride
     *  the tvKey seam
     * (remote tier first, debug tier as fallback); text rides
     * the IME channel when the TV has announced a field, with
     * the debug tier's input text behind it.
     */
    private fun showTvRemoteSheet() {
        var kbArea: LinearLayout? = null
        var sheetRoot: View? = null
        val compactViews = mutableListOf<View>()
        var layoutCleanup: (() -> Unit)? = null
        var kbField: EditText? = null
        var kbLabel: TextView? = null
        var kbDirty = false
        var kbSyncing = false

        fun labelFor(st: RemoteTransport.ImeState?): String =
            if (st?.label.isNullOrBlank()) {
                "Text for the TV's focused field"
            } else {
                "TV is asking for text \u00b7 ${st?.label}"
            }

        /** Mirror the TV's announced field content into the
         *  sheet's input (Luis, 2026-12-24), unless the user
         *  has unsent edits of their own sitting in it. */
        fun syncKbField(st: RemoteTransport.ImeState) {
            val f = kbField ?: return
            kbSyncing = true
            f.setText(st.value)
            f.setSelection(f.text.length)
            kbSyncing = false
        }

        fun setKbVisible(vis: Boolean) {
            val area = kbArea ?: return
            area.visibility = if (vis) View.VISIBLE else View.GONE
            if (vis && !kbDirty) {
                RemoteTransport.imeState?.let { syncKbField(it) }
            }
            if (vis) {
                kbField?.requestFocus()
                kbField?.postDelayed({
                    val imm = getSystemService(
                        android.content.Context.INPUT_METHOD_SERVICE
                    ) as android.view.inputmethod.InputMethodManager
                    kbField?.let {
                        imm.showSoftInput(
                            it,
                            android.view.inputmethod.InputMethodManager
                                .SHOW_IMPLICIT
                        )
                    }
                }, 200)
            }
        }

        fun sendKb() {
            val field = kbField ?: return
            val text = field.text.toString()
            // An empty send is the delete-everything edit
            // when the TV's field still holds text; with
            // nothing on either side it is a no-op.
            if (text.isEmpty() &&
                RemoteTransport.imeState?.value.isNullOrEmpty()
            ) {
                return
            }
            thread {
                val route = Connections.tvSendText(this, text)
                runOnUiThread {
                    if (route != null) {
                        // The field mirrors the TV's text
                        // now; keep it (Luis, 2026-12-24)
                        // instead of clearing it and losing
                        // the thread of what the TV shows.
                        kbDirty = false
                        logOk("Text sent to the TV.", "tv")
                    } else {
                        logError("Text failed: no TV tier is up.", "tv")
                    }
                }
            }
        }

        val listener: (RemoteTransport.ImeState) -> Unit = { st ->
            runOnUiThread {
                kbLabel?.text = labelFor(st)
                setKbVisible(true)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            setColorFilter(if (tvPowerOn) red else green)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                dp(36), dp(36)
            ).apply { marginStart = dp(8) }
            isClickable = true
            setOnClickListener {
                it.performHapticFeedback(
                    android.view.HapticFeedbackConstants.VIRTUAL_KEY
                )
                tvPowerAction()
            }
        })

        val dialog = bottomSheet(
            "TV remote",
            onDismissExtra = {
                layoutCleanup?.invoke()
                if (RemoteTransport.imeListener === listener) {
                    RemoteTransport.imeListener = null
                }
                val imm = getSystemService(
                    android.content.Context.INPUT_METHOD_SERVICE
                ) as android.view.inputmethod.InputMethodManager
                kbField?.let {
                    imm.hideSoftInputFromWindow(it.windowToken, 0)
                }
            },
            headerAction = header
        ) { sheet ->
            sheetRoot = sheet
            if (!Connections.tvConfigured(this)) {
                sheet.addView(TextView(this).apply {
                    text = "The TV is not connected. Connect it from the Devices tab first."
                    textSize = 13f
                    setTextColor(textSecondary)
                    setPadding(0, dp(6), 0, 0)
                })
            } else {
                val statusText = TextView(this).apply {
                    text = "Keys ride the TV link. When the TV asks for text, the keyboard opens here."
                    textSize = 13f
                    setTextColor(textSecondary)
                    setPadding(0, dp(6), 0, 0)
                }
                sheet.addView(statusText)
                compactViews += statusText

                // The D-pad: a circular plate, four chevrons and
                // the OK in the middle.
                val pad = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(cardFill)
                        setStroke(dp(1), cardStroke)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        dp(248), dp(248)
                    ).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = dp(16)
                    }
                }
                pad.addView(
                    padDirection(180f, RemoteTransport.KEY_DPAD_UP)
                        .apply {
                            layoutParams = FrameLayout.LayoutParams(
                                dp(62), dp(62)
                            ).apply {
                                gravity = Gravity.TOP or
                                    Gravity.CENTER_HORIZONTAL
                                topMargin = dp(8)
                            }
                        }
                )
                pad.addView(
                    padDirection(0f, RemoteTransport.KEY_DPAD_DOWN)
                        .apply {
                            layoutParams = FrameLayout.LayoutParams(
                                dp(62), dp(62)
                            ).apply {
                                gravity = Gravity.BOTTOM or
                                    Gravity.CENTER_HORIZONTAL
                                bottomMargin = dp(8)
                            }
                        }
                )
                pad.addView(
                    padDirection(90f, RemoteTransport.KEY_DPAD_LEFT)
                        .apply {
                            layoutParams = FrameLayout.LayoutParams(
                                dp(62), dp(62)
                            ).apply {
                                gravity = Gravity.START or
                                    Gravity.CENTER_VERTICAL
                                marginStart = dp(8)
                            }
                        }
                )
                pad.addView(
                    padDirection(270f, RemoteTransport.KEY_DPAD_RIGHT)
                        .apply {
                            layoutParams = FrameLayout.LayoutParams(
                                dp(62), dp(62)
                            ).apply {
                                gravity = Gravity.END or
                                    Gravity.CENTER_VERTICAL
                                marginEnd = dp(8)
                            }
                        }
                )
                pad.addView(TextView(this).apply {
                    text = "OK"
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(accent)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(solidTint(accent, 38))
                        setStroke(dp(1), accent)
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        dp(74), dp(74)
                    ).apply { gravity = Gravity.CENTER }
                    isClickable = true
                    setOnClickListener {
                        it.performHapticFeedback(
                            android.view.HapticFeedbackConstants
                                .VIRTUAL_KEY
                        )
                        tvKeyEvent(RemoteTransport.KEY_DPAD_CENTER)
                    }
                })
                sheet.addView(pad)
                compactViews += pad

                val navRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(14), 0, 0)
                }
                navRow.addView(iconCell(
                    R.drawable.ic_back, RemoteTransport.KEY_BACK
                ))
                navRow.addView(iconCell(
                    R.drawable.ic_home, RemoteTransport.KEY_HOME
                ).apply {
                    (layoutParams as LinearLayout.LayoutParams)
                        .marginStart = dp(8)
                })
                sheet.addView(navRow)
                compactViews += navRow

                // Mute and the volume rocker, as icons.
                val volRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(10), 0, 0)
                }
                volRow.addView(iconCell(
                    R.drawable.ic_speaker_mute,
                    RemoteTransport.KEY_VOLUME_MUTE
                ))
                volRow.addView(iconCell(
                    R.drawable.ic_speaker,
                    RemoteTransport.KEY_VOLUME_DOWN,
                    repeat = true, symbol = "\u2212"
                ).apply {
                    (layoutParams as LinearLayout.LayoutParams)
                        .marginStart = dp(8)
                })
                volRow.addView(iconCell(
                    R.drawable.ic_speaker,
                    RemoteTransport.KEY_VOLUME_UP,
                    repeat = true, primary = true, symbol = "+"
                ).apply {
                    (layoutParams as LinearLayout.LayoutParams)
                        .marginStart = dp(8)
                })
                sheet.addView(volRow)
                compactViews += volRow

                // The keyboard area: hidden until the TV asks
                // for text or the header toggle opens it.
                val area = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(14) }
                }
                val label = TextView(this).apply {
                    text = labelFor(RemoteTransport.imeState)
                    textSize = 13f
                    setTextColor(textSecondary)
                }
                area.addView(label)
                val inputRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                val field = sheetField("Type text").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(56), 1f
                    )
                    textSize = 16f
                    imeOptions =
                        android.view.inputmethod.EditorInfo
                            .IME_ACTION_SEND
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId ==
                            android.view.inputmethod.EditorInfo
                                .IME_ACTION_SEND
                        ) {
                            sendKb()
                            true
                        } else {
                            false
                        }
                    }
                }
                field.addTextChangedListener(
                    object : android.text.TextWatcher {
                        override fun afterTextChanged(
                            s: android.text.Editable?
                        ) {
                            if (!kbSyncing) kbDirty = true
                        }

                        override fun beforeTextChanged(
                            s: CharSequence?, start: Int,
                            count: Int, after: Int
                        ) {
                        }

                        override fun onTextChanged(
                            s: CharSequence?, start: Int,
                            before: Int, count: Int
                        ) {
                        }
                    }
                )
                inputRow.addView(field)
                inputRow.addView(pillButton("Send", primary = true) {
                    sendKb()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(56)
                    ).apply { marginStart = dp(8) }
                })
                area.addView(inputRow)
                sheet.addView(area)
                kbArea = area
                kbField = field
                kbLabel = label

                RemoteTransport.imeListener = listener
                val st = RemoteTransport.imeState
                if (st != null &&
                    System.currentTimeMillis() - st.atMs < 120_000L
                ) {
                    setKbVisible(true)
                }
            }
        }

        // Compact mode (Luis, 2026-12-24): with the phone
        // keyboard up, the pad and the control rows step aside
        // so the whole dialog shows the text area above the
        // keyboard instead of hiding the field behind it.
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams
                .SOFT_INPUT_ADJUST_RESIZE
        )
        val root = sheetRoot
        if (root != null) {
            var compact = false
            val layoutListener =
                android.view.ViewTreeObserver
                    .OnGlobalLayoutListener {
                        val rect = android.graphics.Rect()
                        root.getWindowVisibleDisplayFrame(rect)
                        // The frame is in screen coordinates
                        // and the sheet's window is only as
                        // tall as its content, so measure the
                        // keyboard from the frame's bottom edge
                        // against the real display height. The
                        // first version compared the frame's
                        // height with the root view's height;
                        // that pair stays equal in a
                        // content-sized window, the computed
                        // keyboard height was always zero and
                        // compact never engaged (field test
                        // 2026-12-24).
                        val screenH = root.resources
                            .displayMetrics.heightPixels
                        if (screenH > 0) {
                            val kbH = screenH - rect.bottom
                            val want = kbH > screenH * 0.15
                            if (want != compact) {
                                compact = want
                                for (v in compactViews) {
                                    v.visibility = if (want) {
                                        View.GONE
                                    } else {
                                        View.VISIBLE
                                    }
                                }
                            }
                        }
                    }
            root.viewTreeObserver
                .addOnGlobalLayoutListener(layoutListener)
            layoutCleanup = {
                root.viewTreeObserver
                    .removeOnGlobalLayoutListener(layoutListener)
            }
        }
    }

    private fun tvKeyEvent(code: Int) {
        thread {
            try {
                if (!Connections.tvKey(this, code)) {
                    runOnUiThread {
                        logError("Remote key failed: no TV tier is up.", "tv")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { logError("Remote key failed: ${e.message}", "tv") }
            }
        }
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

    /** The power tile reads as its action (Luis, 2026-12-16):
     * green to turn on, red to turn off, icon and label alike. */
    private fun paintPowerTile() {
        val color = if (tvPowerOn) red else green
        powerTileLabel?.text = if (tvPowerOn) "Turn off" else "Turn on"
        powerTileLabel?.setTextColor(color)
        powerTileIcon?.setColorFilter(color)
    }

    /** Actions follow their devices (Luis, 2026-12-16): no TV,
     *  no power or remote tile; no linked device at all, no Cast
     *  tile either. */
    private fun paintTiles() {
        val tv = Connections.tvIsUp()
        val phone = Connections.phoneIsUp()
        powerTile?.let {
            // The power tile is the wake door: since the
            // Cast doorbell (1.36.30) a wake no longer needs
            // the debug link, only a configured TV. Gating
            // it on tvIsUp() disabled it exactly in deep
            // sleep, the state it exists for (field-found
            // 2026-12-23: TV Paired, tile dimmed, no way to
            // ring).
            val canWake = Connections.tvConfigured(this@MainActivity)
            it.isEnabled = canWake
            it.alpha = if (canWake) 1f else 0.45f
        }
        remoteTile?.let {
            // The remote tile gates like the power tile
            // (2026-12-24): it is the other wake door, since
            // its sheet carries the power button, so it must
            // open for a configured TV even in deep sleep.
            // Its keys then work as soon as any tier is up.
            val canRemote = Connections.tvConfigured(this@MainActivity)
            it.isEnabled = canRemote
            it.alpha = if (canRemote) 1f else 0.45f
        }
        castTile?.let {
            val on = tv || phone
            it.isEnabled = on
            it.alpha = if (on) 1f else 0.45f
        }
    }

    private fun delayedRefresh() {
        // Posted to a real handler: logView is detached since the
        // log left the Status page, and a detached view's posted
        // runnables only run if it ever attaches (Luis's stale
        // states, 2026-12-16).
        npHandler.postDelayed({ refreshStatus() }, 900)
    }

    /**
     * Service start/stop and device links land asynchronously:
     * refresh on a short settle schedule so the hero, the pill,
     * the arcs and the device states land without the user
     * leaving the app (Luis, 2026-12-16).
     */
    private fun refreshSettle() {
        for (d in longArrayOf(250, 700, 1500, 2600)) {
            npHandler.postDelayed({
                refreshStatus()
                refreshActivityCards(force = true)
            }, d)
        }
    }

    // --- actions ---------------------------------------------------------------

    private fun pair(isPhone: Boolean, hostIn: String, port: Int, code: String, onDone: (Boolean) -> Unit) {
        val host = if (isPhone) "127.0.0.1" else hostIn.ifBlank {
            Connections.tvEndpoint(this).substringBefore(":")
        }
        val conn = if (isPhone) Connections.phone else Connections.tv
        log("Pairing ${if (isPhone) "phone" else "TV"} at $host:$port ...", if (isPhone) "phone" else "tv")
        thread {
            try {
                val ok = conn.pair(host, port, code)
                if (ok) logOk("Pair result: $ok", if (isPhone) "phone" else "tv") else logError("Pair result: $ok", if (isPhone) "phone" else "tv")
                runOnUiThread { onDone(ok) }
                if (ok) {
                    Notifier.security(this, "Pairing completed")
                    if (!isPhone) {
                        // The address on the TV's pairing
                        // screen is the TV's real one. If the
                        // saved endpoint still points
                        // elsewhere (the factory default after
                        // a forget, for example), adopt the
                        // host so the connect and the port
                        // heal aim at the right machine.
                        val ep = Connections.tvEndpoint(this)
                        if (ep.substringBefore(":") != host) {
                            Connections.setTvEndpoint(
                                this,
                                host + ":" +
                                    ep.substringAfter(":")
                            )
                        }
                    }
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
                runOnUiThread {
                    refreshStatus()
                    refreshActivityCards(force = true)
                }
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
                runOnUiThread {
                    refreshStatus()
                    refreshActivityCards(force = true)
                }
            } catch (e: Exception) {
                logError("TV test failed: ${e.javaClass.simpleName}: ${e.message}", "tv")
            }
        }
    }

    private fun linkStateLine(
        link: DeviceState.Link, endpoint: String?, model: String?
    ): String {
        val word = DeviceState.linkLabel(link)
        return listOfNotNull(word, endpoint, model)
            .joinToString(" \u00b7 ")
    }

    /** Tap a device header: a tooltip with that device's own recent
     * log lines, in the same terminal tones (Luis, 2026-12-14). */
    /** The per-device log lines, colored like a terminal. */
    private fun deviceLogBody(device: String): TextView {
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
        return body
    }

    /**
     * A device tap opens this sheet (revamp): state line, the
     * device log and every action the row used to carry inline.
     */
    private fun showDeviceSheet(
        title: String, device: String, stateLine: String,
        build: (LinearLayout) -> Unit
    ) {
        bottomSheet(title) { sheet ->
            sheet.addView(deviceDetail().apply {
                text = stateLine
                setPadding(0, dp(4), 0, dp(10))
            })
            val logBody = deviceLogBody(device)
            logBody.setPadding(0, 0, 0, dp(8))
            sheet.addView(logBody)
            build(sheet)
        }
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
