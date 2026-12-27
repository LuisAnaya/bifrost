package mx.xcv.bifrost

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View

/**
 * The revamp backdrop: a near-black base with the bridge trio's
 * glow pooled at the top of the screen (cyan left, violet right,
 * a pink wash between them). Drawn, not translucent: the cards
 * above it are fully opaque.
 */
class BackdropView(context: Context) : View(context) {

    private val basePaint = Paint().apply { color = Color.rgb(11, 14, 19) }
    private var cyanPaint: Paint? = null
    private var violetPaint: Paint? = null
    private var pinkPaint: Paint? = null

    private fun glow(cx: Float, cy: Float, radius: Float, color: Int, alpha: Int): Paint {
        val start = Color.argb(
            alpha, Color.red(color), Color.green(color), Color.blue(color)
        )
        return Paint().apply {
            shader = RadialGradient(
                cx, cy, radius, start, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        cyanPaint = glow(
            wf * 0.10f, -hf * 0.05f, wf * 0.75f, Color.rgb(56, 225, 255), 70
        )
        violetPaint = glow(
            wf * 0.92f, -hf * 0.03f, wf * 0.80f, Color.rgb(157, 107, 255), 80
        )
        pinkPaint = glow(
            wf * 0.55f, -hf * 0.10f, wf * 0.60f, Color.rgb(240, 107, 216), 46
        )
    }

    // Slow aurora drift; runs only while attached.
    private var phase = 0f
    private val drift = android.animation.ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
        duration = 24_000
        repeatCount = android.animation.ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) drift.start()
    }

    override fun onDetachedFromWindow() {
        drift.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, basePaint)
        listOf(pinkPaint, cyanPaint, violetPaint).forEachIndexed { i, p ->
            if (p == null) return@forEachIndexed
            val dx = kotlin.math.sin(phase + i * 2.1f) * w * 0.12f
            val dy = (kotlin.math.cos(phase + i * 2.1f) + 1f) * h * 0.025f
            canvas.save()
            canvas.translate(dx, dy)
            canvas.drawRect(-dx, -dy, w - dx, h - dy, p)
            canvas.restore()
        }
    }
}
