package app.conduit.android.ui.cards

import android.icu.text.CompactDecimalFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import app.conduit.android.data.trf
import app.conduit.android.proto.CardChart
import app.conduit.android.proto.CardChartKind
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.theme.ConduitColors
import java.math.BigDecimal
import java.math.MathContext
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * A chart Hermes shows: a chart card's, and one inside a composed card, where
 * its values may follow the card's state (iOS `Cards/RichChartView.swift`).
 * Holding a finger on a plot shows the values under it; the screen reader
 * hears them all.
 */

/**
 * The series' and the slices' colours, which the legend's dots match, in an
 * order that keeps neighbours apart. Past them all is one grey.
 */
private val chartPalette = listOf(
    Color(0xFF0A84FF),
    Color(0xFFFF9F0A),
    Color(0xFF40C8E0),
    Color(0xFFFFD60A),
    Color(0xFFFF6482),
    Color(0xFF30D158),
    Color(0xFFBF5AF2),
    Color(0xFFFF453A),
    Color(0xFF5E5CE6),
    Color(0xFF63E6E2),
    Color(0xFFAC8E68),
    Color(0xFF64D2FF),
)

private fun paletteColor(place: Int): Color = chartPalette.getOrElse(place) { Color.Gray }

/** Past this many labels a line has no dot at each value. */
private const val MaxDots = 12

@Composable
internal fun ChartView(chart: CardChart) {
    val slices = chart.kind == CardChartKind.Pie || chart.kind == CardChartKind.Donut
    when {
        // A pie of nothing but zeros has no slices, so it's drawn as bars.
        slices && chart.series.first().values.sum() > 0 -> PieChart(chart)
        chart.kind == CardChartKind.Heatmap -> Heatmap(chart)
        chart.kind == CardChartKind.Scatter && chart.series.size > 1 -> ScatterChart(chart)
        else -> PlotChart(chart)
    }
}

private fun Modifier.spoken(chart: CardChart): Modifier = clearAndSetSemantics { contentDescription = spokenSummary(chart) }

private val axisStyle: TextStyle get() = TextStyle(fontSize = 10.sp, color = ConduitColors.TextSecondary)

@Composable
private fun AxisName(name: String?, modifier: Modifier = Modifier) {
    if (!name.isNullOrEmpty()) Text(name, color = ConduitColors.TextSecondary, fontSize = 10.sp, modifier = modifier)
}

// MARK: - Lines and bars

/** A range is one bar per label, so its two series wear one colour. */
private val CardChart.isOneColor: Boolean get() = series.size == 1 || kind == CardChartKind.Range

private fun seriesColor(chart: CardChart, index: Int): Color = if (chart.isOneColor) ConduitColors.Accent else paletteColor(index)

@Composable
private fun PlotChart(chart: CardChart) {
    val measurer = rememberTextMeasurer()
    Column(Modifier.spoken(chart), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AxisName(chart.unit)
        HeldPlot(chart, 210.dp, across = { width -> plotFrame(chart, measurer, width).let { frame -> chart.labels.indices.map(frame::xOf) } }) {
            drawPlot(chart, measurer)
        }
        if (!chart.isOneColor) Legend(seriesNames(chart).mapIndexed { index, name -> name to seriesColor(chart, index) })
    }
}

/** The values a plot has to reach, zero among them. */
private fun reach(chart: CardChart): List<Double> = when (chart.kind) {
    CardChartKind.Waterfall -> chart.runningTotals.flatMap { it.toList() }
    CardChartKind.Stacked -> chart.labels.indices.flatMap { place ->
        val stack = chart.series.map { it.values[place] }
        listOf(stack.filter { it > 0 }.sum(), stack.filter { it < 0 }.sum())
    }
    else -> chart.series.flatMap { it.values }
} + 0.0

/** A plot's ends with their numbers, and where its labels sit. */
private class PlotFrame(
    val low: Double,
    val high: Double,
    val lowText: TextLayoutResult,
    val highText: TextLayoutResult,
    val left: Float,
    val band: Float,
) {
    fun xOf(place: Int): Float = left + band * (place + 0.5f)
}

private fun Density.plotFrame(chart: CardChart, measurer: TextMeasurer, width: Float): PlotFrame {
    val values = reach(chart)
    val low = values.min()
    val high = values.max().let { if (it == low) low + 1 else it }
    val lowText = axisNumber(low, measurer, width)
    val highText = axisNumber(high, measurer, width)
    val left = axisWidth(width, highText.size.width, if (low == 0.0) 0 else lowText.size.width)
    return PlotFrame(low, high, lowText, highText, left, (width - left) / chart.labels.size)
}

private fun DrawScope.drawPlot(chart: CardChart, measurer: TextMeasurer) {
    val frame = plotFrame(chart, measurer, size.width)
    val (low, high) = frame.low to frame.high
    val (left, band) = frame.left to frame.band
    val top = 8.dp.toPx()
    val bottom = 16.dp.toPx()
    val plotHeight = size.height - top - bottom
    fun yOf(value: Double): Float = top + ((high - value) / (high - low) * plotHeight).toFloat()

    // The axis at zero, and the range's ends.
    drawLine(ConduitColors.TextSecondary.copy(alpha = 0.25f), Offset(left, yOf(0.0)), Offset(size.width, yOf(0.0)), strokeWidth = 1f)
    if (high != 0.0) drawText(frame.highText, topLeft = Offset(0f, top - 4.dp.toPx()))
    if (low != 0.0) drawText(frame.lowText, topLeft = Offset(0f, top + plotHeight - 6.dp.toPx()))

    drawLabels(chart, measurer, left, band, size.height - bottom + 2.dp.toPx())

    fun bar(place: Int, from: Double, to: Double, color: Color, share: Float, corner: Float, side: Int = 0, sides: Int = 1) {
        val width = band * share / sides
        drawRoundRect(
            color = color,
            topLeft = Offset(frame.xOf(place) - band * share / 2 + side * width, min(yOf(from), yOf(to))),
            size = Size(if (sides > 1) width * 0.9f else width, max(abs(yOf(to) - yOf(from)), 1f)),
            cornerRadius = CornerRadius(corner.dp.toPx()),
        )
    }

    fun line(index: Int, isArea: Boolean = false) {
        val color = seriesColor(chart, index)
        val points = chart.series[index].values.mapIndexed { place, value -> Offset(frame.xOf(place), yOf(value)) }
        val path = smoothPath(points)
        if (isArea) {
            val area = smoothPath(points).apply {
                lineTo(points.last().x, yOf(0.0))
                lineTo(points.first().x, yOf(0.0))
                close()
            }
            drawPath(area, color.copy(alpha = if (chart.isOneColor) 0.35f else 0.18f))
        }
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        // A dot at each value while they're few, and where one alone has no line.
        if (points.size <= MaxDots) points.forEach { drawCircle(color, radius = 2.5.dp.toPx(), center = it) }
    }

    when (chart.kind) {
        CardChartKind.Bar, CardChartKind.Pie, CardChartKind.Donut -> chart.series.forEachIndexed { index, series ->
            series.values.forEachIndexed { place, value ->
                bar(place, 0.0, value, seriesColor(chart, index), 0.62f, 4f, index, chart.series.size)
            }
        }
        CardChartKind.Stacked -> chart.labels.indices.forEach { place ->
            var up = 0.0
            var down = 0.0
            chart.series.forEachIndexed { index, series ->
                val value = series.values[place]
                val from = if (value < 0) down else up
                if (value != 0.0) bar(place, from, from + value, seriesColor(chart, index), 0.62f, 2f)
                if (value < 0) down += value else up += value
            }
        }
        CardChartKind.Range -> chart.labels.indices.forEach { place ->
            bar(place, chart.series.first().values[place], chart.series.last().values[place], ConduitColors.Accent, 0.35f, 5f)
        }
        CardChartKind.Waterfall -> chart.runningTotals.forEachIndexed { place, (from, to) ->
            bar(place, from, to, paletteColor(if (to < from) 1 else 0), 0.6f, 3f)
        }
        CardChartKind.Combo -> {
            chart.series.first().values.forEachIndexed { place, value -> bar(place, 0.0, value, seriesColor(chart, 0), 0.62f, 2f) }
            for (index in 1..chart.series.lastIndex) line(index)
        }
        CardChartKind.Area -> chart.series.indices.forEach { line(it, isArea = true) }
        CardChartKind.Line -> chart.series.indices.forEach { line(it) }
        CardChartKind.Histogram, CardChartKind.Scatter, CardChartKind.Heatmap ->
            chart.series.first().values.forEachIndexed { place, value -> bar(place, 0.0, value, ConduitColors.Accent, 0.96f, 0f) }
    }
}

/** The most of a plot's width its axis numbers take. */
private const val AxisShare = 0.4f

/** A number beside or under a plot: made short ("1.2M"), then small, where the whole of it leaves the plot too little room. Never cut. */
private fun Density.axisNumber(value: Double, measurer: TextMeasurer, width: Float): TextLayoutResult {
    val room = width * AxisShare - 6.dp.toPx()
    fun text(words: String, style: TextStyle = axisStyle) = measurer.measure(AnnotatedString(words), style, softWrap = false)
    val whole = text(formatNumber(value))
    if (whole.size.width <= room) return whole
    val words = shortNumber(value)
    val short = text(words)
    if (short.size.width <= room) return short
    return text(words, axisStyle.copy(fontSize = axisStyle.fontSize * (room / short.size.width).coerceAtLeast(0.5f)))
}

/** Where a plot starts, right of its axis numbers. */
private fun Density.axisWidth(width: Float, vararg numbers: Int): Float =
    max(numbers.max() + 6.dp.toPx(), min(34.dp.toPx(), width * AxisShare))

/** The labels under a plot: every one, or as many as there's room for. */
private fun DrawScope.drawLabels(chart: CardChart, measurer: TextMeasurer, left: Float, band: Float, y: Float) {
    val step = max(1, (chart.labels.size + 7) / 8)
    for (place in chart.labels.indices step step) {
        val room = (band * step - 4.dp.toPx()).toInt().coerceAtLeast(1)
        val label = measurer.measure(
            AnnotatedString(chart.labels[place]), axisStyle,
            overflow = TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = room),
        )
        val x = left + band * (place + 0.5f) - label.size.width / 2f
        drawText(label, topLeft = Offset(x.coerceIn(left, max(left, size.width - label.size.width)), y))
    }
}

/** Each series' name as the legend shows it, told apart when two have the same. */
private fun seriesNames(chart: CardChart): List<String> {
    val seen = mutableSetOf<String>()
    return chart.series.mapIndexed { place, series ->
        val given = series.name ?: "${place + 1}"
        var name = given
        var number = place + 1
        while (!seen.add(name)) name = "$given (${number++})"
        name
    }
}

@Composable
private fun Dot(color: Color) {
    Box(
        Modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(names: List<Pair<String, Color>>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        names.forEach { (name, color) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Dot(color)
                Text(name, color = ConduitColors.TextSecondary, fontSize = 11.sp)
            }
        }
    }
}

// MARK: - What a finger holds

/**
 * A plot that shows the values under a finger held on it, which can then
 * move along (iOS `chartXSelection`). [across] is where each value sits in a
 * plot of a width; [draw] is told the places held, which a scatter's points
 * can share.
 */
@Composable
private fun HeldPlot(chart: CardChart, height: Dp, across: Density.(width: Float) -> List<Float>, draw: DrawScope.(held: List<Int>) -> Unit) {
    var held by remember(chart) { mutableStateOf<Held?>(null) }
    val view = LocalView.current
    Box {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .pointerInput(chart) {
                    fun hold(x: Float) {
                        val places = across(size.width.toFloat())
                        val near = places.minBy { abs(it - x) }
                        held = Held(places.indices.filter { places[it] == near }, near)
                    }
                    awaitEachGesture {
                        // Taken here, or the hold would open the message's menu too. A scroll still starts.
                        val down = awaitFirstDown().also { it.consume() }
                        val start = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                        Haptics.longPress(view)
                        try {
                            hold(start.position.x)
                            drag(start.id) {
                                it.consume()
                                hold(it.position.x)
                            }
                        } finally {
                            held = null
                        }
                    }
                },
        ) {
            draw(held?.places.orEmpty())
            held?.let { drawLine(ConduitColors.TextSecondary.copy(alpha = 0.6f), Offset(it.x, 0f), Offset(it.x, size.height - 16.dp.toPx()), strokeWidth = 1.dp.toPx()) }
        }
        held?.let { now -> Popup(remember(now.x) { AboveFinger(now.x) }) { Readout(chart, now.places) } }
    }
}

private class Held(val places: List<Int>, val x: Float)

/** Over the plot, centred on the line and inside the window; at the window's top where there's no room over it. */
private class AboveFinger(private val x: Float) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset =
        IntOffset(
            (anchorBounds.left + x.toInt() - popupContentSize.width / 2).coerceIn(0, max(0, windowSize.width - popupContentSize.width)),
            max(0, anchorBounds.top - popupContentSize.height),
        )
}

/** The values at a label, or at the first few a scatter has there. */
@Composable
private fun Readout(chart: CardChart, places: List<Int>) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .widthIn(max = 280.dp)
            .background(ConduitColors.SurfaceVariant, shape)
            .border(1.dp, ConduitColors.GlassBorder, shape)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        places.take(4).forEach { ValuesAt(chart, it) }
        if (places.size > 4) ReadoutText(trf("%s more", places.size - 4))
    }
}

@Composable
private fun ValuesAt(chart: CardChart, place: Int) {
    val names = seriesNames(chart)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ReadoutText(chart.labels[place])
        chart.series.forEachIndexed { index, series ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                heldColor(chart, index)?.let { Dot(it) }
                if (names.size > 1) ReadoutText(names[index], Modifier.weight(1f, fill = false))
                Text(written(series.values[place], chart), color = ConduitColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (chart.kind == CardChartKind.Waterfall) ReadoutText("= " + written(chart.runningTotals[place].second, chart))
    }
}

@Composable
private fun ReadoutText(text: String, modifier: Modifier = Modifier) =
    Text(text, color = ConduitColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)

/** The colour a series wears in its plot, where more than one is told apart. */
private fun heldColor(chart: CardChart, index: Int): Color? = when {
    chart.kind == CardChartKind.Heatmap -> null
    chart.kind == CardChartKind.Scatter && chart.series.size > 1 -> if (index == 0 || chart.series.size == 2) null else paletteColor(index - 1)
    else -> if (chart.isOneColor) null else paletteColor(index)
}

// MARK: - Scatter

/** The first series across, the others up. */
@Composable
private fun ScatterChart(chart: CardChart) {
    val measurer = rememberTextMeasurer()
    val isOne = chart.series.size == 2
    fun color(index: Int): Color = if (isOne) ConduitColors.Accent else paletteColor(index)
    Column(Modifier.spoken(chart), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AxisName(listOfNotNull(chart.series[1].name.takeIf { isOne }, chart.unit).joinToString(", "))
        HeldPlot(chart, 210.dp, across = { width -> scatterFrame(chart, measurer, width).let { frame -> chart.series[0].values.map(frame::xOf) } }) { held ->
            val frame = scatterFrame(chart, measurer, size.width)
            val left = frame.left
            val inset = 8.dp.toPx()
            val floor = size.height - 16.dp.toPx()
            val line = ConduitColors.TextSecondary.copy(alpha = 0.25f)
            drawLine(line, Offset(left, floor), Offset(size.width, floor), strokeWidth = 1f)
            drawLine(line, Offset(left, 0f), Offset(left, floor), strokeWidth = 1f)
            drawText(frame.highText, topLeft = Offset(0f, inset - frame.highText.size.height / 2f))
            drawText(frame.lowText, topLeft = Offset(0f, floor - inset - frame.lowText.size.height / 2f))
            val startText = axisNumber(frame.across.low, measurer, size.width)
            val endText = axisNumber(frame.across.high, measurer, size.width)
            drawText(startText, topLeft = Offset(left, floor + 2.dp.toPx()))
            drawText(endText, topLeft = Offset(size.width - endText.size.width, floor + 2.dp.toPx()))
            chart.series.drop(1).forEachIndexed { index, series ->
                series.values.forEachIndexed { place, value ->
                    val y = floor - inset - frame.up.part(value) * (floor - inset * 2)
                    val radius = if (place in held) 5.5.dp else 4.dp
                    drawCircle(color(index), radius = radius.toPx(), center = Offset(frame.xOf(chart.series[0].values[place]), y))
                }
            }
        }
        AxisName(chart.series[0].name, Modifier.align(Alignment.CenterHorizontally))
        if (!isOne) Legend(seriesNames(chart).drop(1).mapIndexed { index, name -> name to color(index) })
    }
}

/** A scatter's ends with the numbers beside it, and where a value across sits. */
private class ScatterFrame(
    val across: Ends,
    val up: Ends,
    val lowText: TextLayoutResult,
    val highText: TextLayoutResult,
    val left: Float,
    private val inset: Float,
    private val width: Float,
) {
    fun xOf(value: Double): Float = left + inset + across.part(value) * (width - left - inset * 2)
}

private fun Density.scatterFrame(chart: CardChart, measurer: TextMeasurer, width: Float): ScatterFrame {
    val up = Ends(chart.series.drop(1).flatMap { it.values })
    val lowText = axisNumber(up.low, measurer, width)
    val highText = axisNumber(up.high, measurer, width)
    val left = axisWidth(width, lowText.size.width, highText.size.width)
    return ScatterFrame(Ends(chart.series[0].values), up, lowText, highText, left, 8.dp.toPx(), width)
}

/** Where some values start and end, and how far between a value is. One value alone sits in the middle. */
private class Ends(values: List<Double>) {
    val low = values.min()
    val high = values.max()

    fun part(value: Double): Float = if (high > low) ((value - low) / (high - low)).toFloat() else 0.5f
}

// MARK: - Heatmap

/** A row for each series, stronger where there's more. */
@Composable
private fun Heatmap(chart: CardChart) {
    val measurer = rememberTextMeasurer()
    val ends = Ends(chart.series.flatMap { it.values })
    // One row alone needs no number.
    val rows = if (chart.series.size > 1) seriesNames(chart) else listOf(chart.series.first().name.orEmpty())
    Column(Modifier.spoken(chart), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        fun names(width: Float) = rows.map {
            measurer.measure(
                AnnotatedString(it), axisStyle,
                overflow = TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = (width * 0.3f).toInt()),
            )
        }
        fun Density.left(names: List<TextLayoutResult>): Float = names.maxOf { it.size.width }.let { if (it == 0) 0f else it + 6.dp.toPx() }
        HeldPlot(
            chart, (26 * chart.series.size + 18).dp,
            across = { width ->
                val left = left(names(width))
                chart.labels.indices.map { left + (width - left) / chart.labels.size * (it + 0.5f) }
            },
        ) {
            val names = names(size.width)
            val left = left(names)
            val band = (size.width - left) / chart.labels.size
            val height = 26.dp.toPx()
            chart.series.forEachIndexed { row, series ->
                drawText(names[row], topLeft = Offset(0f, height * (row + 0.5f) - names[row].size.height / 2f))
                series.values.forEachIndexed { place, value ->
                    val strength = if (ends.high > ends.low) 0.08f + 0.92f * ends.part(value) else 0.6f
                    drawRoundRect(
                        color = ConduitColors.Accent.copy(alpha = strength),
                        topLeft = Offset(left + band * (place + 0.03f), height * (row + 0.05f)),
                        size = Size(band * 0.94f, height * 0.9f),
                        cornerRadius = CornerRadius(3.dp.toPx()),
                    )
                }
            }
            drawLabels(chart, measurer, left, band, height * chart.series.size + 3.dp.toPx())
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AxisName(written(ends.low, chart))
            Box(
                Modifier
                    .width(60.dp)
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(Brush.horizontalGradient(listOf(ConduitColors.Accent.copy(alpha = 0.08f), ConduitColors.Accent))),
            )
            AxisName(written(ends.high, chart))
        }
    }
}

// MARK: - Pie and donut

/** Narrower than this, as in a grid's cell, a pie's names go under it. */
private val PieRowWidth = 260.dp

@Composable
private fun PieChart(chart: CardChart) {
    BoxWithConstraints(Modifier.fillMaxWidth().spoken(chart)) {
        val size = min(150.dp, maxWidth)
        if (maxWidth < PieRowWidth) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Slices(chart, Modifier.size(size).align(Alignment.CenterHorizontally))
                SliceNames(chart, Modifier.fillMaxWidth())
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Slices(chart, Modifier.size(size))
                SliceNames(chart, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Slices(chart: CardChart, modifier: Modifier) {
    val values = chart.series.first().values
    val total = values.sum()
    Canvas(modifier) {
        val ring = size.minDimension * 0.21f
        val isDonut = chart.kind == CardChartKind.Donut
        // One slice that is everything has no neighbour to stand apart from.
        val gap = if (values.any { it == total }) 0f else 1.5f
        var start = -90f
        values.forEachIndexed { index, value ->
            val sweep = (value / total * 360).toFloat()
            if (value > 0) {
                val inset = if (isDonut) ring / 2 else 0f
                drawArc(
                    color = paletteColor(index),
                    startAngle = start + gap / 2,
                    sweepAngle = max(sweep - gap, 0.5f),
                    useCenter = !isDonut,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2, size.height - inset * 2),
                    style = if (isDonut) Stroke(width = ring) else Fill,
                )
            }
            start += sweep
        }
    }
}

@Composable
private fun SliceNames(chart: CardChart, modifier: Modifier) {
    val values = chart.series.first().values
    val total = values.sum()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        chart.labels.zip(values).forEachIndexed { index, (label, value) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(paletteColor(index)),
                )
                Text(
                    text = label,
                    color = ConduitColors.TextPrimary,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = percentOf(value, total),
                    color = ConduitColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

// MARK: - Words

/** Every series' values with their labels, for the screen reader (`spokenSummary`). */
private fun spokenSummary(chart: CardChart): String =
    chart.series.joinToString("; ") { series ->
        val values = chart.labels.zip(series.values).joinToString(", ") { (label, value) -> "$label ${written(value, chart)}" }
        series.name?.let { "$it: $values" } ?: values
    }

private fun written(value: Double, chart: CardChart): String = formatNumber(value) + chart.unit?.let { " $it" }.orEmpty()

/** Four decimals at most, or three digits where they'd all be zeros, as a power of ten ("1.5E-20") past what fifteen decimals hold. */
private fun formatNumber(value: Double): String {
    if (value != 0.0 && abs(value) < 1e-12) return DecimalFormat("0.##E0", DecimalFormatSymbols.getInstance(Locale.getDefault())).format(value)
    val format = NumberFormat.getNumberInstance(Locale.getDefault())
    val isTiny = value != 0.0 && abs(value) < 0.0001
    format.maximumFractionDigits = if (isTiny) 15 else 4
    return format.format(if (isTiny) BigDecimal(value).round(MathContext(3)) else value)
}

/** Two or three digits: "1.2M", or a power of ten where it's tiny. */
private fun shortNumber(value: Double): String =
    if (abs(value) < 0.0001) {
        DecimalFormat("0.#E0", DecimalFormatSymbols.getInstance(Locale.getDefault())).format(value)
    } else {
        CompactDecimalFormat.getInstance(Locale.getDefault(), CompactDecimalFormat.CompactStyle.SHORT).format(value)
    }

private fun percentOf(value: Double, total: Double): String =
    String.format(Locale.getDefault(), "%.0f%%", value / total * 100)
