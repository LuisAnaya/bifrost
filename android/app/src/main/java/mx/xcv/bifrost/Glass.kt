package mx.xcv.bifrost

import android.animation.ValueAnimator
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/** Translucent panel with a lit gradient edge over the aurora backdrop. */
class GlassDrawable(
    private val radius: Float,
    private val density: Float,
    private val fill: IntArray = intArrayOf(0xCC1D2638.toInt(), 0xB3121826.toInt()),
    private val edge: IntArray = intArrayOf(0x8038E1FF.toInt(), 0x1FFFFFFF, 0x669D6BFF)
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val rect = RectF()

    override fun onBoundsChange(b: Rect) {
        rect.set(b)
        rect.inset(density / 2, density / 2)
        fillPaint.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, fill, null, Shader.TileMode.CLAMP)
        edgePaint.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom, edge, null, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        c.drawRoundRect(rect, radius, radius, fillPaint)
        c.drawRoundRect(rect, radius, radius, edgePaint)
    }

    override fun getOutline(o: Outline) = o.setRoundRect(bounds, radius)
    override fun setAlpha(a: Int) { fillPaint.alpha = a; edgePaint.alpha = a }
    override fun setColorFilter(f: ColorFilter?) { fillPaint.colorFilter = f }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Sinks on touch and springs back. Never consumes, so clicks and scrolling still work. */
fun View.pressable() = setOnTouchListener { v, e ->
    when (e.actionMasked) {
        MotionEvent.ACTION_DOWN ->
            v.animate().scaleX(0.95f).scaleY(0.95f).setStartDelay(0).setDuration(90).setInterpolator(DecelerateInterpolator()).start()
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
            v.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(260).setInterpolator(OvershootInterpolator(2.5f)).start()
    }
    false
}

/** Colored halo under an opaque view (API 28+). */
fun View.glow(color: Int, dp: Float) {
    elevation = dp * resources.displayMetrics.density
    if (Build.VERSION.SDK_INT >= 28) {
        outlineAmbientShadowColor = color
        outlineSpotShadowColor = color
    }
}

/** One short cascade when a tab is entered. Skipped if system animations are off. */
fun ViewGroup.cascadeIn() {
    if (!ValueAnimator.areAnimatorsEnabled()) return
    val rise = 14 * resources.displayMetrics.density
    for (i in 0 until childCount) getChildAt(i).apply {
        animate().cancel()
        alpha = 0f
        translationY = rise
        animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(minOf(i, 7) * 35L).setDuration(280)
            .setInterpolator(DecelerateInterpolator()).start()
    }
}
