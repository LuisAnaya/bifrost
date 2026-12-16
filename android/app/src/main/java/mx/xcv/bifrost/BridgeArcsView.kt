package mx.xcv.bifrost

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * The bridge mark (revamp hero): three arcs in the icon's colors,
 * cyan for connection, violet for devices, pink for relay, joining
 * two nodes. Drawn, not shipped as an image, so it stays crisp at
 * any density.
 *
 * The mark shows the bridge state (Luis, 2026-12-16): stopped is
 * gray and still; running with nothing linked breathes slowly;
 * running with a device linked sends a light pulse along each arc,
 * staggered, node to node. The loop only runs while the mark is
 * actually on screen.
 */
class BridgeArcsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val cyan = Color.rgb(56, 225, 255)
    private val violet = Color.rgb(157, 107, 255)
    private val pink = Color.rgb(240, 107, 216)
    private val gray = Color.rgb(110, 124, 142)

    /** 0 stopped, 1 running idle, 2 running with a device linked. */
    private var mode = 0
    private var shown = true
    private val handler = Handler(Looper.getMainLooper())
    private var animating = false
    private val tick = object : Runnable {
        override fun run() {
            if (!animating) return
            invalidate()
            handler.postDelayed(this, 16)
        }
    }

    fun setMode(value: Int) {
        if (mode == value) return
        mode = value
        syncAnimation()
        invalidate()
    }

    private fun syncAnimation() {
        val should = mode != 0 && isAttachedToWindow && shown
        if (should && !animating) {
            animating = true
            handler.post(tick)
        } else if (!should) {
            animating = false
            handler.removeCallbacks(tick)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        animating = false
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, vis: Int) {
        super.onVisibilityChanged(changedView, vis)
        shown = vis == View.VISIBLE
        syncAnimation()
    }

    private fun arcPaint(color: Int, alpha: Int, width: Float): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.alpha = alpha
            style = Paint.Style.STROKE
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
        }

    private fun fillPaint(color: Int, alpha: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.alpha = alpha
            style = Paint.Style.FILL
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Design space: 220 x 96, scaled to the view.
        val sx = width / 220f
        val sy = height / 96f
        val density = resources.displayMetrics.density
        val now = SystemClock.uptimeMillis()
        val ctrls = floatArrayOf(-28f, 2f, 30f)
        val colors = intArrayOf(cyan, violet, pink)

        fun qpoint(ctrlY: Float, t: Float): Pair<Float, Float> {
            val u = 1f - t
            val x = u * u * 14f + 2f * u * t * 110f + t * t * 206f
            val y = u * u * 84f + 2f * u * t * ctrlY + t * t * 84f
            return Pair(x * sx, y * sy)
        }
        fun arcPath(ctrlY: Float): Path {
            val p = Path()
            val (x0, y0) = qpoint(ctrlY, 0f)
            p.moveTo(x0, y0)
            p.quadTo(110f * sx, ctrlY * sy, 206f * sx, 84f * sy)
            return p
        }
        fun nodes(alpha: Int) {
            val r = 7f * sx
            canvas.drawCircle(14f * sx, 84f * sy, r, fillPaint(cyan, alpha))
            canvas.drawCircle(206f * sx, 84f * sy, r, fillPaint(violet, alpha))
        }

        when (mode) {
            0 -> {
                for (i in 0..2) {
                    canvas.drawPath(
                        arcPath(ctrls[i]),
                        arcPaint(gray, 90, 5f * density)
                    )
                }
                val r = 7f * sx
                canvas.drawCircle(14f * sx, 84f * sy, r, fillPaint(gray, 90))
                canvas.drawCircle(206f * sx, 84f * sy, r, fillPaint(gray, 90))
            }
            1 -> {
                val breathe = 95 + (25 * sin(
                    now * 2.0 * PI / 3200.0
                )).toInt()
                for (i in 0..2) {
                    canvas.drawPath(
                        arcPath(ctrls[i]),
                        arcPaint(colors[i], breathe, 5f * density)
                    )
                }
                nodes(170)
            }
            else -> {
                for (i in 0..2) {
                    canvas.drawPath(
                        arcPath(ctrls[i]),
                        arcPaint(colors[i], 110, 5f * density)
                    )
                }
                // One pulse per arc, staggered, node to node.
                val offsets = floatArrayOf(0f, 0.33f, 0.66f)
                for (i in 0..2) {
                    val tc = ((now % 2400) / 2400f + offsets[i]) % 1f
                    val seg = Path()
                    val steps = 10
                    for (s in 0..steps) {
                        val tt = (tc - 0.10f + 0.20f * s / steps)
                            .coerceIn(0f, 1f)
                        val (x, y) = qpoint(ctrls[i], tt)
                        if (s == 0) seg.moveTo(x, y) else seg.lineTo(x, y)
                    }
                    canvas.drawPath(
                        seg, arcPaint(colors[i], 255, 7.5f * density)
                    )
                    val (hx, hy) = qpoint(ctrls[i], tc)
                    canvas.drawCircle(
                        hx, hy, 6f * sx, fillPaint(colors[i], 80)
                    )
                    canvas.drawCircle(
                        hx, hy, 2.8f * sx, fillPaint(Color.WHITE, 235)
                    )
                }
                nodes(255)
            }
        }
    }
}
