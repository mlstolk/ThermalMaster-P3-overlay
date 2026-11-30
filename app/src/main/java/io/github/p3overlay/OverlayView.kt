package io.github.p3overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.Locale
import kotlin.math.min

/**
 * Draws the thermal frame on top of the camera preview and handles alignment gestures.
 *
 * Geometry (all persisted by MainActivity):
 *  - rotation (quarter turns) and mirror: how the P3 is plugged in
 *  - userScale, offsetX/offsetY (fractions of the view): manual alignment
 *  - parallax: the P3 sits [baselineM] below the phone camera. When aligned at distance
 *    1/[calInvDistance] and looking at 1/[invDistance], the image is shifted by
 *    baseline * (invDistance - calInvDistance) radians along the long axis of the phone.
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    @Volatile private var frame: RenderedFrame? = null
    private var hfovRad = Math.toRadians(56.0)

    var rotationQuarter = 0
        set(v) { field = ((v % 4) + 4) % 4; invalidate() }
    var mirror = false
        set(v) { field = v; invalidate() }
    var userScale = 0.8f
    var offsetX = 0f
    var offsetY = 0f
    var opacity = 0.6f
        set(v) { field = v; invalidate() }
    var thermalOnly = false
        set(v) { field = v; invalidate() }
    var alignMode = false
        set(v) { field = v; invalidate() }
    var baselineM = 0.15
        set(v) { field = v; invalidate() }
    var invDistance = 0.5          // 1/m (0 = infinity)
        set(v) { field = v; invalidate() }
    var calInvDistance = 0.5
    @Volatile private var message: String? = "Sluit de P3 aan op de USB-C-poort"

    /** Spot measurement position in sensor pixels, or null. */
    var spot: Pair<Int, Int>? = null
        private set

    var onAlignmentChanged: (() -> Unit)? = null

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f * resources.displayMetrics.density / 1.5f; color = Color.WHITE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.scaledDensity
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 17f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        setShadowLayer(5f, 0f, 0f, Color.BLACK)
    }
    private val xform = Matrix()
    private val inverse = Matrix()
    private val pts = FloatArray(8)
    private val path = Path()
    private val dp = resources.displayMetrics.density

    fun setModel(model: Model) { hfovRad = Math.toRadians(model.hfovDeg) }

    fun setFrame(f: RenderedFrame) {
        frame = f
        message = null
        postInvalidateOnAnimation()
    }

    /** UI thread only. */
    fun clearFrame(msg: String) {
        frame = null
        message = msg
        invalidate()
    }

    fun currentFrame(): RenderedFrame? = frame

    fun resetAlignment() {
        userScale = 0.8f; offsetX = 0f; offsetY = 0f; calInvDistance = invDistance
        invalidate(); onAlignmentChanged?.invoke()
    }

    fun clearSpot() { spot = null; invalidate() }

    private fun updateMatrix(f: RenderedFrame): Float {
        val w = f.width.toFloat()
        val h = f.height.toFloat()
        val rotW = if (rotationQuarter % 2 == 0) w else h
        val rotH = if (rotationQuarter % 2 == 0) h else w
        val fit = min(width / rotW, height / rotH)
        val s = fit * userScale
        xform.reset()
        xform.postTranslate(-w / 2f, -h / 2f)
        if (mirror) xform.postScale(-1f, 1f)
        xform.postRotate(90f * rotationQuarter)
        xform.postScale(s, s)
        val pxPerRad = s * f.width / hfovRad
        val parallax = (baselineM * (invDistance - calInvDistance) * pxPerRad).toFloat()
        xform.postTranslate(width / 2f + offsetX * width, height / 2f + offsetY * height + parallax)
        return s
    }

    private fun mapSensor(x: Float, y: Float): Pair<Float, Float> {
        pts[0] = x; pts[1] = y
        xform.mapPoints(pts, 0, pts, 0, 1)
        return pts[0] to pts[1]
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (thermalOnly) canvas.drawColor(Color.BLACK)
        val f = frame
        if (f == null) {
            message?.let { canvas.drawText(it, width / 2f, height * 0.45f, msgPaint) }
            return
        }
        updateMatrix(f)
        bmpPaint.alpha = if (thermalOnly) 255 else (opacity * 255).toInt().coerceIn(0, 255)
        canvas.drawBitmap(f.bitmap, xform, bmpPaint)

        if (alignMode) {
            pts[0] = 0f; pts[1] = 0f; pts[2] = f.width.toFloat(); pts[3] = 0f
            pts[4] = f.width.toFloat(); pts[5] = f.height.toFloat(); pts[6] = 0f; pts[7] = f.height.toFloat()
            xform.mapPoints(pts)
            path.reset()
            path.moveTo(pts[0], pts[1]); path.lineTo(pts[2], pts[3]); path.lineTo(pts[4], pts[5]); path.lineTo(pts[6], pts[7]); path.close()
            linePaint.color = Color.YELLOW
            canvas.drawPath(path, linePaint)
            linePaint.color = Color.WHITE
            canvas.drawText("Uitlijnen: sleep = verschuiven, knijp = schalen, dubbeltik = reset",
                width / 2f, height * 0.18f, msgPaint)
        }

        val cx = f.width / 2; val cy = f.height / 2
        drawCross(canvas, cx + 0.5f, cy + 0.5f, fmt(f.centerC), Color.WHITE)
        drawMarker(canvas, f.maxIndex % f.width + 0.5f, f.maxIndex / f.width + 0.5f, "▲ " + fmt(f.maxC), Color.rgb(255, 70, 50))
        drawMarker(canvas, f.minIndex % f.width + 0.5f, f.minIndex / f.width + 0.5f, "▼ " + fmt(f.minC), Color.rgb(80, 170, 255))
        spot?.let { (sx, sy) ->
            val (x, y) = mapSensor(sx + 0.5f, sy + 0.5f)
            linePaint.color = Color.GREEN
            canvas.drawCircle(x, y, 9 * dp, linePaint)
            linePaint.color = Color.WHITE
            canvas.drawText(fmt(f.tempAt3x3(sx, sy)), x + 12 * dp, y + 18 * dp, textPaint)
        }
        drawColorBar(canvas, f)
    }

    private fun drawCross(canvas: Canvas, sx: Float, sy: Float, label: String, color: Int) {
        val (x, y) = mapSensor(sx, sy)
        val r = 12 * dp
        linePaint.color = color
        canvas.drawLine(x - r, y, x - 4 * dp, y, linePaint); canvas.drawLine(x + 4 * dp, y, x + r, y, linePaint)
        canvas.drawLine(x, y - r, x, y - 4 * dp, linePaint); canvas.drawLine(x, y + 4 * dp, x, y + r, linePaint)
        canvas.drawText(label, x + r + 4 * dp, y - 6 * dp, textPaint)
    }

    private fun drawMarker(canvas: Canvas, sx: Float, sy: Float, label: String, color: Int) {
        val (x, y) = mapSensor(sx, sy)
        fillPaint.color = color
        canvas.drawCircle(x, y, 5 * dp, fillPaint)
        linePaint.color = Color.BLACK
        canvas.drawCircle(x, y, 5 * dp, linePaint)
        linePaint.color = Color.WHITE
        textPaint.color = color
        canvas.drawText(label, x + 8 * dp, y + 5 * dp, textPaint)
        textPaint.color = Color.WHITE
    }

    private fun drawColorBar(canvas: Canvas, f: RenderedFrame) {
        val barW = 12 * dp
        val top = height * 0.16f
        val bottom = height * 0.52f
        val right = width - 10 * dp
        val left = right - barW
        val colors = f.palette.colors
        val steps = 64
        val stepH = (bottom - top) / steps
        for (i in 0 until steps) {
            fillPaint.color = colors[255 - i * 255 / (steps - 1)] or (0xFF shl 24)
            canvas.drawRect(left, top + i * stepH, right, top + (i + 1) * stepH + 1, fillPaint)
        }
        linePaint.color = Color.WHITE
        canvas.drawRect(RectF(left, top, right, bottom), linePaint)
        val tp = textPaint
        val old = tp.textAlign
        tp.textAlign = Paint.Align.RIGHT
        canvas.drawText(fmt(f.highC), left - 4 * dp, top + 12 * dp, tp)
        canvas.drawText(fmt(f.lowC), left - 4 * dp, bottom, tp)
        tp.textAlign = old
    }

    private fun fmt(c: Double) = String.format(Locale.getDefault(), "%.1f°", c)

    // ---------------- touch ----------------
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!alignMode) return false
            userScale = (userScale * detector.scaleFactor).coerceIn(0.2f, 6f)
            calInvDistance = invDistance
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) { onAlignmentChanged?.invoke() }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (!alignMode || scaleDetector.isInProgress) return false
            offsetX -= distanceX / width
            offsetY -= distanceY / height
            calInvDistance = invDistance
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (alignMode) resetAlignment()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (alignMode) return false
            val f = frame ?: return false
            updateMatrix(f)
            if (!xform.invert(inverse)) return false
            pts[0] = e.x; pts[1] = e.y
            inverse.mapPoints(pts, 0, pts, 0, 1)
            val x = pts[0].toInt(); val y = pts[1].toInt()
            spot = if (x in 0 until f.width && y in 0 until f.height) x to y else null
            invalidate()
            return true
        }

        override fun onLongPress(e: MotionEvent) { if (!alignMode) clearSpot() }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (alignMode && (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            onAlignmentChanged?.invoke()
        }
        return true
    }
}
