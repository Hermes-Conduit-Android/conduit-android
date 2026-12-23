package app.conduit.android.launch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import app.conduit.android.data.AgentWidgetBlock

/**
 * Draws an agent widget's chart in one colour: faint dots, a solid line with
 * its last point marked, and a dashed goal line. The home-screen widget shows
 * it as a bitmap and the in-app preview draws it straight onto its canvas.
 */
object AgentWidgetChart {

    /** A white bitmap; the widget colours it. */
    fun bitmap(chart: AgentWidgetBlock.Chart, widthDp: Int, heightDp: Int, density: Float): Bitmap {
        val bitmap = Bitmap.createBitmap((widthDp * density).toInt(), (heightDp * density).toInt(), Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap), chart, bitmap.width.toFloat(), bitmap.height.toFloat(), density, Color.WHITE)
        return bitmap
    }

    fun draw(canvas: Canvas, chart: AgentWidgetBlock.Chart, width: Float, height: Float, density: Float, color: Int) {
        val goal = chart.goal?.toDoubleOrNull()?.takeIf(Double::isFinite)
        val all = chart.series.flatMap { it.values }.filterNotNull() + listOfNotNull(goal)
        val top = all.maxOrNull() ?: return
        val span = (top - all.min()).takeIf { it > 0 } ?: 1.0
        val steps = chart.series.maxOfOrNull { it.points.size } ?: 1
        val pad = 5 * density
        // Shorter series end at the same, latest step as the longest one.
        fun x(index: Int, size: Int) = pad + (width - 2 * pad) * (index + steps - size) / (steps - 1).coerceAtLeast(1)
        fun y(value: Double) = pad + (height - 2 * pad) * ((top - value) / span).toFloat()
        fun paint(alpha: Int, stroke: Float = 0f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.alpha = alpha
            style = if (stroke > 0f) Paint.Style.STROKE else Paint.Style.FILL
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        if (goal != null) {
            val dashes = paint(alpha = 150, stroke = density).apply { pathEffect = DashPathEffect(floatArrayOf(4 * density, 4 * density), 0f) }
            canvas.drawLine(pad, y(goal), width - pad, y(goal), dashes)
        }
        for (series in chart.series) {
            val points = series.values.mapIndexedNotNull { index, value -> value?.let { x(index, series.points.size) to y(it) } }
            if (series.dots) {
                points.forEach { (px, py) -> canvas.drawCircle(px, py, 2 * density, paint(alpha = 120)) }
            } else {
                val line = Path().apply {
                    points.forEachIndexed { index, (px, py) -> if (index == 0) moveTo(px, py) else lineTo(px, py) }
                }
                canvas.drawPath(line, paint(alpha = 255, stroke = 2.5f * density))
                points.lastOrNull()?.let { (px, py) -> canvas.drawCircle(px, py, 4 * density, paint(alpha = 255)) }
            }
        }
    }
}
