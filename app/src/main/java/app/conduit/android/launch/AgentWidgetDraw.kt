package app.conduit.android.launch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetEngine
import app.conduit.android.data.AgentWidgetShape
import app.conduit.android.data.AgentWidgetTheme
import app.conduit.android.data.ResolvedWidgetTheme
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Canvas/Bitmap and SpannableString drawing helpers for RemoteViews and
 * Compose previews (themed backgrounds, gradients, borders, pills, progress
 * bars, sparklines, status dots, checkboxes, and programmable Canvas blocks).
 */
object AgentWidgetDraw {

    private fun drawBmp(w: Int, h: Int, draw: Canvas.() -> Unit): Bitmap =
        Bitmap.createBitmap(w.coerceAtLeast(1), h.coerceAtLeast(1), Bitmap.Config.ARGB_8888).apply { Canvas(this).draw() }

    private fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color }
    private fun strokePaint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = max(1f, width); this.color = color
    }

    fun backgroundBitmap(theme: ResolvedWidgetTheme, widthDp: Int, heightDp: Int, density: Float): Bitmap =
        roundRectBitmap(
            fillArgb = if (theme.isTransparentBackground) 0 else theme.backgroundColor,
            gradient = theme.gradientColors, gradientAngle = theme.gradientAngle,
            borderArgb = theme.borderColor, borderDp = theme.borderWidthDp, radiusDp = theme.cornerRadiusDp.toFloat(),
            widthDp = widthDp.coerceIn(120, 420), heightDp = heightDp.coerceIn(80, 420), density = density.coerceIn(1f, 3f),
        )

    fun pillBitmap(
        fillArgb: Int, borderArgb: Int, borderDp: Float, radiusDp: Float,
        widthDp: Int, heightDp: Int, density: Float,
    ): Bitmap = roundRectBitmap(
        fillArgb = fillArgb, borderArgb = borderArgb, borderDp = borderDp, radiusDp = radiusDp,
        widthDp = widthDp.coerceIn(24, 320), heightDp = heightDp.coerceIn(20, 64), density = density.coerceIn(1f, 2.5f),
    )

    private fun roundRectBitmap(
        fillArgb: Int, gradient: List<Int> = emptyList(), gradientAngle: Int = 135,
        borderArgb: Int, borderDp: Float, radiusDp: Float, widthDp: Int, heightDp: Int, density: Float,
    ): Bitmap {
        val w = (widthDp * density).roundToInt()
        val h = (heightDp * density).roundToInt()
        return drawBmp(w, h) {
            val strokePx = borderDp * density
            val rect = RectF(strokePx / 2f, strokePx / 2f, w - strokePx / 2f, h - strokePx / 2f)
            val r = min(radiusDp * density, h / 2f)
            if (gradient.size >= 2) {
                val rad = Math.toRadians(gradientAngle.toDouble())
                val dx = (cos(rad) * w / 2f).toFloat(); val dy = (sin(rad) * h / 2f).toFloat()
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(w / 2f - dx, h / 2f - dy, w / 2f + dx, h / 2f + dy, gradient.toIntArray(), null, Shader.TileMode.CLAMP)
                }
                drawRoundRect(rect, r, r, p)
            } else if (((fillArgb ushr 24) and 0xFF) > 0) {
                drawRoundRect(rect, r, r, fillPaint(fillArgb))
            }
            if (strokePx > 0f && ((borderArgb ushr 24) and 0xFF) > 0) {
                drawRoundRect(rect, r, r, strokePaint(borderArgb, strokePx))
            }
        }
    }

    fun progressBitmap(fraction: Float, fillArgb: Int, trackArgb: Int, widthDp: Int = 220, heightDp: Int = 8, density: Float = 2f): Bitmap {
        val d = density.coerceIn(1f, 2.5f)
        val w = (widthDp.coerceIn(60, 320) * d).roundToInt()
        val h = (heightDp.coerceIn(4, 20) * d).roundToInt()
        return drawBmp(w, h) {
            val r = h / 2f
            drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, fillPaint(trackArgb))
            val c = fraction.coerceIn(0f, 1f)
            if (c > 0f) drawRoundRect(RectF(0f, 0f, min(w.toFloat(), max(h.toFloat(), w * c)), h.toFloat()), r, r, fillPaint(fillArgb))
        }
    }

    fun sparklineBitmap(values: List<Float>, barArgb: Int, trackArgb: Int, widthDp: Int = 220, heightDp: Int = 34, density: Float = 2f): Bitmap {
        val d = density.coerceIn(1f, 2.5f)
        val w = (widthDp.coerceIn(80, 320) * d).roundToInt()
        val h = (heightDp.coerceIn(18, 64) * d).roundToInt()
        return drawBmp(w, h) {
            if (values.isEmpty()) return@drawBmp
            val minV = values.minOrNull() ?: 0f
            val span = ((values.maxOrNull() ?: 1f) - minV).takeIf { it > 0.0001f } ?: 1f
            val gap = max(2f, 2.5f * d)
            val barW = max(2f, (w - gap * (values.size - 1)) / values.size)
            val r = min(barW / 2f, 3f * d)
            val barPaint = fillPaint(barArgb)
            drawRect(0f, h - d, w.toFloat(), h.toFloat(), fillPaint(trackArgb))
            values.forEachIndexed { i, v ->
                val barH = max(3f * d, ((v - minV) / span).coerceIn(0f, 1f) * (h - 3f * d))
                drawRoundRect(RectF(i * (barW + gap), h - barH, i * (barW + gap) + barW, h.toFloat()), r, r, barPaint)
            }
        }
    }

    fun statusDotBitmap(colorArgb: Int, sizeDp: Int = 10, density: Float = 2f): Bitmap {
        val s = (sizeDp * density.coerceIn(1f, 3f)).roundToInt().coerceAtLeast(8)
        return drawBmp(s, s) { drawCircle(s / 2f, s / 2f, s / 2f - 1f, fillPaint(colorArgb)) }
    }

    fun checkboxBitmap(checked: Boolean, accentArgb: Int, borderArgb: Int, sizeDp: Int = 16, density: Float = 2f): Bitmap {
        val d = density.coerceIn(1f, 3f)
        val s = (sizeDp * d).roundToInt().coerceAtLeast(16)
        return drawBmp(s, s) {
            val stroke = max(1.5f, 1.5f * d)
            val rect = RectF(stroke, stroke, s - stroke, s - stroke)
            val r = 4f * d
            if (checked) {
                drawRoundRect(rect, r, r, fillPaint(accentArgb))
                val check = strokePaint(AgentWidgetTheme.contrastOn(accentArgb), max(1.8f, 1.8f * d)).apply {
                    strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                val path = Path().apply { moveTo(s * 0.26f, s * 0.52f); lineTo(s * 0.44f, s * 0.70f); lineTo(s * 0.74f, s * 0.32f) }
                drawPath(path, check)
            } else drawRoundRect(rect, r, r, strokePaint(borderArgb, stroke))
        }
    }

    /** Renders a programmable [AgentWidgetBlock.CanvasBlock] into a crisp Bitmap using [vars]. */
    fun renderCanvas(block: AgentWidgetBlock.CanvasBlock, vars: Map<String, JsonElement>, theme: ResolvedWidgetTheme, density: Float = 2f): Bitmap {
        val d = density.coerceIn(1f, 2.5f)
        val w = (block.width * d).roundToInt().coerceIn(80, 960)
        val h = (block.height * d).roundToInt().coerceIn(48, 720)
        val sx = w / block.width.toFloat(); val sy = h / block.height.toFloat(); val sc = min(sx, sy)
        return drawBmp(w, h) {
            if (block.cornerRadius > 0) {
                clipPath(Path().apply { val r = block.cornerRadius * sc; addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, Path.Direction.CW) })
            }
            val bg = block.background?.let(AgentWidgetTheme::parseColor) ?: if (theme.isTransparentBackground) 0 else theme.surfaceColor
            if (((bg ushr 24) and 0xFF) > 0) drawColor(bg)

            val baseLocals = mapOf("w" to JsonPrimitive(block.width), "h" to JsonPrimitive(block.height))
            var drawn = 0
            fun num(expr: String, loc: Map<String, JsonElement>, def: Double = 0.0) = AgentWidgetEngine.evalDouble(expr, vars, loc, def).toFloat()
            fun col(raw: String?, loc: Map<String, JsonElement>, fb: Int): Int {
                raw ?: return fb
                return AgentWidgetTheme.parseColor(raw)
                    ?: AgentWidgetTheme.parseColor(AgentWidgetEngine.interpolate(raw, vars, loc))
                    ?: AgentWidgetTheme.parseColor(AgentWidgetEngine.toDisplayString(AgentWidgetEngine.eval(raw, vars, loc)))
                    ?: fb
            }
            fun drawAll(shapes: List<AgentWidgetShape>, loc: Map<String, JsonElement>) {
                for (s in shapes) {
                    if (drawn++ >= 160) return
                    if (s.whenExpr != null && !AgentWidgetEngine.evalBool(s.whenExpr!!, vars, loc)) continue
                    when (s) {
                        is AgentWidgetShape.Rect -> {
                            val rw = num(s.w, loc); val rh = num(s.h, loc)
                            if (rw <= 0f || rh <= 0f) continue
                            val rx = num(s.x, loc); val ry = num(s.y, loc)
                            val rect = RectF(rx * sx, ry * sy, (rx + rw) * sx, (ry + rh) * sy)
                            val rad = num(s.radius, loc).coerceAtLeast(0f) * sc
                            if (s.color != null || s.stroke == null) drawRoundRect(rect, rad, rad, fillPaint(col(s.color, loc, theme.accentColor)))
                            if (s.stroke != null) drawRoundRect(rect, rad, rad, strokePaint(col(s.stroke, loc, theme.borderColor), num(s.strokeWidth, loc, 1.0) * sc))
                        }
                        is AgentWidgetShape.Circle -> {
                            val cx = num(s.cx, loc) * sx; val cy = num(s.cy, loc) * sy; val r = max(0.5f, num(s.r, loc) * sc)
                            if (s.color != null || s.stroke == null) drawCircle(cx, cy, r, fillPaint(col(s.color, loc, theme.accentColor)))
                            if (s.stroke != null) drawCircle(cx, cy, r, strokePaint(col(s.stroke, loc, theme.borderColor), num(s.strokeWidth, loc, 1.0) * sc))
                        }
                        is AgentWidgetShape.Line -> {
                            val p = strokePaint(col(s.color, loc, theme.mutedColor), num(s.strokeWidth, loc, 2.0) * sc).apply { strokeCap = Paint.Cap.ROUND }
                            drawLine(num(s.x1, loc) * sx, num(s.y1, loc) * sy, num(s.x2, loc) * sx, num(s.y2, loc) * sy, p)
                        }
                        is AgentWidgetShape.Arc -> {
                            val aw = num(s.w, loc); val ah = num(s.h, loc)
                            if (aw <= 0f || ah <= 0f) continue
                            val ax = num(s.x, loc); val ay = num(s.y, loc)
                            val rect = RectF(ax * sx, ay * sy, (ax + aw) * sx, (ay + ah) * sy)
                            val p = if (s.fill) fillPaint(col(s.color, loc, theme.accentColor))
                            else strokePaint(col(s.color, loc, theme.accentColor), num(s.strokeWidth, loc, 6.0) * sc).apply { strokeCap = Paint.Cap.ROUND }
                            drawArc(rect, num(s.startAngle, loc, -90.0), num(s.sweepAngle, loc, 360.0), s.fill, p)
                        }
                        is AgentWidgetShape.Text -> {
                            val baseTf = when (s.font ?: theme.font) {
                                AgentWidgetTheme.FONT_MONO -> Typeface.MONOSPACE; AgentWidgetTheme.FONT_SERIF -> Typeface.SERIF; else -> Typeface.SANS_SERIF
                            }
                            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = col(s.color, loc, theme.textColor)
                                textSize = num(s.size, loc, 14.0).coerceIn(8f, 64f) * sc
                                textAlign = when (s.align.lowercase(Locale.US)) { "center" -> Paint.Align.CENTER; "end", "right" -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
                                typeface = if (s.bold) Typeface.create(baseTf, Typeface.BOLD) else baseTf
                            }
                            drawText(AgentWidgetEngine.interpolate(s.text, vars, loc), num(s.x, loc) * sx, num(s.y, loc) * sy, p)
                        }
                        is AgentWidgetShape.Repeat -> {
                            val count = num(s.countExpr, loc).toInt().coerceIn(0, AgentWidgetEngine.MAX_REPEAT)
                            val sub = loc.toMutableMap()
                            for (i in 0 until count) {
                                if (drawn >= 160) break
                                sub[s.loopVar] = JsonPrimitive(i)
                                drawAll(s.shapes, sub)
                            }
                        }
                    }
                }
            }
            drawAll(block.shapes, baseLocals)
        }
    }

    fun solidBitmap(colorArgb: Int): Bitmap = drawBmp(4, 2) { drawColor(colorArgb) }

    fun styledText(text: String, font: String? = null, weight: String? = null, strikethrough: Boolean = false): CharSequence {
        val needsFont = font == AgentWidgetTheme.FONT_MONO || font == AgentWidgetTheme.FONT_SERIF
        val style = when (weight?.trim()?.lowercase(Locale.US)) { "bold" -> Typeface.BOLD; "italic" -> Typeface.ITALIC; else -> null }
        if (!needsFont && style == null && !strikethrough) return text
        return SpannableString(text).apply {
            if (needsFont) setSpan(TypefaceSpan(if (font == AgentWidgetTheme.FONT_MONO) "monospace" else "serif"), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (style != null) setSpan(StyleSpan(style), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (strikethrough) setSpan(StrikethroughSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    fun gravityOf(align: String?): Int = when (align?.trim()?.lowercase(Locale.US)) {
        "center" -> Gravity.CENTER_HORIZONTAL; "end", "right" -> Gravity.END; else -> Gravity.START
    }
}
