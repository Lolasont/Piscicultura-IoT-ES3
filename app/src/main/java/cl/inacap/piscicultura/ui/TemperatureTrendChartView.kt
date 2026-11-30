package cl.inacap.piscicultura.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import cl.inacap.piscicultura.domain.Protocol
import com.example.R
import kotlin.math.max
import kotlin.math.min

/**
 * Gráfico compacto de tendencia de temperatura ambiental (°C, DHT11) actualizado por lotes,
 * omitiendo lecturas históricas con temperatura null y resaltando puntos fuera de rango.
 */
class TemperatureTrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var points: List<Float> = emptyList()
    private var minRange: Float = Protocol.DEFAULT_TEMP_MIN_C
    private var maxRange: Float = Protocol.DEFAULT_TEMP_MAX_C

    private val okColor = ContextCompat.getColor(context, R.color.status_ok)
    private val warningColor = ContextCompat.getColor(context, R.color.status_warning)
    private val alertColor = ContextCompat.getColor(context, R.color.status_alert)
    private val outlineColor = ContextCompat.getColor(context, R.color.md_theme_outline)
    private val onSurfaceVariant = ContextCompat.getColor(context, R.color.md_theme_onSurfaceVariant)
    private val fillStartColor = (warningColor and 0x00FFFFFF) or 0x40000000
    private val fillEndColor = (warningColor and 0x00FFFFFF) or 0x05000000

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = warningColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thresholdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
        color = alertColor
        alpha = 155
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = outlineColor
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = okColor
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onSurfaceVariant
        textSize = sp(10f)
    }

    private val linePath = Path()
    private val fillPath = Path()

    fun submitBatch(
        newPoints: List<Float>,
        tempMin: Float = Protocol.DEFAULT_TEMP_MIN_C,
        tempMax: Float = Protocol.DEFAULT_TEMP_MAX_C
    ) {
        if (newPoints == points && tempMin == minRange && tempMax == maxRange) return
        points = newPoints
        minRange = tempMin
        maxRange = tempMax
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = dp(32f)
        val padRight = dp(10f)
        val padTop = dp(10f)
        val padBottom = dp(14f)
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        val dataMin = points.minOrNull() ?: minRange
        val dataMax = points.maxOrNull() ?: maxRange
        val yMinScale = min(0f, min(dataMin - 2f, minRange - 4f))
        val yMaxScale = max(40f, max(dataMax + 2f, maxRange + 4f))
        val span = (yMaxScale - yMinScale).coerceAtLeast(1f)

        fun mapY(temp: Float): Float {
            val norm = ((temp - yMinScale) / span).coerceIn(0f, 1f)
            return padTop + chartH * (1f - norm)
        }

        val yBottom = padTop + chartH
        val yTop = padTop
        val yMinLine = mapY(minRange)
        val yMaxLine = mapY(maxRange)

        canvas.drawLine(padLeft, yTop, padLeft + chartW, yTop, gridPaint)
        canvas.drawLine(padLeft, yBottom, padLeft + chartW, yBottom, gridPaint)
        canvas.drawLine(padLeft, yMaxLine, padLeft + chartW, yMaxLine, thresholdPaint)
        canvas.drawLine(padLeft, yMinLine, padLeft + chartW, yMinLine, thresholdPaint)

        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${yMaxScale.toInt()}°", padLeft - dp(4f), yTop + dp(4f), labelPaint)
        canvas.drawText("${maxRange.toInt()}°", padLeft - dp(4f), yMaxLine + dp(3f), labelPaint)
        canvas.drawText("${minRange.toInt()}°", padLeft - dp(4f), yMinLine + dp(3f), labelPaint)

        if (points.isEmpty()) {
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(
                context.getString(R.string.estacion_temp_chart_empty),
                padLeft + chartW / 2f,
                padTop + chartH / 2f,
                labelPaint
            )
            return
        }

        linePath.reset()
        fillPath.reset()

        val count = points.size
        var lastX = padLeft
        var lastY = yBottom
        var lastValue = 0f

        for (i in points.indices) {
            val value = points[i]
            val x = if (count == 1) {
                padLeft + chartW / 2f
            } else {
                padLeft + (chartW * i.toFloat() / (count - 1).toFloat())
            }
            val y = mapY(value)

            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, yBottom)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            lastX = x
            lastY = y
            lastValue = value
        }

        if (count > 1) {
            fillPath.lineTo(lastX, yBottom)
            fillPath.close()
            fillPaint.shader = LinearGradient(
                0f, padTop, 0f, yBottom,
                fillStartColor, fillEndColor,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, linePaint)
        }

        val lastOutOfRange = lastValue < minRange || lastValue > maxRange
        dotPaint.color = if (lastOutOfRange) alertColor else okColor
        canvas.drawCircle(lastX, lastY, dp(3.8f), dotPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity
}
