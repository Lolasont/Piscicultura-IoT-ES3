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
import com.example.R

/**
 * Gráfico compacto de tendencia de turbidez (0 - 100 %) actualizado por lotes
 * para evitar redibujos por cada lectura histórica recibida en ráfaga.
 */
class TurbidityTrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var points: List<Float> = emptyList()

    private val primaryColor = ContextCompat.getColor(context, R.color.md_theme_primary)
    private val alertColor = ContextCompat.getColor(context, R.color.status_alert)
    private val outlineColor = ContextCompat.getColor(context, R.color.md_theme_outline)
    private val onSurfaceVariant = ContextCompat.getColor(context, R.color.md_theme_onSurfaceVariant)
    private val fillStartColor = (primaryColor and 0x00FFFFFF) or 0x44000000
    private val fillEndColor = (primaryColor and 0x00FFFFFF) or 0x05000000

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = primaryColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thresholdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = alertColor
        alpha = 170
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = outlineColor
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = primaryColor
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onSurfaceVariant
        textSize = sp(10f)
    }

    private val linePath = Path()
    private val fillPath = Path()

    fun submitBatch(newPoints: List<Float>) {
        if (newPoints == points) return
        points = newPoints
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = dp(28f)
        val padRight = dp(10f)
        val padTop = dp(10f)
        val padBottom = dp(14f)
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        // Guías base 0 %, 60 % (umbral), 100 %
        val y0 = padTop + chartH
        val y60 = padTop + chartH * (1f - 0.60f)
        val y100 = padTop

        canvas.drawLine(padLeft, y100, padLeft + chartW, y100, gridPaint)
        canvas.drawLine(padLeft, y0, padLeft + chartW, y0, gridPaint)
        canvas.drawLine(padLeft, y60, padLeft + chartW, y60, thresholdPaint)

        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("100", padLeft - dp(4f), y100 + dp(4f), labelPaint)
        canvas.drawText("60%", padLeft - dp(4f), y60 + dp(3f), labelPaint)
        canvas.drawText("0", padLeft - dp(4f), y0 + dp(2f), labelPaint)

        if (points.isEmpty()) {
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(
                context.getString(R.string.estacion_chart_empty),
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
        var lastY = y0
        var lastValue = 0f

        for (i in points.indices) {
            val value = points[i].coerceIn(0f, 100f)
            val x = if (count == 1) {
                padLeft + chartW / 2f
            } else {
                padLeft + (chartW * i.toFloat() / (count - 1).toFloat())
            }
            val y = padTop + chartH * (1f - value / 100f)

            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, y0)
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
            fillPath.lineTo(lastX, y0)
            fillPath.close()
            fillPaint.shader = LinearGradient(
                0f, padTop, 0f, y0,
                fillStartColor, fillEndColor,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, linePaint)
        }

        dotPaint.color = if (lastValue > 60f) alertColor else primaryColor
        canvas.drawCircle(lastX, lastY, dp(3.8f), dotPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity
}
