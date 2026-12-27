package app.conduit.android.launch

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import app.conduit.android.R
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic

internal class AgentWidgetColors(context: Context, colors: Map<String, String>) {
    companion object {
        fun palette(context: Context, colors: Map<String, String>, picture: Boolean): AgentWidgetColors? = when {
            colors.isNotEmpty() -> AgentWidgetColors(context, colors)
            picture -> AgentWidgetColors(context, mapOf("background" to "#0B1526", "text" to "#FFFFFF", "accent" to "#F8CA80"))
            else -> null
        }
    }

    fun ink(fill: Int) = if (ColorUtils.calculateLuminance(fill) > 0.179) Color.BLACK else Color.WHITE

    val background = colors["background"]?.let(Color::parseColor) ?: context.getColor(R.color.widget_agent_surface)
    val text = (colors["text"]?.let(Color::parseColor) ?: context.getColor(R.color.widget_agent_text))
        .takeIf { ColorUtils.calculateContrast(it, background) >= 4.5 } ?: ink(background)
    val secondary = ColorUtils.blendARGB(text, background, 0.20f)
        .takeIf { ColorUtils.calculateContrast(it, background) >= 4.5 } ?: text
    val accent = colors["accent"]?.let(Color::parseColor) ?: context.getColor(R.color.widget_agent_accent)
    val quote = (colors["quote"]?.let(Color::parseColor) ?: text)
        .takeIf { ColorUtils.calculateContrast(it, background) >= 4.6 } ?: text
    val button = colors["button"]?.let(Color::parseColor) ?: ColorUtils.blendARGB(background, text, 0.16f)

    fun status(old: Boolean): Int {
        val contrast = ink(background)
        val tint = if (old) Color.rgb(255, 179, 46) else ColorUtils.blendARGB(text, background, 0.36f)
        for (step in 0..10) {
            val color = ColorUtils.blendARGB(tint, contrast, step / 10f)
            if (ColorUtils.calculateContrast(color, background) >= 4.5) return color
        }
        return contrast
    }

    fun backing(ink: Int, sample: Int): Int = ColorUtils.compositeColors(sample, background)
        .takeIf { ColorUtils.calculateContrast(ink, it) >= 4.5 } ?: background

    /** Minimum tint over this part of the picture for both sizes of text. */
    fun overlay(sample: Int): Int {
        val pixel = ColorUtils.compositeColors(sample, background)
        fun readable(alpha: Int): Boolean {
            val behind = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(background, alpha), pixel)
            return ColorUtils.calculateContrast(text, behind) >= 4.6 &&
                ColorUtils.calculateContrast(secondary, behind) >= 4.6 &&
                (quote == text || ColorUtils.calculateContrast(quote, behind) >= 4.6)
        }
        if (readable(0)) return Color.TRANSPARENT
        var low = 0
        var high = 255
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (readable(mid)) high = mid else low = mid
        }
        // Leave a rounding step for the canvas's premultiplied colours.
        return ColorUtils.setAlphaComponent(background, (high + 2).coerceAtMost(255))
    }

    fun action(views: RemoteViews, id: Int, primary: Boolean = false) = with(views) {
        val fill = if (primary) accent else button
        if (Build.VERSION.SDK_INT >= 31) {
            setColorStateList(id, "setBackgroundTintList", ColorStateList.valueOf(fill))
        } else {
            val image = when (id) {
                R.id.agent_repeat_first -> R.id.agent_repeat_first_fill
                R.id.agent_repeat_second -> R.id.agent_repeat_second_fill
                R.id.agent_button_label -> R.id.agent_button_label_fill
                R.id.agent_counter_minus -> R.id.agent_counter_minus_fill
                R.id.agent_counter_plus -> R.id.agent_counter_plus_fill
                R.id.agent_input_hint -> R.id.agent_input_hint_fill
                else -> R.id.widget_agent_chat_fill
            }
            setInt(id, "setBackgroundResource", 0)
            setViewVisibility(image, View.VISIBLE)
            setInt(image, "setColorFilter", fill)
        }
        if (id == R.id.widget_agent_chat) setInt(id, "setColorFilter", ink(fill)) else setTextColor(id, ink(fill))
    }

    // All placements share the same strips for this redraw.
    private val bars = mutableMapOf<Float, Bitmap>()

    fun apply(views: RemoteViews, block: AgentWidgetBlock, drawBar: Boolean) = with(views) {
        fun main(vararg ids: Int) = ids.forEach { setTextColor(it, text) }
        fun note(vararg ids: Int) = ids.forEach { setTextColor(it, secondary) }
        fun action(id: Int, primary: Boolean = false) = action(views, id, primary)
        when (block) {
            is AgentWidgetBlock.Text -> {
                main(R.id.agent_text_value, R.id.agent_headline)
                setTextColor(R.id.agent_text_quote, quote)
                note(R.id.agent_text_label)
            }
            is AgentWidgetBlock.Repeat -> {
                main(R.id.agent_repeat_text, R.id.agent_repeat_heading, R.id.agent_headline)
                note(R.id.agent_repeat_caption, R.id.agent_repeat_subtitle)
                block.buttons.forEachIndexed { i, b -> action(if (i == 0) R.id.agent_repeat_first else R.id.agent_repeat_second, b.primary) }
            }
            is AgentWidgetBlock.Button -> {
                if (block.action is app.conduit.android.data.AgentWidgetAction.Page) action(R.id.agent_repeat_first, block.primary)
                else {
                    action(R.id.agent_button_label, block.primary)
                    note(R.id.agent_button_result)
                }
            }
            is AgentWidgetBlock.ListBlock -> {
                main(R.id.agent_list_items)
                note(R.id.agent_list_label)
            }
            is AgentWidgetBlock.Stat -> {
                main(R.id.agent_stat_value, R.id.agent_stat_delta)
                note(R.id.agent_stat_label, R.id.agent_stat_caption, R.id.agent_stat_unit)
            }
            is AgentWidgetBlock.Progress -> {
                main(R.id.agent_progress_percent)
                note(R.id.agent_progress_label, R.id.agent_progress_caption, R.id.agent_progress_start, R.id.agent_progress_end)
                if (!drawBar) return@with
                // ProgressBar tint is unavailable to older launchers.
                val fraction = (AgentWidgetLogic.fraction(block) ?: 0.0).toFloat()
                val bar = bars.getOrPut(fraction) {
                    val image = Bitmap.createBitmap(300, 8, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(image)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                    paint.color = button
                    canvas.drawRoundRect(0f, 0f, 300f, 8f, 4f, 4f, paint)
                    paint.color = accent
                    canvas.drawRoundRect(0f, 0f, 300f * fraction, 8f, 4f, 4f, paint)
                    image
                }
                setViewVisibility(R.id.agent_progress_bar, View.GONE)
                setViewVisibility(R.id.agent_progress_color, View.VISIBLE)
                setImageViewBitmap(R.id.agent_progress_color, bar)
            }
            is AgentWidgetBlock.Chart -> {
                note(R.id.agent_chart_label, R.id.agent_chart_caption)
                setInt(R.id.agent_chart_image, "setColorFilter", accent)
            }
            is AgentWidgetBlock.Counter -> {
                main(R.id.agent_counter_label, R.id.agent_counter_value)
                action(R.id.agent_counter_minus)
                action(R.id.agent_counter_plus)
            }
            is AgentWidgetBlock.Input -> action(R.id.agent_input_hint)
            // A badge's own fill keeps its text readable on any background. A countdown is drawn as text.
            is AgentWidgetBlock.Badge, is AgentWidgetBlock.Countdown -> Unit
        }
    }
}
