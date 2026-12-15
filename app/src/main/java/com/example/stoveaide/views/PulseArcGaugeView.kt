package com.example.stoveaide.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.stoveaide.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * PulseFit-inspired open-bottom circular arc gauge with inner tick ring
 * and centered Lexend metric + unit label, styled with StoveAide's palette.
 */
class PulseArcGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 100f)
            invalidate()
        }

    var primaryValueText: String = "0"
        set(value) {
            field = value
            invalidate()
        }

    var secondaryUnitText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    var accentColor: Int = ContextCompat.getColor(context, R.color.brand_teal)
        set(value) {
            field = value
            progressPaint.color = value
            invalidate()
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.gauge_bg_gray)
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#CFC9BE")
    }

    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textAlign = Paint.Align.CENTER
        typeface = ResourcesCompat.getFont(context, R.font.lexend_bold)
    }

    private val unitTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textAlign = Paint.Align.CENTER
        typeface = ResourcesCompat.getFont(context, R.font.lexend_regular)
    }

    private val arcRect = RectF()
    private val startAngle = 145f
    private val totalSweep = 250f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val strokeW = size * 0.095f
        trackPaint.strokeWidth = strokeW
        progressPaint.strokeWidth = strokeW
        tickPaint.strokeWidth = size * 0.012f

        val padding = strokeW / 2f + size * 0.04f
        val cx = width / 2f
        val cy = height / 2f + size * 0.03f
        val radius = (size / 2f) - padding

        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // 1. Background arc track
        canvas.drawArc(arcRect, startAngle, totalSweep, false, trackPaint)

        // 2. Subtle inner tick ring (PulseFit style)
        val tickCount = 24
        val innerTickR = radius - strokeW * 0.95f
        val outerTickR = radius - strokeW * 0.65f
        for (i in 0..tickCount) {
            val angleDeg = startAngle + (totalSweep * i / tickCount.toFloat())
            val rad = Math.toRadians(angleDeg.toDouble())
            val x1 = cx + (innerTickR * cos(rad)).toFloat()
            val y1 = cy + (innerTickR * sin(rad)).toFloat()
            val x2 = cx + (outerTickR * cos(rad)).toFloat()
            val y2 = cy + (outerTickR * sin(rad)).toFloat()
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }

        // 3. Active progress arc
        if (progress > 0f) {
            val sweep = (progress / 100f) * totalSweep
            canvas.drawArc(arcRect, startAngle, sweep, false, progressPaint)
        }

        // 4. Center Lexend metric + unit label
        valueTextPaint.textSize = size * 0.175f
        unitTextPaint.textSize = size * 0.09f

        val valueY = cy + valueTextPaint.textSize * 0.22f
        canvas.drawText(primaryValueText, cx, valueY, valueTextPaint)

        if (secondaryUnitText.isNotBlank()) {
            val unitY = valueY + unitTextPaint.textSize * 1.45f
            canvas.drawText(secondaryUnitText, cx, unitY, unitTextPaint)
        }
    }
}
