package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * QR viewfinder over the camera preview: dims everything except a rounded square window and draws
 * cyan corner brackets around it. The window sits slightly above centre so the bottom sheet never
 * covers it. Purely visual — the whole frame is still analysed.
 */
class ScanFrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val corners = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent)
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val window = RectF()
    private val path = Path()

    /** Space kept free at the bottom (the instruction sheet), so the window centres above it. */
    var bottomInset: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val usableHeight = (height - bottomInset).toFloat()
        val side = min(width * 0.68f, usableHeight * 0.6f)
        val left = (width - side) / 2f
        val top = (usableHeight - side) / 2f
        window.set(left, top, left + side, top + side)
        val radius = 24 * density

        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        path.addRoundRect(window, radius, radius, Path.Direction.CW)
        canvas.drawPath(path, scrim)

        val arm = side * 0.16f
        val r = radius
        // Each corner: a short arm, the rounded corner, then the other arm.
        drawCorner(canvas, window.left, window.top + r + arm, window.left, window.top, window.left + r + arm, window.top, r)
        drawCorner(canvas, window.right - r - arm, window.top, window.right, window.top, window.right, window.top + r + arm, r)
        drawCorner(canvas, window.right, window.bottom - r - arm, window.right, window.bottom, window.right - r - arm, window.bottom, r)
        drawCorner(canvas, window.left + r + arm, window.bottom, window.left, window.bottom, window.left, window.bottom - r - arm, r)
    }

    private fun drawCorner(
        canvas: Canvas,
        startX: Float, startY: Float,
        cornerX: Float, cornerY: Float,
        endX: Float, endY: Float,
        radius: Float,
    ) {
        val corner = Path().apply {
            moveTo(startX, startY)
            // Point on the first arm, one radius before the corner.
            val ax = cornerX + Math.signum(startX - cornerX) * radius
            val ay = cornerY + Math.signum(startY - cornerY) * radius
            lineTo(ax, ay)
            val bx = cornerX + Math.signum(endX - cornerX) * radius
            val by = cornerY + Math.signum(endY - cornerY) * radius
            quadTo(cornerX, cornerY, bx, by)
            lineTo(endX, endY)
        }
        canvas.drawPath(corner, corners)
    }
}
