package com.qualiguard.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Subtle corner-bracket + center-crosshair guide drawn over the camera preview so the
 * operator can center the milk carton inside the frame without cropping its edges.
 */
class GuideOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#B3FFFFFF")
        isAntiAlias = true
    }

    private val density = resources.displayMetrics.density
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        paint.strokeWidth = 3f * density
        val arm = 42f * density
        val radius = 12f * density
        val cross = 26f * density

        // Centered alignment box kept away from the screen edges.
        val boxW = w * 0.78f
        val boxH = h * 0.5f
        val left = (w - boxW) / 2f
        val top = (h - boxH) / 2f
        val right = left + boxW
        val bottom = top + boxH

        drawBracket(canvas, left, top, arm, radius, 1f, 1f)
        drawBracket(canvas, right, top, arm, radius, -1f, 1f)
        drawBracket(canvas, left, bottom, arm, radius, 1f, -1f)
        drawBracket(canvas, right, bottom, arm, radius, -1f, -1f)

        // Center crosshair.
        val cx = w / 2f
        val cy = h / 2f
        canvas.drawLine(cx - cross, cy, cx + cross, cy, paint)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, paint)
    }

    /** Draws one L-shaped corner bracket. [dx]/[dy] point inward (-1/1). */
    private fun drawBracket(canvas: Canvas, x: Float, y: Float, arm: Float, radius: Float, dx: Float, dy: Float) {
        canvas.drawLine(x + dx * radius, y, x + dx * arm, y, paint)
        canvas.drawLine(x, y + dy * radius, x, y + dy * arm, paint)

        val ccx = x + dx * radius
        val ccy = y + dy * radius
        arcRect.set(ccx - radius, ccy - radius, ccx + radius, ccy + radius)
        val start = when {
            dx > 0 && dy > 0 -> 180f
            dx < 0 && dy > 0 -> 270f
            dx > 0 && dy < 0 -> 90f
            else -> 0f
        }
        canvas.drawArc(arcRect, start, 90f, false, paint)
    }
}
