package com.example.stoveaide.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.example.stoveaide.R
import kotlin.math.max

/**
 * PulseFit-inspired smooth cubic-bezier gradient area chart with Y-axis labels,
 * X-axis labels, subtle vertical peak indicator line, and highlighted peak dot.
 * Styled with StoveAide's warm palette and Lexend typography.
 */
class PulseAreaChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var dataPoints: List<Float> = listOf(0f, 0f, 0f, 0f, 0f)
    private var xLabels: List<String> = listOf("00:00", "06:00", "12:00", "18:00", "24:00")
    private var maxYValue: Float = 100f

    var lineColor: Int = ContextCompat.getColor(context, R.color.brand_teal)
        set(value) {
            field = value
            strokePaint.color = value
            dotRingPaint.color = value
            highlightLinePaint.color = Color.argb(110, Color.red(value), Color.green(value), Color.blue(value))
            invalidate()
        }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = lineColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#EAE5DC")
    }

    private val highlightLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(110, 44, 130, 144)
    }

    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = lineColor
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_muted)
        textSize = 28f
        typeface = ResourcesCompat.getFont(context, R.font.lexend_regular)
    }

    private val linePath = Path()
    private val fillPath = Path()

    fun setChartData(
        values: List<Float>,
        labels: List<String> = xLabels,
        suggestedMaxY: Float? = null
    ) {
        dataPoints = if (values.size >= 2) values else listOf(0f, values.firstOrNull() ?: 0f)
        xLabels = labels
        val dataMax = dataPoints.maxOrNull() ?: 0f
        maxYValue = max(suggestedMaxY ?: 10f, dataMax * 1.2f).coerceAtLeast(10f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || dataPoints.size < 2) return

        val density = resources.displayMetrics.density
        axisTextPaint.textSize = 10.5f * density
        strokePaint.strokeWidth = 2.4f * density
        dotRingPaint.strokeWidth = 2.2f * density

        val leftPad = 36f * density
        val rightPad = 14f * density
        val topPad = 16f * density
        val bottomPad = 26f * density

        val chartLeft = leftPad
        val chartRight = w - rightPad
        val chartTop = topPad
        val chartBottom = h - bottomPad
        val chartW = (chartRight - chartLeft).coerceAtLeast(1f)
        val chartH = (chartBottom - chartTop).coerceAtLeast(1f)

        // 1. Horizontal grid lines & Y-axis labels (5 steps)
        axisTextPaint.textAlign = Paint.Align.RIGHT
        val ySteps = 4
        for (i in 0..ySteps) {
            val frac = i / ySteps.toFloat()
            val y = chartBottom - frac * chartH
            val labelVal = (maxYValue * frac).toInt()
            canvas.drawLine(chartLeft, y, chartRight, y, gridPaint)
            canvas.drawText(labelVal.toString(), chartLeft - 8f * density, y + 3.5f * density, axisTextPaint)
        }

        // 2. Compute screen coordinates
        val stepX = chartW / (dataPoints.size - 1).toFloat()
        val xs = FloatArray(dataPoints.size)
        val ys = FloatArray(dataPoints.size)

        var peakIdx = 0
        var peakVal = -1f
        for (i in dataPoints.indices) {
            val v = dataPoints[i].coerceIn(0f, maxYValue)
            xs[i] = chartLeft + i * stepX
            ys[i] = chartBottom - (v / maxYValue) * chartH
            if (v >= peakVal) {
                peakVal = v
                peakIdx = i
            }
        }

        // 3. Build smooth cubic bezier curve + area fill
        linePath.reset()
        fillPath.reset()

        linePath.moveTo(xs[0], ys[0])
        fillPath.moveTo(xs[0], chartBottom)
        fillPath.lineTo(xs[0], ys[0])

        for (i in 0 until dataPoints.size - 1) {
            val midX = (xs[i] + xs[i + 1]) / 2f
            linePath.cubicTo(midX, ys[i], midX, ys[i + 1], xs[i + 1], ys[i + 1])
            fillPath.cubicTo(midX, ys[i], midX, ys[i + 1], xs[i + 1], ys[i + 1])
        }

        fillPath.lineTo(xs.last(), chartBottom)
        fillPath.close()

        fillPaint.shader = LinearGradient(
            0f, chartTop, 0f, chartBottom,
            Color.argb(95, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor)),
            Color.argb(5, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor)),
            Shader.TileMode.CLAMP
        )

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, strokePaint)

        // 4. Peak indicator vertical line + white/colored dot (PulseFit style)
        if (peakVal > 0f) {
            val px = xs[peakIdx]
            val py = ys[peakIdx]
            canvas.drawLine(px, chartTop, px, chartBottom, highlightLinePaint)
            val dotR = 4.5f * density
            canvas.drawCircle(px, py, dotR, dotFillPaint)
            canvas.drawCircle(px, py, dotR, dotRingPaint)
        }

        // 5. X-axis labels
        if (xLabels.isNotEmpty()) {
            axisTextPaint.textAlign = Paint.Align.CENTER
            val labelCount = xLabels.size
            for (i in xLabels.indices) {
                val frac = if (labelCount > 1) i / (labelCount - 1).toFloat() else 0.5f
                val lx = chartLeft + frac * chartW
                canvas.drawText(xLabels[i], lx, h - 6f * density, axisTextPaint)
            }
        }
    }
}
