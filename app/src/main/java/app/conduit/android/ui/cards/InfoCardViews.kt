package app.conduit.android.ui.cards

import app.conduit.android.data.tr
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.rememberTextMeasurer
import app.conduit.android.proto.CardChart
import app.conduit.android.proto.CardChartKind
import app.conduit.android.proto.CardOption
import app.conduit.android.proto.CardStat
import app.conduit.android.proto.CardStatTone
import app.conduit.android.proto.CardStatTrend
import app.conduit.android.proto.CardStep
import app.conduit.android.proto.CardWeather
import app.conduit.android.proto.CardWeatherCondition
import app.conduit.android.proto.CardWeatherDay
import app.conduit.android.proto.CardWeatherHour
import app.conduit.android.proto.CardWeatherNow
import app.conduit.android.proto.ChartCard
import app.conduit.android.proto.ComparisonCard
import app.conduit.android.proto.StatsCard
import app.conduit.android.proto.StepsCard
import app.conduit.android.proto.WeatherCard
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * How the information cards look (iOS `Conduit/Cards/RichInfoCardViews.swift`):
 * stats with sparklines, a chart drawn with Compose Canvas in place of Swift
 * Charts, a forecast, a comparison and steps. Every card sits on the shared
 * 22 dp surface and ends by saying where its information is from.
 */

// MARK: - Stats (`RichStatsCard`, RichInfoCardViews.swift:78-130)

@Composable
fun StatsCardView(card: StatsCard) {
    CardFrame(title = card.title, source = card.source) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // Two columns from two stats up, one column for a single stat.
            if (card.stats.size > 1) {
                card.stats.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        pair.forEach { stat ->
                            Box(Modifier.weight(1f)) { StatTile(stat) }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
                card.stats.forEach { StatTile(it) }
            }
        }
    }
}

@Composable
private fun StatTile(stat: CardStat) {
    val toneColor = when (stat.tone) {
        CardStatTone.Good -> ConduitColors.Success
        CardStatTone.Bad -> BadTone
        CardStatTone.Neutral -> ConduitColors.TextSecondary
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = tr(stat.label),
            color = ConduitColors.TextSecondary,
            fontSize = 12.sp,
        )
        Text(
            text = stat.value,
            color = ConduitColors.TextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        if (stat.change != null || stat.trend != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                stat.trend?.let { trend ->
                    Icon(
                        imageVector = trendIcon(trend),
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = toneColor,
                    )
                }
                stat.change?.let { change ->
                    Text(
                        text = change,
                        color = toneColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        stat.detail?.let { detail ->
            Text(text = tr(detail), color = ConduitColors.TextSecondary, fontSize = 12.sp)
        }
        if (stat.spark.isNotEmpty()) {
            Sparkline(
                values = stat.spark,
                color = if (stat.tone == CardStatTone.Neutral) ConduitColors.Accent else toneColor,
            )
        }
    }
}

private fun trendIcon(trend: CardStatTrend) = when (trend) {
    CardStatTrend.Up -> ConduitIcons.ArrowUpRight
    CardStatTrend.Down -> ConduitIcons.ArrowDownRight
    CardStatTrend.Flat -> ConduitIcons.ArrowRight
}

/** Recent values as a small line, smooth in place of Swift Charts' catmullRom (`RichSparkline`). */
@Composable
private fun Sparkline(values: List<Double>, color: Color) {
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(28.dp),
    ) {
        if (values.size < 2) return@Canvas
        val low = values.min()
        val high = values.max()
        val span = (high - low).takeIf { it > 0 } ?: 1.0
        val inset = 2.dp.toPx()
        val points = values.mapIndexed { index, value ->
            Offset(
                x = index.toFloat() / (values.size - 1) * size.width,
                y = inset + (1 - ((value - low) / span)).toFloat() * (size.height - inset * 2),
            )
        }
        drawPath(
            path = smoothPath(points),
            color = color,
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/** A smooth path through `points`, as a catmullRom line is drawn. */
private fun smoothPath(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points[0].x, points[0].y)
    for (index in 0 until points.lastIndex) {
        val p0 = points.getOrElse(index - 1) { points[index] }
        val p1 = points[index]
        val p2 = points[index + 1]
        val p3 = points.getOrElse(index + 2) { points[index + 1] }
        path.cubicTo(
            p1.x + (p2.x - p0.x) / 6f,
            p1.y + (p2.y - p0.y) / 6f,
            p2.x - (p3.x - p1.x) / 6f,
            p2.y - (p3.y - p1.y) / 6f,
            p2.x,
            p2.y,
        )
    }
    return path
}

// MARK: - Chart (`RichChartCard`, RichInfoCardViews.swift:171-352)

@Composable
fun ChartCardView(card: ChartCard) {
    CardFrame(title = card.title, source = card.source) {
        ChartView(card.chart)
    }
}

/** The chart's slices' colours, which the legend's dots match (`RichChartView.palette`). */
private val chartPalette = listOf(
    Color(0xFF0A84FF),
    Color(0xFF30D158),
    Color(0xFFFF9F0A),
    Color(0xFFBF5AF2),
    Color(0xFFFF453A),
    Color(0xFF40C8E0),
    Color(0xFFFFD60A),
    Color(0xFFFF6482),
    Color(0xFF5E5CE6),
    Color(0xFF63E6E2),
    Color(0xFFAC8E68),
    Color(0xFF64D2FF),
)

@Composable
private fun ChartView(chart: CardChart) {
    val total = chart.series.firstOrNull()?.values?.sum() ?: 0.0
    // A pie of nothing but zeros has no slices, so it's drawn as bars.
    if (chart.kind == CardChartKind.Pie && total > 0) {
        PieChart(chart)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PlotCanvas(chart)
            if (chart.series.size > 1) Legend(chart)
        }
    }
}

@Composable
private fun PlotCanvas(chart: CardChart) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(fontSize = 10.sp, color = ConduitColors.TextSecondary)
    Column(modifier = Modifier.semantics { contentDescription = spokenSummary(chart) }) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(210.dp),
        ) {
            val values = chart.series.flatMap { it.values }
            val minValue = minOf(0.0, values.minOrNull() ?: 0.0)
            var maxValue = maxOf(0.0, values.maxOrNull() ?: 0.0)
            if (maxValue == minValue) maxValue = minValue + 1
            val left = 34.dp.toPx()
            val top = 8.dp.toPx()
            val bottom = 16.dp.toPx()
            val plotWidth = size.width - left
            val plotHeight = size.height - top - bottom
            fun yOf(value: Double): Float =
                top + plotHeight - ((value - minValue) / (maxValue - minValue) * plotHeight).toFloat()

            // The axis at zero, and the range's ends.
            drawLine(
                color = ConduitColors.TextSecondary.copy(alpha = 0.25f),
                start = Offset(left, yOf(0.0)),
                end = Offset(size.width, yOf(0.0)),
                strokeWidth = 1f,
            )
            drawText(measurer, axisLabel(maxValue), Offset(0f, top - 4.dp.toPx()), labelStyle)
            if (minValue != 0.0) {
                drawText(measurer, axisLabel(minValue), Offset(0f, top + plotHeight - 6.dp.toPx()), labelStyle)
            }

            val count = chart.labels.size
            val bandWidth = plotWidth / count
            fun xOf(index: Int): Float = left + bandWidth * (index + 0.5f)

            // X labels, thinned out when there are many.
            val step = if (count <= 8) 1 else ceil(count / 6.0).toInt()
            chart.labels.forEachIndexed { index, label ->
                if (index % step != 0 && index != chart.labels.lastIndex) return@forEachIndexed
                val layout = measurer.measure(AnnotatedString(label), labelStyle)
                val x = (xOf(index) - layout.size.width / 2f).coerceIn(left, size.width - layout.size.width)
                drawText(layout, topLeft = Offset(x, size.height - bottom + 2.dp.toPx()))
            }

            when (chart.kind) {
                CardChartKind.Bar, CardChartKind.Pie -> {
                    val barWidth = bandWidth * 0.62f / chart.series.size
                    chart.series.forEachIndexed { seriesIndex, series ->
                        val color = seriesColor(chart, seriesIndex)
                        series.values.forEachIndexed { index, value ->
                            val startX = xOf(index) - bandWidth * 0.31f + seriesIndex * barWidth
                            val topY = yOf(value)
                            val zeroY = yOf(0.0)
                            drawRoundRect(
                                color = color,
                                topLeft = Offset(startX, min(topY, zeroY)),
                                size = Size(barWidth * 0.9f, max(kotlin.math.abs(zeroY - topY), 1f)),
                                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                            )
                        }
                    }
                }
                CardChartKind.Area -> {
                    chart.series.forEachIndexed { seriesIndex, series ->
                        val color = seriesColor(chart, seriesIndex)
                        val points = series.values.mapIndexed { index, value -> Offset(xOf(index), yOf(value)) }
                        if (points.isEmpty()) return@forEachIndexed
                        val area = smoothPath(points).apply {
                            lineTo(points.last().x, yOf(0.0))
                            lineTo(points.first().x, yOf(0.0))
                            close()
                        }
                        drawPath(area, color = color.copy(alpha = if (chart.series.size == 1) 0.35f else 0.18f))
                        drawPath(
                            path = smoothPath(points),
                            color = color,
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                CardChartKind.Line -> {
                    chart.series.forEachIndexed { seriesIndex, series ->
                        val color = seriesColor(chart, seriesIndex)
                        val points = series.values.mapIndexed { index, value -> Offset(xOf(index), yOf(value)) }
                        drawPath(
                            path = smoothPath(points),
                            color = color,
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                        points.forEach { point -> drawCircle(color = color, radius = 2.5.dp.toPx(), center = point) }
                    }
                }
            }
        }
    }
}

private fun seriesColor(chart: CardChart, index: Int): Color =
    if (chart.series.size == 1) ConduitColors.Accent else chartPalette[index % chartPalette.size]

@Composable
private fun Legend(chart: CardChart) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        chart.series.forEachIndexed { index, series ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(seriesColor(chart, index)),
                )
                Text(
                    text = series.name ?: (index + 1).toString(),
                    color = ConduitColors.TextSecondary,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun PieChart(chart: CardChart) {
    val values = chart.series.firstOrNull()?.values ?: return
    val total = values.sum()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = spokenSummary(chart) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Canvas(Modifier.size(150.dp)) {
            var start = -90f
            values.forEachIndexed { index, value ->
                val sweep = (value / total * 360).toFloat()
                drawArc(
                    color = chartPalette[index % chartPalette.size],
                    startAngle = start + 0.75f,
                    sweepAngle = max(sweep - 1.5f, 0.5f),
                    useCenter = false,
                    style = Stroke(width = size.minDimension * 0.21f),
                )
                start += sweep
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            chart.labels.zip(values).forEachIndexed { index, slice ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(chartPalette[index % chartPalette.size]),
                    )
                    Text(
                        text = slice.first,
                        color = ConduitColors.TextPrimary,
                        fontSize = 12.sp,
                        maxLines = 2,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = percentOf(slice.second, total),
                        color = ConduitColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/** Every series' values with their labels, for the screen reader (`spokenSummary`). */
private fun spokenSummary(chart: CardChart): String {
    val unit = chart.unit?.let { " $it" } ?: ""
    return chart.series.joinToString("; ") { series ->
        val values = chart.labels.zip(series.values)
            .joinToString(", ") { (label, value) -> "$label ${formatNumber(value)}$unit" }
        series.name?.let { "$it: $values" } ?: values
    }
}

private fun axisLabel(value: Double): String = formatNumber(value)

private fun formatNumber(value: Double): String {
    val format = NumberFormat.getNumberInstance(Locale.getDefault())
    format.maximumFractionDigits = 2
    return format.format(value)
}

private fun percentOf(value: Double, total: Double): String =
    String.format(Locale.getDefault(), "%.0f%%", value / total * 100)

private const val BadToneValue = 0xFFEF5B5B
private val BadTone = Color(BadToneValue)

// MARK: - Weather (`RichWeatherCard`, RichInfoCardViews.swift:358-586)

@Composable
fun WeatherCardView(card: WeatherCard) {
    val weather = card.weather
    CardFrame(title = card.title, source = card.source) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            weather.now?.let { now ->
                WeatherNowRow(now = now, place = weather.place, unit = weather.unit)
            } ?: weather.place?.let { place ->
                Text(
                    text = place,
                    color = ConduitColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (weather.hours.isNotEmpty()) WeatherHours(weather.hours)
            if (weather.days.isNotEmpty()) WeatherDays(weather.days, weather.unit)
        }
    }
}

@Composable
private fun WeatherNowRow(now: CardWeatherNow, place: String?, unit: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        WeatherConditionIcon(condition = now.condition, modifier = Modifier.size(36.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            place?.let {
                Text(it, color = ConduitColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = degrees(now.temp) + unit,
                    color = ConduitColors.TextPrimary,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = conditionName(now.condition),
                    color = ConduitColors.TextSecondary,
                    fontSize = 14.sp,
                )
            }
            now.text?.let { Text(it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun WeatherHours(hours: List<CardWeatherHour>) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        hours.forEach { hour ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.widthIn(min = 40.dp),
            ) {
                Text(hour.time, color = ConduitColors.TextSecondary, fontSize = 11.sp)
                WeatherConditionIcon(condition = hour.condition, modifier = Modifier.size(24.dp).height(24.dp))
                Text(
                    text = degrees(hour.temp),
                    color = ConduitColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                WeatherPrecip(hour.precip)
            }
        }
    }
}

@Composable
private fun WeatherDays(days: List<CardWeatherDay>, unit: String) {
    val low = days.minOf { it.low }
    val high = days.maxOf { it.high }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        days.forEach { day ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = day.day,
                    color = ConduitColors.TextPrimary,
                    fontSize = 14.sp,
                    maxLines = 1,
                    modifier = Modifier.width(56.dp),
                )
                WeatherConditionIcon(condition = day.condition, modifier = Modifier.size(22.dp).width(26.dp))
                Box(Modifier.width(40.dp)) { WeatherPrecip(day.precip) }
                Text(
                    text = degrees(day.low),
                    color = ConduitColors.TextSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.width(36.dp),
                )
                TemperatureBar(
                    low = day.low,
                    high = day.high,
                    rangeLow = low,
                    rangeHigh = high,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = degrees(day.high),
                    color = ConduitColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.width(36.dp),
                )
            }
        }
    }
}

/** A day's low to high, placed within the week's (`RichTemperatureBar`). */
@Composable
private fun TemperatureBar(low: Double, high: Double, rangeLow: Double, rangeHigh: Double, modifier: Modifier) {
    Canvas(modifier.height(5.dp)) {
        val radius = CornerRadius(size.height / 2)
        drawRoundRect(color = ConduitColors.TextSecondary.copy(alpha = 0.18f), cornerRadius = radius)
        val span = max(rangeHigh - rangeLow, 1.0)
        val start = ((low - rangeLow) / span * size.width).toFloat()
        val width = max(((high - low) / span * size.width).toFloat(), size.height)
        val x = min(start, size.width - width)
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(WeatherCyan, WeatherYellow, ConduitColors.Attention),
                startX = x,
                endX = x + width,
            ),
            topLeft = Offset(x, 0f),
            size = Size(width, size.height),
            cornerRadius = radius,
        )
    }
}

@Composable
private fun WeatherPrecip(precip: Int?) {
    if (precip == null || precip <= 0) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        Icon(
            imageVector = ConduitIcons.Drop,
            contentDescription = null,
            modifier = Modifier.size(9.dp),
            tint = WeatherCyan,
        )
        Text(
            text = "$precip%",
            color = WeatherCyan,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** The condition's own drawing, in place of iOS' SF Symbols (`RichWeather.Condition.symbol`). */
@Composable
private fun WeatherConditionIcon(condition: CardWeatherCondition?, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        when (condition) {
            CardWeatherCondition.Clear -> drawSun()
            CardWeatherCondition.PartlyCloudy -> {
                drawSun(center = Offset(size.width * 0.68f, size.height * 0.32f), radius = size.minDimension * 0.16f, rays = true)
                drawCloud(color = ConduitColors.TextSecondary)
            }
            CardWeatherCondition.Cloudy -> drawCloud(color = ConduitColors.TextSecondary)
            CardWeatherCondition.Fog -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.1f)
                drawFogLine(0.72f)
                drawFogLine(0.84f)
            }
            CardWeatherCondition.Drizzle -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.08f)
                drawRainDrops(count = 2, height = 0.12f)
            }
            CardWeatherCondition.Rain -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.08f)
                drawRainDrops(count = 3, height = 0.20f)
            }
            CardWeatherCondition.HeavyRain -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.12f)
                drawRainDrops(count = 5, height = 0.28f)
            }
            CardWeatherCondition.Thunderstorm -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.12f)
                drawBolt()
            }
            CardWeatherCondition.Snow -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.08f)
                drawSnowflakes(0.80f)
                drawSnowflakes(0.94f)
            }
            CardWeatherCondition.Sleet -> {
                drawCloud(color = ConduitColors.TextSecondary, lift = 0.08f)
                drawRainDrops(count = 1, height = 0.18f)
                drawSnowflakes(0.84f, from = 0.62f)
            }
            CardWeatherCondition.Wind -> {
                drawWindLine(0.36f)
                drawWindLine(0.56f)
                drawWindLine(0.76f)
            }
            null -> drawThermometer()
        }
    }
}

private fun DrawScope.drawSun(
    center: Offset = Offset(size.width / 2, size.height / 2),
    radius: Float = size.minDimension * 0.22f,
    rays: Boolean = true,
) {
    drawCircle(color = ConduitColors.Attention, radius = radius, center = center)
    if (!rays) return
    val length = radius * 0.55f
    repeat(8) { index ->
        val angle = Math.toRadians((index * 45).toDouble())
        val inner = radius * 1.55f
        val outer = inner + length
        drawLine(
            color = ConduitColors.Attention,
            start = Offset(
                center.x + (inner * kotlin.math.cos(angle)).toFloat(),
                center.y + (inner * kotlin.math.sin(angle)).toFloat(),
            ),
            end = Offset(
                center.x + (outer * kotlin.math.cos(angle)).toFloat(),
                center.y + (outer * kotlin.math.sin(angle)).toFloat(),
            ),
            strokeWidth = size.minDimension * 0.05f,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawCloud(color: Color, lift: Float = 0.0f) {
    val width = size.width
    val height = size.height
    val baseY = height * (0.56f - lift)
    drawCircle(color, radius = width * 0.16f, center = Offset(width * 0.32f, baseY))
    drawCircle(color, radius = width * 0.21f, center = Offset(width * 0.50f, baseY - height * 0.08f))
    drawCircle(color, radius = width * 0.15f, center = Offset(width * 0.69f, baseY))
    drawRoundRect(
        color = color,
        topLeft = Offset(width * 0.20f, baseY),
        size = Size(width * 0.60f, height * 0.20f),
        cornerRadius = CornerRadius(height * 0.10f),
    )
}

private fun DrawScope.drawRainDrops(count: Int, height: Float) {
    val top = size.height * 0.80f
    val length = size.height * height
    for (index in 0 until count) {
        val x = size.width * (0.26f + index * (0.48f / max(count - 1, 1)))
        drawLine(
            color = WeatherCyan,
            start = Offset(x, top),
            end = Offset(x - size.width * 0.03f, top + length),
            strokeWidth = size.minDimension * 0.05f,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawBolt() {
    val path = Path().apply {
        moveTo(size.width * 0.50f, size.height * 0.76f)
        lineTo(size.width * 0.40f, size.height * 0.94f)
        lineTo(size.width * 0.52f, size.height * 0.90f)
        lineTo(size.width * 0.46f, size.height * 1.02f)
        lineTo(size.width * 0.64f, size.height * 0.82f)
        lineTo(size.width * 0.52f, size.height * 0.86f)
        lineTo(size.width * 0.60f, size.height * 0.76f)
        close()
    }
    drawPath(path, color = ConduitColors.Attention)
}

private fun DrawScope.drawSnowflakes(y: Float, from: Float = 0.30f) {
    for (index in 0 until 2) {
        val x = size.width * (from + index * 0.24f)
        val center = Offset(x, size.height * y)
        drawCircle(color = WeatherCyan, radius = size.minDimension * 0.035f, center = center)
    }
}

private fun DrawScope.drawFogLine(y: Float) {
    drawLine(
        color = ConduitColors.TextSecondary.copy(alpha = 0.7f),
        start = Offset(size.width * 0.20f, size.height * y),
        end = Offset(size.width * 0.80f, size.height * y),
        strokeWidth = size.minDimension * 0.05f,
        cap = StrokeCap.Round,
    )
}

private fun DrawScope.drawWindLine(y: Float) {
    val path = Path().apply {
        moveTo(size.width * 0.16f, size.height * y)
        cubicTo(
            size.width * 0.30f,
            size.height * (y - 0.10f),
            size.width * 0.44f,
            size.height * y,
            size.width * 0.56f,
            size.height * (y - 0.02f),
        )
        cubicTo(
            size.width * 0.66f,
            size.height * (y - 0.04f),
            size.width * 0.66f,
            size.height * (y + 0.08f),
            size.width * 0.58f,
            size.height * (y + 0.06f),
        )
    }
    drawPath(
        path,
        color = ConduitColors.TextSecondary,
        style = Stroke(width = size.minDimension * 0.05f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun DrawScope.drawThermometer() {
    drawCircle(
        color = ConduitColors.TextSecondary,
        radius = size.minDimension * 0.13f,
        center = Offset(size.width / 2, size.height * 0.74f),
    )
    drawLine(
        color = ConduitColors.TextSecondary,
        start = Offset(size.width / 2, size.height * 0.22f),
        end = Offset(size.width / 2, size.height * 0.66f),
        strokeWidth = size.minDimension * 0.08f,
        cap = StrokeCap.Round,
    )
}

private fun degrees(value: Double): String = "${value.roundToInt()}\u00B0"

private fun conditionName(condition: CardWeatherCondition): String = when (condition) {
    CardWeatherCondition.Clear -> tr("Clear skies")
    CardWeatherCondition.PartlyCloudy -> tr("Partly cloudy")
    CardWeatherCondition.Cloudy -> tr("Cloudy")
    CardWeatherCondition.Fog -> tr("Fog")
    CardWeatherCondition.Drizzle -> tr("Drizzle")
    CardWeatherCondition.Rain -> tr("Rain")
    CardWeatherCondition.HeavyRain -> tr("Heavy rain")
    CardWeatherCondition.Thunderstorm -> tr("Thunderstorms")
    CardWeatherCondition.Snow -> tr("Snow")
    CardWeatherCondition.Sleet -> tr("Sleet")
    CardWeatherCondition.Wind -> tr("Windy")
}

private val WeatherCyan = Color(0xFF40C8E0)
private val WeatherYellow = Color(0xFFFFD60A)

// MARK: - Comparison (`RichComparisonCard`, RichInfoCardViews.swift:590-688)

@Composable
fun ComparisonCardView(card: ComparisonCard) {
    CardFrame(title = card.title, source = card.source) {
        BoxWithConstraints {
            val width = comparisonColumnWidth(maxWidth, card.options.size, LocalDensity.current.fontScale)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                card.options.forEach { option -> OptionColumn(option = option, width = width) }
            }
        }
    }
}

/**
 * iOS' 200 pt column (220 with more than two options), grown with the text
 * size as its `@ScaledMetric` is. On a phone a column also takes most of the
 * card, so facts have room and the next option still shows at the edge.
 */
internal fun comparisonColumnWidth(available: Dp, options: Int, fontScale: Float): Dp {
    val scaled = (if (options == 2) 200.dp else 220.dp) * fontScale
    return maxOf(scaled, minOf(available * 0.78f, 320.dp)).coerceAtMost(available)
}

@Composable
private fun OptionColumn(option: CardOption, width: Dp) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier
            .width(width)
            .clip(shape)
            .background(ConduitColors.TextSecondary.copy(alpha = 0.08f))
            .then(if (option.recommended) Modifier.border(1.5.dp, ConduitColors.Accent, shape) else Modifier)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (option.recommended) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(ConduitColors.UserBubble)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = ConduitIcons.StarFill,
                    contentDescription = null,
                    modifier = Modifier.size(9.dp),
                    tint = Color.White,
                )
                Text(
                    text = tr("Recommended"),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Text(
            text = option.name,
            color = ConduitColors.TextPrimary,
            fontSize = 14.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
        )
        option.summary?.let {
            Text(it, color = ConduitColors.TextSecondary, fontSize = 12.sp, lineHeight = ComparisonLineHeight)
        }
        if (option.facts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                option.facts.forEach { fact ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = tr(fact.label),
                            color = ConduitColors.TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = ComparisonLineHeight,
                            // A long label wraps rather than leaving the value no room.
                            modifier = Modifier.alignByBaseline().widthIn(max = (width - 24.dp) * 0.45f),
                        )
                        Text(
                            text = fact.value,
                            color = ConduitColors.TextPrimary,
                            fontSize = 12.sp,
                            lineHeight = ComparisonLineHeight,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1f).alignByBaseline(),
                        )
                    }
                }
            }
        }
        option.pros.forEach { ProConLine(text = it, isPro = true) }
        option.cons.forEach { ProConLine(text = it, isPro = false) }
    }
}

@Composable
private fun ProConLine(text: String, isPro: Boolean) {
    // The icon is as tall as one line, so it sits on the first when the text wraps.
    val line = with(LocalDensity.current) { ComparisonLineHeight.toDp() }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(
            imageVector = if (isPro) ConduitIcons.PlusCircle else ConduitIcons.MinusCircle,
            contentDescription = if (isPro) "Pro" else "Con",
            modifier = Modifier.size(width = 12.dp, height = line),
            tint = if (isPro) ConduitColors.Success else ConduitColors.Attention,
        )
        Text(text, color = ConduitColors.TextPrimary, fontSize = 12.sp, lineHeight = ComparisonLineHeight)
    }
}

/** The theme's body line height is twice this card's 12 sp text. */
private val ComparisonLineHeight = 16.sp

// MARK: - Steps (`RichStepsCard`, RichInfoCardViews.swift:692-859)

@Composable
fun StepsCardView(card: StepsCard) {
    val key = StepsKey.of(card)
    CardFrame(title = card.title, source = card.source) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (card.needs.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = tr("YOU'LL NEED"),
                        color = ConduitColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    card.needs.forEach { need ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("•", color = ConduitColors.Accent, fontSize = 14.sp)
                            Text(need, color = ConduitColors.TextPrimary, fontSize = 14.sp)
                        }
                    }
                }
            }
            card.steps.forEachIndexed { index, step ->
                StepRow(number = index + 1, step = step, key = key)
            }
        }
    }
}

@Composable
private fun StepRow(number: Int, step: CardStep, key: String) {
    val done = CardTicks.steps[key]?.contains(number) == true
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable { CardTicks.toggleStep(key, number) },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (done) ConduitIcons.CheckCircle else ConduitIcons.CircleOutline,
                contentDescription = if (done) tr("Done") else null,
                modifier = Modifier.size(20.dp),
                tint = if (done) ConduitColors.Accent else ConduitColors.TextSecondary,
            )
            Text(
                text = "$number. ${step.text}",
                color = if (done) ConduitColors.TextSecondary else ConduitColors.TextPrimary,
                fontSize = 14.sp,
                textDecoration = if (done) TextDecoration.LineThrough else null,
            )
        }
        step.timer?.let { seconds ->
            StepTimer(seconds = seconds, key = key, number = number)
        }
    }
}

/**
 * A step's timer: counting down while it runs, then Done, then ready to
 * start again (`RichStepTimer`, RichInfoCardViews.swift:772-859). Android
 * keeps the countdown on the card; the iOS notification is not ported.
 */
@Composable
private fun StepTimer(seconds: Int, key: String, number: Int) {
    val id = "$key-$number"
    val end = CardTicks.timers[id]
    var now by remember(id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(id, end) {
        if (end == null) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            if (now > end + StepDoneShownMs) break
            delay(1_000)
        }
    }
    val left = end?.let { it - now }
    val running = left != null && left > 0
    val done = left != null && left <= 0 && left > -StepDoneShownMs
    val active = running || done
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (active) ConduitColors.UserBubble else ConduitColors.Accent.copy(alpha = 0.14f))
            .clickable {
                if (active) {
                    CardTicks.timers.remove(id)
                } else {
                    CardTicks.timers[id] = System.currentTimeMillis() + seconds * 1_000L
                }
            }
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when {
            running -> {
                Icon(ConduitIcons.Stop, contentDescription = tr("Stop timer"), Modifier.size(9.dp), Color.White)
                Text(clock(left), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            done -> {
                Icon(ConduitIcons.CheckCircle, contentDescription = tr("Done"), Modifier.size(9.dp), Color.White)
                Text(tr("Done"), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            else -> {
                Icon(ConduitIcons.Timer, contentDescription = tr("Start timer"), Modifier.size(9.dp), ConduitColors.Accent)
                Text(
                    text = clock(seconds * 1_000L),
                    color = ConduitColors.Accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** Like 6:30, or 1:05:00 (`RichStepTimer.clock`). */
private fun clock(millis: Long): String {
    val total = max(ceil(millis / 1000.0).toInt(), 0)
    val hours = total / 3600
    val minutes = total / 60 % 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }
}

/** How long a finished timer still shows Done (`RichStepsMemory.doneShown`). */
private const val StepDoneShownMs = 10 * 60 * 1_000L

/**
 * Which steps the user ticked off and the timers they started, kept while
 * the app runs, keyed as iOS keys them (`RichStepsMemory.key`). A chat's
 * checklists are also kept on the host ([ChecklistSync]).
 */
internal object CardTicks {
    val steps = mutableStateMapOf<String, Set<Int>>()
    val checklists = mutableStateMapOf<String, Set<String>>()
    val timers = mutableStateMapOf<String, Long>()

    fun toggleStep(key: String, number: Int) {
        val done = steps[key] ?: emptySet()
        steps[key] = if (number in done) done - number else done + number
    }

    /** Answers whether the item is ticked now. */
    fun toggleChecklist(key: String, text: String): Boolean {
        val ticked = text.lowercase() !in checklists[key].orEmpty()
        setChecklist(key, text, ticked)
        return ticked
    }

    fun setChecklist(key: String, text: String, ticked: Boolean) {
        val done = checklists[key].orEmpty()
        checklists[key] = if (ticked) done + text.lowercase() else done - text.lowercase()
    }
}

/** The same steps get the same key, whichever chat shows them (`RichStepsMemory.key`). */
internal object StepsKey {
    fun of(card: StepsCard): String {
        val steps = card.steps.map { step -> step.timer?.let { "${step.text}\u001D$it" } ?: step.text }
        val text = (listOf(card.title ?: "") + card.needs + listOf("\u001E") + steps).joinToString("\u001F")
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
