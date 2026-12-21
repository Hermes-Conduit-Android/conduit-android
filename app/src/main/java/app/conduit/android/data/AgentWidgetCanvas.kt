package app.conduit.android.data

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Clickable transparent cell grid overlaid on a [AgentWidgetBlock.CanvasBlock]. */
data class AgentWidgetTapGrid(val cols: Int, val rows: Int, val event: String)

/** Declarative vector drawing primitives rendered onto a Canvas Bitmap (and Compose preview). */
sealed interface AgentWidgetShape {
    val whenExpr: String?

    data class Rect(
        val x: String, val y: String, val w: String, val h: String,
        val radius: String = "0", val color: String? = null, val stroke: String? = null,
        val strokeWidth: String = "1", override val whenExpr: String? = null,
    ) : AgentWidgetShape

    data class Circle(
        val cx: String, val cy: String, val r: String,
        val color: String? = null, val stroke: String? = null,
        val strokeWidth: String = "1", override val whenExpr: String? = null,
    ) : AgentWidgetShape

    data class Line(
        val x1: String, val y1: String, val x2: String, val y2: String,
        val color: String? = null, val strokeWidth: String = "2", override val whenExpr: String? = null,
    ) : AgentWidgetShape

    data class Arc(
        val x: String, val y: String, val w: String, val h: String,
        val startAngle: String = "-90", val sweepAngle: String = "360",
        val color: String? = null, val strokeWidth: String = "6", val fill: Boolean = false,
        override val whenExpr: String? = null,
    ) : AgentWidgetShape

    data class Text(
        val x: String, val y: String, val text: String, val size: String = "14",
        val color: String? = null, val align: String = "start", val bold: Boolean = false,
        val font: String? = null, override val whenExpr: String? = null,
    ) : AgentWidgetShape

    data class Repeat(
        val countExpr: String, val loopVar: String = "i",
        val shapes: List<AgentWidgetShape>, override val whenExpr: String? = null,
    ) : AgentWidgetShape
}

/** Parsing and JSON encoding for widget scripts (`AgentWidgetOp`) and canvas shapes. */
object AgentWidgetScriptCodec {
    const val MAX_OPS = 48
    const val MAX_SHAPES = 48
    const val MAX_HTML = 64_000

    fun parseOps(array: JsonArray?): List<AgentWidgetOp> =
        array.orEmpty().take(MAX_OPS).mapNotNull { parseOp(it as? JsonObject) }

    fun parseOp(o: JsonObject?): AgentWidgetOp? {
        o ?: return null
        return when ((o.str("op") ?: o.str("kind"))?.lowercase(Locale.US)) {
            "set" -> (o.id("var") ?: o.id("name"))?.let { v -> (o.expr("expr") ?: o.expr("value"))?.let { AgentWidgetOp.Set(v, it) } }
            "set_at" -> o.id("var")?.let { v -> o.expr("index")?.let { idx -> (o.expr("expr") ?: o.expr("value"))?.let { AgentWidgetOp.SetAt(v, idx, it) } } }
            "push" -> o.id("var")?.let { v -> (o.expr("expr") ?: o.expr("value"))?.let { AgentWidgetOp.Push(v, it, (o.int("max") ?: 64).coerceIn(1, 128)) } }
            "shift" -> o.id("var")?.let(AgentWidgetOp::Shift)
            "pop" -> o.id("var")?.let(AgentWidgetOp::Pop)
            "if" -> {
                val cond = o.expr("when") ?: o.expr("cond") ?: o.expr("if") ?: return null
                val t = parseOps(o["then"] as? JsonArray); val e = parseOps(o["else"] as? JsonArray)
                if (t.isEmpty() && e.isEmpty()) null else AgentWidgetOp.If(cond, t, e)
            }
            "repeat" -> o.expr("count")?.let { c ->
                parseOps((o["ops"] ?: o["body"]) as? JsonArray).takeIf { it.isNotEmpty() }?.let { AgentWidgetOp.Repeat(c, o.id("var") ?: "i", it) }
            }
            "emit", "call" -> o.id("event")?.let(AgentWidgetOp::Emit)
            "start_tick" -> AgentWidgetOp.StartTick
            "stop_tick" -> AgentWidgetOp.StopTick
            else -> null
        }
    }

    fun encodeOps(ops: List<AgentWidgetOp>): JsonArray = buildJsonArray { ops.forEach { add(encodeOp(it)) } }

    fun encodeOp(op: AgentWidgetOp): JsonObject = buildJsonObject {
        when (op) {
            is AgentWidgetOp.Set -> { put("op", "set"); put("var", op.variable); put("expr", op.expr) }
            is AgentWidgetOp.SetAt -> { put("op", "set_at"); put("var", op.variable); put("index", op.indexExpr); put("expr", op.valueExpr) }
            is AgentWidgetOp.Push -> { put("op", "push"); put("var", op.variable); put("expr", op.expr); put("max", op.maxLen) }
            is AgentWidgetOp.Shift -> { put("op", "shift"); put("var", op.variable) }
            is AgentWidgetOp.Pop -> { put("op", "pop"); put("var", op.variable) }
            is AgentWidgetOp.If -> {
                put("op", "if"); put("when", op.condition); put("then", encodeOps(op.thenOps))
                if (op.elseOps.isNotEmpty()) put("else", encodeOps(op.elseOps))
            }
            is AgentWidgetOp.Repeat -> { put("op", "repeat"); put("count", op.countExpr); put("var", op.loopVar); put("ops", encodeOps(op.body)) }
            is AgentWidgetOp.Emit -> { put("op", "emit"); put("event", op.event) }
            AgentWidgetOp.StartTick -> put("op", "start_tick")
            AgentWidgetOp.StopTick -> put("op", "stop_tick")
        }
    }

    fun parseShapes(array: JsonArray?): List<AgentWidgetShape> =
        array.orEmpty().take(MAX_SHAPES).mapNotNull { parseShape(it as? JsonObject) }

    fun parseShape(o: JsonObject?): AgentWidgetShape? {
        o ?: return null
        val w = o.expr("when")
        return when (o.str("type")?.lowercase(Locale.US)) {
            "rect", "round_rect", "box" -> AgentWidgetShape.Rect(
                o.expr("x") ?: "0", o.expr("y") ?: "0", o.expr("w") ?: o.expr("width") ?: "20",
                o.expr("h") ?: o.expr("height") ?: "20", o.expr("radius") ?: o.expr("r") ?: "0",
                o.str("color") ?: o.str("fill"), o.str("stroke"), o.expr("stroke_width") ?: "1", w,
            )
            "circle", "dot" -> AgentWidgetShape.Circle(
                o.expr("cx") ?: o.expr("x") ?: "0", o.expr("cy") ?: o.expr("y") ?: "0",
                o.expr("r") ?: o.expr("radius") ?: "8", o.str("color") ?: o.str("fill"),
                o.str("stroke"), o.expr("stroke_width") ?: "1", w,
            )
            "line" -> AgentWidgetShape.Line(
                o.expr("x1") ?: "0", o.expr("y1") ?: "0", o.expr("x2") ?: "100", o.expr("y2") ?: "0",
                o.str("color") ?: o.str("stroke"), o.expr("stroke_width") ?: "2", w,
            )
            "arc", "ring" -> AgentWidgetShape.Arc(
                o.expr("x") ?: "0", o.expr("y") ?: "0", o.expr("w") ?: o.expr("width") ?: "60",
                o.expr("h") ?: o.expr("height") ?: "60", o.expr("start_angle") ?: "-90",
                o.expr("sweep_angle") ?: "360", o.str("color") ?: o.str("stroke"),
                o.expr("stroke_width") ?: "6", o.bool("fill") ?: false, w,
            )
            "text", "label" -> o.str("text")?.let { txt ->
                AgentWidgetShape.Text(
                    o.expr("x") ?: "0", o.expr("y") ?: "16", txt, o.expr("size") ?: "14",
                    o.str("color"), o.str("align") ?: "start", o.bool("bold") ?: false,
                    AgentWidgetTheme.normalizeFont(o.str("font")), w,
                )
            }
            "repeat" -> o.expr("count")?.let { c ->
                parseShapes(o["shapes"] as? JsonArray).takeIf { it.isNotEmpty() }?.let { AgentWidgetShape.Repeat(c, o.id("var") ?: "i", it, w) }
            }
            else -> null
        }
    }

    fun encodeShapes(shapes: List<AgentWidgetShape>): JsonArray = buildJsonArray { shapes.forEach { add(encodeShape(it)) } }

    fun encodeShape(s: AgentWidgetShape): JsonObject = buildJsonObject {
        putOpt("when", s.whenExpr)
        when (s) {
            is AgentWidgetShape.Rect -> {
                put("type", "rect"); put("x", s.x); put("y", s.y); put("w", s.w); put("h", s.h)
                if (s.radius != "0") put("radius", s.radius)
                putOpt("color", s.color); putOpt("stroke", s.stroke)
                if (s.strokeWidth != "1") put("stroke_width", s.strokeWidth)
            }
            is AgentWidgetShape.Circle -> {
                put("type", "circle"); put("cx", s.cx); put("cy", s.cy); put("r", s.r)
                putOpt("color", s.color); putOpt("stroke", s.stroke)
                if (s.strokeWidth != "1") put("stroke_width", s.strokeWidth)
            }
            is AgentWidgetShape.Line -> {
                put("type", "line"); put("x1", s.x1); put("y1", s.y1); put("x2", s.x2); put("y2", s.y2)
                putOpt("color", s.color); if (s.strokeWidth != "2") put("stroke_width", s.strokeWidth)
            }
            is AgentWidgetShape.Arc -> {
                put("type", "arc"); put("x", s.x); put("y", s.y); put("w", s.w); put("h", s.h)
                put("start_angle", s.startAngle); put("sweep_angle", s.sweepAngle)
                putOpt("color", s.color); put("stroke_width", s.strokeWidth); if (s.fill) put("fill", true)
            }
            is AgentWidgetShape.Text -> {
                put("type", "text"); put("x", s.x); put("y", s.y); put("text", s.text); put("size", s.size)
                putOpt("color", s.color)
                if (s.align != "start") put("align", s.align)
                if (s.bold) put("bold", true)
                putOpt("font", s.font)
            }
            is AgentWidgetShape.Repeat -> { put("type", "repeat"); put("count", s.countExpr); put("var", s.loopVar); put("shapes", encodeShapes(s.shapes)) }
        }
    }

    fun parseVars(obj: JsonObject?): Map<String, JsonElement> =
        obj?.entries?.take(48)?.filter { AgentWidgetParse.isSafeId(it.key) }?.associate { it.key to it.value }.orEmpty()

    fun encodeVars(vars: Map<String, JsonElement>): JsonObject = buildJsonObject { vars.forEach { (k, v) -> put(k, v) } }

    fun parseEvents(obj: JsonObject?): Map<String, List<AgentWidgetOp>> =
        obj?.entries?.take(24)?.mapNotNull { (k, v) ->
            if (!AgentWidgetParse.isSafeId(k)) null else parseOps(v as? JsonArray).takeIf { it.isNotEmpty() }?.let { k to it }
        }?.toMap().orEmpty()

    fun encodeEvents(events: Map<String, List<AgentWidgetOp>>): JsonObject =
        buildJsonObject { events.forEach { (k, v) -> put(k, encodeOps(v)) } }

    private fun JsonObjectBuilder.putOpt(key: String, value: String?) { value?.let { put(key, it) } }
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonObject.expr(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= 240 }
    private fun JsonObject.id(key: String) = str(key)?.takeIf(AgentWidgetParse::isSafeId)
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.toInt()
}
