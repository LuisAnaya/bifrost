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
            wf * 0.10f, -hf * 0.05f, wf * 0.75f, Color.rgb(56, 225, 255), 40
        )
        violetPaint = glow(
            wf * 0.92f, -hf * 0.03f, wf * 0.80f, Color.rgb(157, 107, 255), 46
        )
        pinkPaint = glow(
            wf * 0.55f, -hf * 0.10f, wf * 0.60f, Color.rgb(240, 107, 216), 24
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), basePaint)
        pinkPaint?.let { canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        cyanPaint?.let { canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
        violetPaint?.let { canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), it) }
    }
}
