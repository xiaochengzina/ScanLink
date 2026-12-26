package com.lan.scanlink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * The hold-progress ring drawn around the viewfinder while the gun trigger is being pulled.
 *
 * A faint gray track marks the full lap; the brand-orange stroke draws itself along that lap,
 * starting at the middle of the top edge and running clockwise, so it reads as the panel's own
 * border being traced. The geometry mirrors the viewfinder panel (20dp corners).
 */
class HoldRing @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** 0..1 — how far the orange stroke has drawn the lap. */
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    // Wide enough to fill the dark margin between the panel edge and the camera preview (12dp).
    private val strokePx = 12f * density
    private val cornerPx = 20f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = context.getColor(R.color.gray)
        alpha = 70
    }
    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        // Butt cap keeps the leading edge a clean cut, the look of an outline being drawn.
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokePx
        color = context.getColor(R.color.brand)
    }

    private val path = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private var lapLength = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) buildGeometry()
    }

    /** Centre the wide stroke on the margin: half the stroke reaches the panel edge, the other
     *  half reaches the preview, so the band fills the dark border exactly. Cached because the
     *  animator redraws every frame - rebuilding the contour and measure per frame only adds
     *  garbage to collect. */
    private fun buildGeometry() {
        val inset = strokePx / 2f
        buildLapPath(inset, inset, width - inset, height - inset, (cornerPx - inset).coerceAtLeast(0f))
        measure.setPath(path, false)
        lapLength = measure.length
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        if (lapLength <= 0f) buildGeometry()

        canvas.drawPath(path, trackPaint)
        when {
            // A finished lap is the closed contour itself; redrawing it as a segment would leave a
            // butt-cap seam where the stroke meets its own starting point.
            progress >= 1f -> canvas.drawPath(path, tracePaint)
            progress > 0f && lapLength > 0f -> {
                // getSegment APPENDS to the destination path; without rewinding, every stroke
                // ever drawn accumulates and the lap can never visually shrink back.
                segment.rewind()
                measure.getSegment(0f, progress * lapLength, segment, true)
                canvas.drawPath(segment, tracePaint)
            }
        }
    }

    /**
     * The lap as one continuous clockwise contour that begins and ends at the middle of the top
     * edge, so the orange stroke always starts from directly above the panel's centre.
     */
    private fun buildLapPath(l: Float, t: Float, r: Float, b: Float, rad: Float) {
        val cx = (l + r) / 2f
        val d = rad * 2f
        path.reset()
        path.moveTo(cx, t)
        path.lineTo(r - rad, t)
        path.arcTo(RectF(r - d, t, r, t + d), 270f, 90f)
        path.lineTo(r, b - rad)
        path.arcTo(RectF(r - d, b - d, r, b), 0f, 90f)
        path.lineTo(l + rad, b)
        path.arcTo(RectF(l, b - d, l + d, b), 90f, 90f)
        path.lineTo(l, t + rad)
        path.arcTo(RectF(l, t, l + d, t + d), 180f, 90f)
        path.lineTo(cx, t)
        path.close()
    }
}