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
 * A faint gray track marks the full lap; the brand-orange stroke traces that lap as the press
 * advances and retreats along the same path when the press is abandoned. The geometry mirrors the
 * viewfinder panel (20dp corners) so the ring reads as the panel's own border lighting up.
 */
class HoldRing @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** 0..1 — how far the orange stroke has traced the lap. */
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val strokePx = 3f * density
    private val cornerPx = 20f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = strokePx
        color = context.getColor(R.color.gray)
        alpha = 90
    }
    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = strokePx
        color = context.getColor(R.color.brand)
    }

    private val path = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private var lapLength = 0f

    override fun onDraw(canvas: Canvas) {
        // Inset by half the stroke so the ring is not clipped by the view's own bounds.
        val inset = strokePx / 2f + density
        val rect = RectF(inset, inset, width - inset, height - inset)
        path.reset()
        path.addRoundRect(rect, (cornerPx - inset).coerceAtLeast(0f), (cornerPx - inset).coerceAtLeast(0f), Path.Direction.CW)
        measure.setPath(path, false)
        lapLength = measure.length

        canvas.drawPath(path, trackPaint)
        if (progress > 0f && lapLength > 0f) {
            measure.getSegment(0f, progress * lapLength, segment, true)
            canvas.drawPath(segment, tracePaint)
        }
    }
}