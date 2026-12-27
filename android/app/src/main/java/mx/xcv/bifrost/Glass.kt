package mx.xcv.bifrost

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Build
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*

/** Screen content, recorded into a RenderNode so the bar above can blur it. */
class BlurSource(context: Context, private val base: Int) : FrameLayout(context) {
    val node = if (Build.VERSION.SDK_INT >= 31) RenderNode("source") else null
    var overlay: View? = null

    override fun dispatchDraw(canvas: Canvas) {
        val n = node
        if (n == null || !canvas.isHardwareAccelerated) return super.dispatchDraw(canvas)
        n.setPosition(0, 0, width, height)
        val rc = n.beginRecording()
        try {
            rc.drawColor(base)
            super.dispatchDraw(rc)
        } finally {
            n.endRecording()
        }
        canvas.drawRenderNode(n)
    }

    // Whatever changes underneath (scroll, swipe, text) refreshes the glass.
    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        overlay?.invalidate()
    }
}

/** Floating bar that frosts what passes under it (Android 12+, near-solid below). */
class GlassBar(context: Context, private val source: BlurSource) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val corner = 35 * density
    private val blur = if (Build.VERSION.SDK_INT >= 31) RenderNode("glass").apply {
        setRenderEffect(RenderEffect.createBlurEffect(24 * density, 24 * density, Shader.TileMode.CLAMP))
    } else null
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()

    init {
        setWillNotDraw(false)
        source.overlay = this
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, corner)
        }
        elevation = 10 * density
    }

    override fun onDraw(canvas: Canvas) {
        shape.rewind()
        shape.addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, Path.Direction.CW)
        val src = source.node
        val b = blur
        var frosted = false
        if (b != null && src != null && canvas.isHardwareAccelerated && src.hasDisplayList()) {
            b.setPosition(0, 0, width, height)
            val rc = b.beginRecording()
            rc.translate(source.x - x, source.y - y)
            rc.drawRenderNode(src)
            b.endRecording()
            canvas.save()
            canvas.clipPath(shape)
            canvas.drawRenderNode(b)
            canvas.restore()
            frosted = true
        }
        tint.color = if (frosted) 0xA61C2330.toInt() else 0xF51C2330.toInt()
        canvas.drawPath(shape, tint)
    }
}

/** Lets elevation shadows spill past wrapping rows instead of being cut. */
fun ViewGroup.unclip() {
    if (this is ScrollView || this is HorizontalScrollView) return
    clipChildren = false
    clipToPadding = false
    for (i in 0 until childCount) (getChildAt(i) as? ViewGroup)?.unclip()
}

/** Sinks on touch and springs back. Never consumes, so clicks and scrolling still work. */
fun View.pressable() = setOnTouchListener { v, e ->
    when (e.actionMasked) {
        MotionEvent.ACTION_DOWN ->
            v.animate().translationZ(-v.elevation * 0.7f).scaleX(0.95f).scaleY(0.95f).setStartDelay(0).setDuration(90).setInterpolator(DecelerateInterpolator()).start()
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
            v.animate().translationZ(0f).scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(260).setInterpolator(OvershootInterpolator(2.5f)).start()
    }
    false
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
