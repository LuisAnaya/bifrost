package mx.xcv.bifrost

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.max
import kotlin.math.min
import kotlin.math.ceil
import kotlin.math.floor

class FlowChartView(context: Context) : View(context) {
    data class Node(val id: String, val column: Int, val title: String, val detail: String, val dotColor: Int)
    data class Link(val fromId: String, val toId: String, val active: Boolean)

    private val density = resources.displayMetrics.density
    private val nodeW = 128f * density
    private val nodeH = 52f * density
    private val pitchX = 184f * density
    private val pitchY = 68f * density
    private var nodes: List<Node> = emptyList()
    private var links: List<Link> = emptyList()
    private var contentW = 864f * density
    private var contentH = 52f * density
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var initialized = false
    private var userInteracted = false
    private var shown = true
    private var animating = false
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!animating) return
            invalidate()
            handler.postDelayed(this, 16)
        }
    }
    private var scalingTouch = false
    private var selectedNodeId: String? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scalingTouch = true
            selectedNodeId = null
            invalidate()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val old = scale
            scale = (scale * detector.scaleFactor).coerceIn(0.5f, 1.5f)
            userInteracted = true
            val factor = scale / old
            offsetX = detector.focusX - (detector.focusX - offsetX) * factor
            offsetY = detector.focusY - (detector.focusY - offsetY) * factor
            clampOffsets()
            invalidate()
            return true
        }
    })
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            resetView()
            return true
        }
    })
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var recenterDown = false
    private var touchMoved = false
    private val recenterRadius get() = 18f * density
    private val recenterMargin get() = 12f * density
    private val recenterCenterX get() = width - recenterMargin - recenterRadius
    private val recenterCenterY get() = height - recenterMargin - recenterRadius

    private fun inRecenterButton(x: Float, y: Float): Boolean =
        x >= recenterCenterX - recenterRadius && x <= recenterCenterX + recenterRadius &&
            y >= recenterCenterY - recenterRadius && y <= recenterCenterY + recenterRadius

    private fun resetView() {
        scale = 1f
        initializeOffsets()
        invalidate()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(42, 52, 68)
        alpha = 160
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(234, 242, 250); textSize = 13f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(147, 164, 184); textSize = 11f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
    }

    fun setModel(nodes: List<Node>, links: List<Link>) {
        this.nodes = nodes.toList()
        this.links = links.toList()
        selectedNodeId = null
        val counts = IntArray(5)
        this.nodes.forEach { if (it.column in 0..4) counts[it.column]++ }
        val rows = max(1, counts.maxOrNull() ?: 1)
        contentW = 4f * pitchX + nodeW
        contentH = (rows - 1) * pitchY + nodeH
        if (!userInteracted && width > 0 && height > 0) initializeOffsets()
        syncAnimation()
        invalidate()
    }

    private fun syncAnimation() {
        val should = links.any { it.active } && isAttachedToWindow && shown
        if (should && !animating) { animating = true; handler.post(tick) }
        else if (!should) { animating = false; handler.removeCallbacks(tick) }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); syncAnimation() }
    override fun onDetachedFromWindow() { animating = false; handler.removeCallbacks(tick); super.onDetachedFromWindow() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility); shown = visibility == VISIBLE; syncAnimation()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = (320f * density).toInt()
        val h = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> min(desiredH, MeasureSpec.getSize(heightMeasureSpec))
            else -> desiredH
        }
        setMeasuredDimension(w, h)
    }

    private fun initializeOffsets() {
        if (width <= 0 || height <= 0) return
        offsetX = if (contentW * scale <= width) (width - contentW * scale) / 2f else 8f * density
        offsetY = if (contentH * scale <= height) (height - contentH * scale) / 2f else 8f * density
        clampOffsets(); initialized = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) initializeOffsets()
    }

    private fun clampOffsets() {
        val keep = 40f * density
        val scaledW = contentW * scale
        val scaledH = contentH * scale
        offsetX = offsetX.coerceIn(keep - scaledW, width - keep)
        offsetY = offsetY.coerceIn(keep - scaledH, height - keep)
    }

    private fun nodeBounds(node: Node, index: Int, maxRows: Int): android.graphics.RectF {
        val colCount = nodes.count { it.column == node.column }
        val colTop = (contentH - ((colCount - 1).coerceAtLeast(0) * pitchY + nodeH)) / 2f
        val row = nodes.take(index).count { it.column == node.column }
        return android.graphics.RectF(node.column * pitchX, colTop + row * pitchY,
            node.column * pitchX + nodeW, colTop + row * pitchY + nodeH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initialized) initializeOffsets()
        val contentLeft = offsetX
        val contentTop = offsetY
        val contentRight = offsetX + contentW * scale
        val contentBottom = offsetY + contentH * scale
        if (contentRight <= 0f || contentBottom <= 0f || contentLeft >= width || contentTop >= height) {
            initializeOffsets()
        }
        canvas.save(); canvas.translate(offsetX, offsetY); canvas.scale(scale, scale)
        val visibleLeft = (0f - offsetX) / scale
        val visibleTop = (0f - offsetY) / scale
        val visibleRight = (width.toFloat() - offsetX) / scale
        val visibleBottom = (height.toFloat() - offsetY) / scale
        val spacing = 24f * density
        val firstGridX = ceil(visibleLeft / spacing).toInt()
        val lastGridX = floor(visibleRight / spacing).toInt()
        val firstGridY = ceil(visibleTop / spacing).toInt()
        val lastGridY = floor(visibleBottom / spacing).toInt()
        for (gx in firstGridX..lastGridX) {
            val x = gx * spacing
            for (gy in firstGridY..lastGridY) {
                canvas.drawCircle(x, gy * spacing, 1.2f * density, gridPaint)
            }
        }
        val bounds = nodes.mapIndexed { i, n -> n.id to nodeBounds(n, i, 0) }.toMap()
        val now = SystemClock.uptimeMillis()
        links.forEachIndexed { index, link ->
            val a = bounds[link.fromId] ?: return@forEachIndexed
            val b = bounds[link.toId] ?: return@forEachIndexed
            val x0 = a.right; val y0 = a.centerY(); val x1 = b.left; val y1 = b.centerY()
            val dx = (x1 - x0) / 2f
            val path = Path().apply { moveTo(x0, y0); cubicTo(x0 + dx, y0, x1 - dx, y1, x1, y1) }
            stroke.color = Color.rgb(42, 52, 68); stroke.alpha = if (link.active) 180 else 255
            stroke.strokeWidth = 1.5f * density; stroke.pathEffect = null
            canvas.drawPath(path, stroke)
            if (link.active) {
                val phase = ((now % 2400L) / 2400f + index * 0.33f) % 1f
                val segment = Path()
                for (s in 0..12) {
                    val t = (phase - 0.09f + 0.18f * s / 12f).coerceIn(0f, 1f)
                    val u = 1f - t
                    val x = u*u*u*x0 + 3*u*u*t*(x0+dx) + 3*u*t*t*(x1-dx) + t*t*t*x1
                    val y = u*u*u*y0 + 3*u*u*t*y0 + 3*u*t*t*y1 + t*t*t*y1
                    if (s == 0) segment.moveTo(x, y) else segment.lineTo(x, y)
                }
                stroke.color = Color.rgb(56, 225, 255); stroke.alpha = 210; stroke.strokeWidth = 5f * density
                canvas.drawPath(segment, stroke)
                val t = phase; val u = 1f - t
                val x = u*u*u*x0 + 3*u*u*t*(x0+dx) + 3*u*t*t*(x1-dx) + t*t*t*x1
                val y = u*u*u*y0 + 3*u*u*t*y0 + 3*u*t*t*y1 + t*t*t*y1
                fill.color = Color.rgb(56, 225, 255); fill.alpha = 80; canvas.drawCircle(x, y, 6f*density, fill)
                fill.color = Color.WHITE; fill.alpha = 235; canvas.drawCircle(x, y, 2.8f*density, fill)
            }
        }
        nodes.forEachIndexed { i, node ->
            val r = nodeBounds(node, i, 0)
            fill.color = Color.rgb(22, 28, 38); fill.alpha = 255; canvas.drawRoundRect(r, 14f*density, 14f*density, fill)
            stroke.color = Color.rgb(42, 52, 68); stroke.alpha = if (node.id == "cmd_idle") 130 else 255
            stroke.strokeWidth = density; stroke.pathEffect = if (node.id == "cmd_idle") android.graphics.DashPathEffect(floatArrayOf(5f*density, 4f*density), 0f) else null
            canvas.drawRoundRect(r, 14f*density, 14f*density, stroke); stroke.pathEffect = null
            fill.color = node.dotColor; fill.alpha = 255; canvas.drawCircle(r.left + 13f*density, r.centerY(), 4f*density, fill)
            val left = r.left + 24f*density
            drawEllipsized(canvas, node.title, left, r.top + 22f*density, nodeW - 30f*density, titlePaint)
            drawEllipsized(canvas, node.detail, left, r.top + 39f*density, nodeW - 30f*density, detailPaint)
        }
        canvas.restore()
        selectedNodeId?.let { id ->
            val index = nodes.indexOfFirst { it.id == id }
            if (index >= 0) drawNodeTooltip(canvas, nodes[index], nodeBounds(nodes[index], index, 0))
        }
        val cx = recenterCenterX
        val cy = recenterCenterY
        val radius = recenterRadius
        fill.color = Color.rgb(22, 28, 38); fill.alpha = 255
        canvas.drawCircle(cx, cy, radius, fill)
        stroke.color = Color.rgb(42, 52, 68); stroke.alpha = 255
        stroke.strokeWidth = density; stroke.pathEffect = null
        canvas.drawCircle(cx, cy, radius - density / 2f, stroke)
        val glyphRadius = radius * 0.4f
        val accent = Color.rgb(56, 225, 255)
        stroke.color = accent; stroke.alpha = 255; stroke.strokeWidth = 1.5f * density
        canvas.drawCircle(cx, cy, glyphRadius, stroke)
        fill.color = accent; fill.alpha = 255
        canvas.drawCircle(cx, cy, 1.8f * density, fill)
        val tickInner = glyphRadius - density
        val tickOuter = glyphRadius + 3f * density
        canvas.drawLine(cx, cy - tickOuter, cx, cy - tickInner, stroke)
        canvas.drawLine(cx, cy + tickInner, cx, cy + tickOuter, stroke)
        canvas.drawLine(cx - tickOuter, cy, cx - tickInner, cy, stroke)
        canvas.drawLine(cx + tickInner, cy, cx + tickOuter, cy, stroke)
    }

    private fun drawEllipsized(canvas: Canvas, text: String, x: Float, baseline: Float, maxWidth: Float, paint: Paint) {
        canvas.drawText(android.text.TextUtils.ellipsize(text, android.text.TextPaint(paint), maxWidth, android.text.TextUtils.TruncateAt.END).toString(), x, baseline, paint)
    }

    private fun drawNodeTooltip(canvas: Canvas, node: Node, canvasRect: android.graphics.RectF) {
        val margin = 8f * density
        val maxWidth = (width - 24f * density).coerceAtLeast(1f)
        val padding = 12f * density
        val titleWidth = titlePaint.measureText(node.title)
        val measuredLines = wrapText(node.detail, detailPaint, maxWidth - padding * 2f, 4)
        val detailWidth = measuredLines.maxOfOrNull { detailPaint.measureText(it) } ?: 0f
        val bubbleWidth = (max(titleWidth, detailWidth) + padding * 2f).coerceAtMost(maxWidth)
        val detailLines = wrapText(node.detail, detailPaint, bubbleWidth - padding * 2f, 4)
        val titleHeight = titlePaint.fontMetrics.run { bottom - top }
        val detailHeight = detailPaint.fontMetrics.run { bottom - top }
        val gap = 4f * density
        val bubbleHeight = padding * 2f + titleHeight + gap + detailHeight * detailLines.size
        val screenRect = android.graphics.RectF(
            offsetX + canvasRect.left * scale, offsetY + canvasRect.top * scale,
            offsetX + canvasRect.right * scale, offsetY + canvasRect.bottom * scale
        )
        val left = (screenRect.centerX() - bubbleWidth / 2f).coerceIn(
            margin, (width - margin - bubbleWidth).coerceAtLeast(margin)
        )
        val top = if (screenRect.top >= bubbleHeight + margin) screenRect.top - bubbleHeight - margin
            else (screenRect.bottom + margin).coerceAtMost((height - bubbleHeight - margin).coerceAtLeast(margin))
        val bubble = android.graphics.RectF(left, top, left + bubbleWidth, top + bubbleHeight)
        fill.color = Color.rgb(22, 28, 38); fill.alpha = 255
        canvas.drawRoundRect(bubble, 10f * density, 10f * density, fill)
        stroke.color = node.dotColor; stroke.alpha = 255; stroke.strokeWidth = 1.5f * density
        canvas.drawRoundRect(bubble, 10f * density, 10f * density, stroke)
        val titleBaseline = top + padding - titlePaint.fontMetrics.top
        canvas.drawText(node.title, left + padding, titleBaseline, titlePaint)
        var baseline = titleBaseline + titlePaint.fontMetrics.bottom - titlePaint.fontMetrics.top + gap - detailPaint.fontMetrics.top
        detailLines.forEach { line ->
            canvas.drawText(line, left + padding, baseline, detailPaint)
            baseline += detailHeight
        }
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        if (text.isEmpty() || maxLines <= 0) return emptyList()
        val lines = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.isNotEmpty() && lines.size < maxLines) {
            val count = paint.breakText(remaining, true, maxWidth.coerceAtLeast(1f), null).coerceAtLeast(1)
            var end = count.coerceAtMost(remaining.length)
            if (end < remaining.length) {
                val space = remaining.lastIndexOf(' ', end - 1)
                if (space > 0) end = space
            }
            lines += remaining.substring(0, end).trim()
            remaining = remaining.substring(end).trimStart()
        }
        if (remaining.isNotEmpty() && lines.isNotEmpty()) {
            lines[lines.lastIndex] = android.text.TextUtils.ellipsize(
                lines.last() + " …", android.text.TextPaint(paint), maxWidth, android.text.TextUtils.TruncateAt.END
            ).toString()
        }
        return lines
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true); lastX = event.x; lastY = event.y; dragging = true
                downX = event.x; downY = event.y
                recenterDown = inRecenterButton(event.x, event.y); touchMoved = false
                scalingTouch = false
            }
            MotionEvent.ACTION_MOVE -> if (dragging && !scaleDetector.isInProgress) {
                if (kotlin.math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                    touchMoved = true
                    userInteracted = true
                    selectedNodeId = null
                }
                offsetX += event.x - lastX; offsetY += event.y - lastY; clampOffsets(); invalidate()
                lastX = event.x; lastY = event.y
            } else { lastX = event.x; lastY = event.y }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val movedAtUp = kotlin.math.hypot(
                    (event.x - downX).toDouble(), (event.y - downY).toDouble()
                ) > touchSlop
                if (event.actionMasked == MotionEvent.ACTION_UP && recenterDown && !touchMoved && !movedAtUp && inRecenterButton(event.x, event.y)) {
                    resetView()
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else if (event.actionMasked == MotionEvent.ACTION_UP && !recenterDown && !touchMoved && !movedAtUp &&
                    !scalingTouch && !scaleDetector.isInProgress) {
                    val canvasX = (event.x - offsetX) / scale
                    val canvasY = (event.y - offsetY) / scale
                    val hit = nodes.mapIndexedNotNull { index, node ->
                        if (nodeBounds(node, index, 0).contains(canvasX, canvasY)) node.id else null
                    }.firstOrNull()
                    val id = hit
                    if (id == null || selectedNodeId == id) selectedNodeId = null
                    else {
                        selectedNodeId = id
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                    invalidate()
                }
                recenterDown = false
                dragging = false; parent?.requestDisallowInterceptTouchEvent(false)
                scalingTouch = false
            }
        }
        return true
    }
}
