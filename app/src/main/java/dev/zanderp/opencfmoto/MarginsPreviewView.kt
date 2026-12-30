package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * Live sketch for the Screen margins page: the dash as a dark rounded screen, and the part Android
 * Auto keeps as a cyan frame, inset by the four margins at the panel's own scale. What stays dark
 * around it is the black border the bike will show.
 */
class MarginsPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val screen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.dash_bg)
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        alpha = 64
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.white)
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
    }
    private val panelRect = RectF()
    private val areaRect = RectF()

    private var panelW = 800
    private var panelH = 480
    private var marginTop = 0
    private var marginBottom = 0
    private var marginLeft = 0
    private var marginRight = 0

    /** Panel size in dash pixels — the margins are drawn at this scale. */
    fun setPanel(width: Int, height: Int) {
        panelW = width.coerceAtLeast(1)
        panelH = height.coerceAtLeast(1)
        requestLayout()
        invalidate()
    }

    fun setMargins(top: Int, bottom: Int, left: Int, right: Int) {
        marginTop = top
        marginBottom = bottom
        marginLeft = left
        marginRight = right
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Full width; height follows the panel's shape, capped so tall portrait dashes stay compact.
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = min(w * panelH / panelW, (170 * density).toInt())
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = min(width / panelW.toFloat(), height / panelH.toFloat())
        val pw = panelW * scale
        val ph = panelH * scale
        val x = (width - pw) / 2f
        val y = (height - ph) / 2f
        val radius = 10 * density
        panelRect.set(x, y, x + pw, y + ph)
        canvas.drawRoundRect(panelRect, radius, radius, screen)

        areaRect.set(
            x + marginLeft * scale,
            y + marginTop * scale,
            x + pw - marginRight * scale,
            y + ph - marginBottom * scale,
        )
        if (areaRect.width() <= 0f || areaRect.height() <= 0f) return
        // Inset by half the stroke so the frame sits inside the area, not over the border.
        areaRect.inset(edge.strokeWidth / 2, edge.strokeWidth / 2)
        val inner = (radius - min(min(marginTop, marginBottom), min(marginLeft, marginRight)) * scale)
            .coerceAtLeast(3 * density)
        canvas.drawRoundRect(areaRect, inner, inner, area)
        canvas.drawRoundRect(areaRect, inner, inner, edge)
        if (areaRect.height() > label.textSize * 2 && areaRect.width() > label.measureText(LABEL)) {
            val baseline = areaRect.centerY() - (label.descent() + label.ascent()) / 2
            canvas.drawText(LABEL, areaRect.centerX(), baseline, label)
        }
    }

    private companion object {
        const val LABEL = "Android Auto"
    }
}
