package mx.xcv.bifrost

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import android.widget.FrameLayout
import android.widget.ImageView
import java.lang.ref.WeakReference

/**
 * The floating voice bubble: a draggable mic button shown over other apps
 * (TYPE_APPLICATION_OVERLAY) so the user can dictate an instruction to
 * their agent from anywhere without opening Bifröst. Tap to listen, tap
 * again to stop: the transcription is sent right away, no panel, no
 * review step (review lives in the in-app composer). While listening, a
 * glowing aura wraps the screen edges and reacts to the voice level.
 * Dragging moves the bubble; on release it snaps to the nearest screen
 * edge, keeping its height. Interactions carry light haptic feedback.
 * Hosted by BridgeService (already a foreground service); without the
 * service running there is no bubble.
 */
object VoiceBubble {

    private const val PREFS = "bubble"

    // Palette mirrors MainActivity's, with a slightly lifted bubble fill
    // and stroke so the bubble reads as a premium floating surface.
    private val bubbleFill = Color.rgb(32, 42, 58)
    private val bubbleStroke = Color.rgb(74, 94, 122)
    private val textPrimary = Color.rgb(234, 242, 250)
    private val green = Color.rgb(61, 220, 151)
    private val red = Color.rgb(255, 107, 122)
    private val recordingFill = Color.rgb(88, 48, 140)

    private var hostRef: WeakReference<Context>? = null
    private var wm: WindowManager? = null
    private var container: FrameLayout? = null
    private var containerParams: WindowManager.LayoutParams? = null
    private var bubbleIcon: ImageView? = null
    private var ringView: View? = null
    private var snapAnimator: ValueAnimator? = null
    private var auraView: AuraView? = null
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var retried = false
    private var bubbleKinds: List<RecognizerFactory.Kind> = emptyList()
    private var bubbleKindIndex = 0
    private var bubbleLangDropped = false
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", false)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", on).apply()
    }

    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Called by BridgeService when the full service is up. */
    fun hostReady(service: Context) {
        hostRef = WeakReference(service)
        sync()
    }

    /** Called by BridgeService as it goes away. */
    fun hostGone() {
        detach()
        hostRef = null
    }

    /** Attaches or detaches to match the setting and the permission. */
    fun sync() {
        val host = hostRef?.get() ?: return
        if (isEnabled(host) && canDraw(host)) attach(host) else detach()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun vibrate(host: Context, ms: Long) {
        try {
            val vib = host.getSystemService(Vibrator::class.java) ?: return
            vib.vibrate(VibrationEffect.createOneShot(ms, 90))
        } catch (e: Exception) {
            // No vibrator or permission: haptics are decoration only.
        }
    }

    private fun vibratePattern(host: Context, timings: LongArray) {
        try {
            val vib = host.getSystemService(Vibrator::class.java) ?: return
            vib.vibrate(VibrationEffect.createWaveform(timings, -1))
        } catch (e: Exception) {
            // Decoration only.
        }
    }

    private fun attach(host: Context) {
        if (container != null) return
        val manager = host.getSystemService(WindowManager::class.java) ?: return
        wm = manager
        val prefs = host.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val size = dp(host, 76)
        val bubbleSize = dp(host, 56)

        val root = FrameLayout(host)
        val ring = LavaView(host).apply {
            val ringSize = dp(host, 66)
            layoutParams = FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER)
            alpha = 0f
        }
        ringView = ring
        root.addView(ring)
        val bubble = FrameLayout(host).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bubbleFill)
                setStroke(dp(host, 1), bubbleStroke)
            }
            elevation = dp(host, 6).toFloat()
            layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize, Gravity.CENTER)
        }
        val icon = ImageView(host).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(textPrimary)
            setPadding(dp(host, 15), dp(host, 15), dp(host, 15), dp(host, 15))
            layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize, Gravity.CENTER)
        }
        bubbleIcon = icon
        bubble.addView(icon)
        root.addView(bubble)

        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("pos_x", 0)
            y = prefs.getInt("pos_y", dp(host, 300))
        }
        containerParams = params

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(host, 8)) {
                        if (!moved) vibrate(host, 10)
                        moved = true
                    }
                    params.x = startX + dx
                    params.y = startY + dy
                    try {
                        manager.updateViewLayout(root, params)
                    } catch (e: Exception) {
                        // Window went away mid-drag.
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        snapToEdge(host, root, params)
                    } else {
                        onBubbleTap(host)
                    }
                    true
                }
                else -> false
            }
        }
        root.setOnLongClickListener {
            openApp(host)
            true
        }
        try {
            manager.addView(root, params)
            container = root
            snapToEdge(host, root, params, instant = prefs.getBoolean("snapped", false))
        } catch (e: Exception) {
            // Permission revoked between the check and the attach.
        }
    }

    private fun detach() {
        stopRecognizer()
        hideAura()
        val root = container ?: return
        try {
            wm?.removeView(root)
        } catch (e: Exception) {
            // Already gone.
        }
        container = null
        bubbleIcon = null
        (ringView as? LavaView)?.stopLava()
        ringView = null
        containerParams = null
    }

    /** Glides the bubble to the nearest left/right edge, keeping its Y. */
    private fun snapToEdge(
        host: Context,
        root: View,
        params: WindowManager.LayoutParams,
        instant: Boolean = false
    ) {
        val manager = wm ?: return
        val screenW = host.resources.displayMetrics.widthPixels
        val screenH = host.resources.displayMetrics.heightPixels
        val size = dp(host, 76)
        val maxX = screenW - size
        val maxY = screenH - size - dp(host, 24)
        val targetX = if (params.x + size / 2 < screenW / 2) 0 else maxX
        val clampedY = params.y.coerceIn(0, maxY)
        val prefs = host.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun persist() {
            prefs.edit()
                .putInt("pos_x", targetX)
                .putInt("pos_y", clampedY)
                .putBoolean("snapped", true)
                .apply()
        }
        if (instant) {
            params.x = targetX
            params.y = clampedY
            try {
                manager.updateViewLayout(root, params)
            } catch (e: Exception) {
                // Window went away.
            }
            persist()
            return
        }
        val fromX = params.x
        val fromY = params.y
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                params.x = (fromX + (targetX - fromX) * t).toInt()
                params.y = (fromY + (clampedY - fromY) * t).toInt()
                try {
                    manager.updateViewLayout(root, params)
                } catch (e: Exception) {
                    // Window went away mid-animation.
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    persist()
                    vibrate(host, 12)
                }
            })
            start()
        }
    }

    private fun openApp(host: Context) {
        val intent = Intent(host, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            host.startActivity(intent)
        } catch (e: Exception) {
            // Nothing sensible to fall back to.
        }
    }

    private fun blockedReason(host: Context): String? {
        if (!Inbox.masterOn(host)) return "paused"
        if (!Connections.relayEnabled(host) || Connections.relayUrl(host).isBlank()) {
            return "relay"
        }
        if (!RelayCrypto.hasKey(host)) return "key"
        return null
    }

    private fun onBubbleTap(host: Context) {
        if (listening) {
            vibrate(host, 12)
            try {
                recognizer?.stopListening()
            } catch (e: Exception) {
                // Already stopped; onResults/onError still resolves the UI.
            }
            return
        }
        if (blockedReason(host) != null) {
            vibratePattern(host, longArrayOf(0, 40, 60, 40))
            openApp(host)
            return
        }
        val granted = host.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted || !SpeechRecognizer.isRecognitionAvailable(host)) {
            vibratePattern(host, longArrayOf(0, 40, 60, 40))
            openApp(host)
            return
        }
        vibrate(host, 15)
        retried = false
        startSession(host)
    }

    private fun startSession(host: Context) {
        listening = true
        showListeningUi(host)
        stopRecognizerOnly()
        if (bubbleKinds.isEmpty()) {
            bubbleKinds = RecognizerFactory.availableKinds(host)
        }
        recognizer = RecognizerFactory.create(host, bubbleKinds[bubbleKindIndex]).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val wasListening = listening
                    listening = false
                    hideListeningUi(host)
                    val best = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!wasListening) return
                    if (!best.isNullOrBlank()) {
                        sendNow(host, best.trim())
                    } else {
                        flashError(host)
                    }
                }

                override fun onPartialResults(partial: Bundle?) {}

                override fun onError(error: Int) {
                    if (!listening) return
                    // Language rejected by this service: drop the
                    // explicit language, then step down to the next
                    // service, before giving up.
                    if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) &&
                        bubbleStepDown(host)
                    ) {
                        stopRecognizerOnly()
                        mainHandler.postDelayed({
                            if (listening) startSession(host)
                        }, 500)
                        return
                    }
                    // Transient failures (busy, too many requests, an
                    // instant no-match from a service hiccup) are usually
                    // a previous session still tearing down: retry once.
                    if ((error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == 10 || error == 11) &&
                        !retried
                    ) {
                        retried = true
                        stopRecognizerOnly()
                        mainHandler.postDelayed({
                            if (listening) startSession(host)
                        }, 700)
                        return
                    }
                    listening = false
                    hideListeningUi(host)
                    flashError(host)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    auraView?.level = level
                }

                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(recognizerIntent(host))
        }
    }

    /** Language-rejection fallback: drop the language, then the service. */
    private fun bubbleStepDown(host: Context): Boolean {
        if (!bubbleLangDropped && Inbox.speechLang(host) != "system") {
            bubbleLangDropped = true
            return true
        }
        if (bubbleKindIndex + 1 < bubbleKinds.size) {
            bubbleKindIndex++
            bubbleLangDropped = false
            return true
        }
        return false
    }

    private fun recognizerIntent(host: Context): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            val lang = Inbox.speechLang(host)
            if (lang != "system" && !bubbleLangDropped) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            }
        }

    private fun sendNow(host: Context, text: String) {
        Inbox.send(host, text) { ok, _ ->
            mainHandler.post {
                if (ok) {
                    vibratePattern(host, longArrayOf(0, 18, 70, 18))
                    flashSent(host)
                } else {
                    flashError(host)
                }
            }
        }
    }

    // --- listening visuals --------------------------------------------------

    /** Full-screen glowing border shown while listening. */
    /**
     * The listening orb: a lava-lamp sphere in the spirit of the
     * Uiverse "AI loader" by andrew-manzyk that Luis picked. Soft
     * radial-gradient blobs drift and rise on an offscreen bitmap;
     * the bitmap's alpha is contrast-thresholded (the classic gooey
     * trick) and masks a cyan-to-violet gradient, so the blobs merge
     * like liquid inside the glass. Animates only while listening.
     */
    private class LavaView(context: Context) : View(context) {

        private var animator: ValueAnimator? = null
        private var phase = 0f
        private var gooBitmap: Bitmap? = null
        private var gooCanvas: Canvas? = null

        private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val gooPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        1f, 0f, 0f, 0f, 0f,
                        0f, 1f, 0f, 0f, 0f,
                        0f, 0f, 1f, 0f, 0f,
                        0f, 0f, 0f, 22f, -1900f
                    )
                )
            )
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(70, 255, 255, 255)
        }
        private val clipPath = Path()

        fun startLava() {
            if (animator != null) return
            animator = ValueAnimator.ofFloat(0f, 60f).apply {
                duration = 60_000
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopLava() {
            animator?.cancel()
            animator = null
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            gooBitmap?.recycle()
            gooBitmap = if (w > 0 && h > 0) {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } else {
                null
            }
            gooCanvas = gooBitmap?.let { Canvas(it) }
        }

        private fun blob(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
            if (r <= 0f || alpha <= 0) return
            blobPaint.shader = RadialGradient(
                cx, cy, r,
                Color.argb(alpha, 255, 255, 255),
                Color.argb(0, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, blobPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = gooBitmap ?: return
            val gc = gooCanvas ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val radius = min(w, h) / 2f
            val t = phase

            bmp.eraseColor(Color.TRANSPARENT)
            // Core: always present and gently breathing, so the liquid
            // never fully leaves the center.
            blob(gc, cx, cy, radius * 0.66f * (1f + 0.07f * sin(t * 1.3f)), 255)
            // Orbiters drifting at different speeds and directions.
            blob(
                gc,
                cx + radius * 0.38f * cos(t * 0.9f),
                cy + radius * 0.30f * sin(t * 0.9f),
                radius * 0.56f, 255
            )
            blob(
                gc,
                cx + radius * 0.34f * cos(-t * 0.7f + 2.1f),
                cy + radius * 0.36f * sin(-t * 0.7f + 2.1f),
                radius * 0.50f, 255
            )
            blob(
                gc,
                cx + radius * 0.42f * cos(t * 0.55f + 4.2f),
                cy + radius * 0.28f * sin(t * 0.55f + 4.2f),
                radius * 0.44f, 255
            )
            // Riser: a blob that climbs and fades, lava-style.
            val frac = (t * 0.09f + 0.2f) % 1f
            val riseAlpha = (sin(frac * Math.PI.toFloat()) * 255).toInt().coerceIn(0, 255)
            blob(
                gc,
                cx + radius * 0.22f * sin(t * 0.8f),
                cy + radius * (0.72f - 1.44f * frac),
                radius * 0.40f, riseAlpha
            )

            canvas.save()
            clipPath.reset()
            clipPath.addCircle(cx, cy, radius, Path.Direction.CW)
            canvas.clipPath(clipPath)
            // Glass body behind the liquid.
            fillPaint.shader = null
            fillPaint.color = Color.rgb(38, 24, 66)
            canvas.drawCircle(cx, cy, radius, fillPaint)
            // The liquid: a vertical gradient masked by the goo.
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(
                    Color.rgb(56, 225, 255),
                    Color.rgb(124, 77, 255),
                    Color.rgb(88, 48, 140)
                ),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.shader = null
            canvas.drawBitmap(bmp, 0f, 0f, gooPaint)
            // Center scrim so the stop glyph stays readable.
            fillPaint.shader = RadialGradient(
                cx, cy, radius * 0.62f,
                Color.argb(88, 10, 8, 24),
                Color.argb(0, 10, 8, 24),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius, fillPaint)
            fillPaint.shader = null
            canvas.restore()
            // Rim light.
            val density = resources.displayMetrics.density
            rimPaint.strokeWidth = 1.2f * density
            canvas.drawCircle(cx, cy, radius - rimPaint.strokeWidth / 2f, rimPaint)
        }
    }

    private class AuraView(context: Context) : View(context) {
        var phase: Float = 0f
        var level: Float = 0f
        private val rect = RectF()
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val density = resources.displayMetrics.density
            val inset = 5f * density
            rect.set(inset, inset, width - inset, height - inset)
            val colors = intArrayOf(
                Color.rgb(56, 225, 255),
                Color.rgb(141, 92, 255),
                Color.rgb(255, 92, 180),
                Color.rgb(56, 225, 255)
            )
            // Rotate the color order with the phase so the gradient
            // appears to travel around the border.
            val rotated = IntArray(colors.size) { i ->
                colors[(i + (phase * (colors.size - 1)).toInt()) % (colors.size - 1)]
            }
            val shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                rotated, null, Shader.TileMode.CLAMP
            )
            val radius = 26f * density
            glowPaint.shader = shader
            glowPaint.strokeWidth = 16f * density
            glowPaint.alpha = (36 + 70 * level).toInt().coerceIn(0, 130)
            glowPaint.setShadowLayer(18f * density, 0f, 0f, Color.rgb(120, 120, 255))
            canvas.drawRoundRect(rect, radius, radius, glowPaint)
            corePaint.shader = shader
            corePaint.strokeWidth = 3.2f * density
            corePaint.alpha = (150 + 105 * level).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, radius, radius, corePaint)
        }
    }

    private var auraAnimator: ValueAnimator? = null

    private fun showAura(host: Context) {
        if (auraView != null) return
        val manager = wm ?: return
        val view = AuraView(host)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        try {
            manager.addView(view, params)
            auraView = view
        } catch (e: Exception) {
            return
        }
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(180).start()
        auraAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2600
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val v = auraView ?: return@addUpdateListener
                v.phase = anim.animatedValue as Float
                v.invalidate()
            }
            start()
        }
    }

    private fun hideAura() {
        auraAnimator?.cancel()
        auraAnimator = null
        val view = auraView ?: return
        auraView = null
        view.animate().alpha(0f).setDuration(150).withEndAction {
            try {
                wm?.removeView(view)
            } catch (e: Exception) {
                // Already gone.
            }
        }.start()
    }

    private fun showListeningUi(host: Context) {
        bubbleIcon?.setImageResource(R.drawable.ic_stop)
        bubbleIcon?.setPadding(dp(host, 19), dp(host, 19), dp(host, 19), dp(host, 19))
        val bubble = (container?.getChildAt(1) as? FrameLayout)
        bubble?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
        }
        val ring = ringView ?: return
        ring.alpha = 1f
        (ring as? LavaView)?.startLava()
        showAura(host)
    }

    private fun hideListeningUi(host: Context) {
        (ringView as? LavaView)?.stopLava()
        ringView?.alpha = 0f
        bubbleIcon?.setImageResource(R.drawable.ic_mic)
        bubbleIcon?.setPadding(dp(host, 15), dp(host, 15), dp(host, 15), dp(host, 15))
        bubbleIcon?.setColorFilter(textPrimary)
        val bubble = (container?.getChildAt(1) as? FrameLayout)
        bubble?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bubbleFill)
            setStroke(dp(host, 1), bubbleStroke)
        }
        hideAura()
    }

    private fun flashSent(host: Context) {
        val icon = bubbleIcon ?: return
        icon.setImageResource(R.drawable.ic_check)
        icon.setColorFilter(green)
        mainHandler.postDelayed({
            bubbleIcon?.setImageResource(R.drawable.ic_mic)
            bubbleIcon?.setColorFilter(textPrimary)
        }, 1400)
    }

    private fun flashError(host: Context) {
        vibratePattern(host, longArrayOf(0, 45, 60, 45))
        val bubble = (container?.getChildAt(1) as? FrameLayout) ?: return
        bubble.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(120, 36, 48))
            setStroke(dp(host, 1), red)
        }
        mainHandler.postDelayed({
            if (!listening) hideListeningUi(host)
        }, 900)
    }

    private fun stopRecognizerOnly() {
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
            // Already gone.
        }
        recognizer = null
    }

    private fun stopRecognizer() {
        stopRecognizerOnly()
        listening = false
    }
}
