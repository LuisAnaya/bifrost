package mx.xcv.bifrost

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * The bridge mark (revamp hero): three arcs in the icon's colors,
 * cyan for connection, violet for devices, pink for relay, joining
 * two nodes. Drawn, not shipped as an image, so it stays crisp at
 * any density.
 */
class BridgeArcsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val cyan = Color.rgb(56, 225, 255)
    private val violet = Color.rgb(157, 107, 255)
    private val pink = Color.rgb(240, 107, 216)

    private fun arcPaint(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 5f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }

    private fun nodePaint(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Design space: 220 x 96, scaled to the view.
        val sx = width / 220f
        val sy = height / 96f
        fun arc(ctrlY: Float, color: Int) {
            val p = Path()
            p.moveTo(14f * sx, 84f * sy)
            p.quadTo(110f * sx, ctrlY * sy, 206f * sx, 84f * sy)
            canvas.drawPath(p, arcPaint(color))
        }
        arc(-28f, cyan)
        arc(2f, violet)
        arc(30f, pink)
        val r = 7f * sx
        canvas.drawCircle(14f * sx, 84f * sy, r, nodePaint(cyan))
        canvas.drawCircle(206f * sx, 84f * sy, r, nodePaint(violet))
    }
}
