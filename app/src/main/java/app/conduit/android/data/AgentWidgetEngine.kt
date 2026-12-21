package app.conduit.android.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Sandboxed local script operations for interactive home-screen widgets (games, timers, tabs). */
sealed interface AgentWidgetOp {
    data class Set(val variable: String, val expr: String) : AgentWidgetOp
    data class SetAt(val variable: String, val indexExpr: String, val valueExpr: String) : AgentWidgetOp
    data class Push(val variable: String, val expr: String, val maxLen: Int = 64) : AgentWidgetOp
    data class Shift(val variable: String) : AgentWidgetOp
    data class Pop(val variable: String) : AgentWidgetOp
    data class If(val condition: String, val thenOps: List<AgentWidgetOp>, val elseOps: List<AgentWidgetOp> = emptyList()) : AgentWidgetOp
    data class Repeat(val countExpr: String, val loopVar: String = "i", val body: List<AgentWidgetOp>) : AgentWidgetOp
    data class Emit(val event: String) : AgentWidgetOp
    data object StartTick : AgentWidgetOp
    data object StopTick : AgentWidgetOp
}

data class ScriptRunResult(
    val vars: Map<String, JsonElement>,
    val startTick: Boolean = false,
    val stopTick: Boolean = false,
)

/**
 * Pure, deterministic, step-bounded expression and micro-script engine.
 * Executes in <1 ms on-device with no I/O, no reflection, and hard step caps.
 */
object AgentWidgetEngine {
    const val MAX_OPS_PER_RUN = 160
    const val MAX_REPEAT = 36
    const val MAX_EMIT_DEPTH = 4
    const val MAX_VARS = 48
    const val MAX_STRING_CHARS = 2_048
    const val MAX_ARRAY_ELEMENTS = 128
    const val MAX_VALUE_CHARS = 4_096
    const val MAX_TOTAL_VARS_CHARS = 16_384
    const val MAX_NESTING_DEPTH = 6
    private val TEMPLATE_EXPR = Regex("""\{\{([^{}]+)\}\}""")
    private val RESERVED_TEMPLATES = setOf("state", "input", "change", "date", "time")
    private val TWO_CHAR_OPS = setOf("&&", "||", "==", "!=", "<=", ">=")
    private class BudgetExceeded : RuntimeException()

    /** Estimates serialized size without allocating; returns > [limit] as soon as [limit] or nesting cap is exceeded. */
    internal fun estimateSize(el: JsonElement, limit: Int = MAX_VALUE_CHARS, depth: Int = 0): Int {
        if (depth > MAX_NESTING_DEPTH) return limit + 1
        return when (el) {
            JsonNull -> 4
            is JsonPrimitive -> el.content.length + if (el.isString) 2 else 0
            is JsonArray -> {
                if (el.size > MAX_ARRAY_ELEMENTS) return limit + 1
                var total = 2
                for (item in el) {
                    total += estimateSize(item, limit - total, depth + 1) + 1
                    if (total > limit) return limit + 1
                }
                total
            }
            is JsonObject -> {
                if (el.size > MAX_VARS) return limit + 1
                var total = 2
                for ((k, v) in el) {
                    total += k.length + 4 + estimateSize(v, limit - total, depth + 1)
                    if (total > limit) return limit + 1
                }
                total
            }
        }
    }

    internal fun totalVarsSize(vars: Map<String, JsonElement>, limit: Int = MAX_TOTAL_VARS_CHARS): Int {
        var total = 0
        for ((k, v) in vars) {
            total += k.length + 4 + estimateSize(v, limit - total)
            if (total > limit) return limit + 1
        }
        return total
    }

    fun runOps(
        ops: List<AgentWidgetOp>,
        initialVars: Map<String, JsonElement>,
        events: Map<String, List<AgentWidgetOp>> = emptyMap(),
        locals: Map<String, JsonElement> = emptyMap(),
        random: Random = Random.Default,
    ): ScriptRunResult {
        val vars = initialVars.toMutableMap()
        val env = locals.toMutableMap()
        var steps = 0
        var startTick = false
        var stopTick = false

        fun assignVar(name: String, value: JsonElement) {
            if (name !in vars && vars.size >= MAX_VARS) return
            val valSize = estimateSize(value, MAX_VALUE_CHARS)
            if (valSize > MAX_VALUE_CHARS) return
            val prev = vars[name]
            vars[name] = value
            if (totalVarsSize(vars, MAX_TOTAL_VARS_CHARS) > MAX_TOTAL_VARS_CHARS) {
                if (prev != null) vars[name] = prev else vars.remove(name)
            }
        }

        fun exec(list: List<AgentWidgetOp>, depth: Int) {
            for (op in list) {
                if (steps++ >= MAX_OPS_PER_RUN) return
                when (op) {
                    is AgentWidgetOp.Set -> if (op.variable in vars || vars.size < MAX_VARS) {
                        evalOrNull(op.expr, vars, env, random)?.let { assignVar(op.variable, it) }
                    }
                    is AgentWidgetOp.SetAt -> if (op.variable in vars || vars.size < MAX_VARS) {
                        val idx = evalOrNull(op.indexExpr, vars, env, random)?.let(::toInt) ?: -1
                        if (idx in 0 until MAX_ARRAY_ELEMENTS) {
                            val value = evalOrNull(op.valueExpr, vars, env, random)
                            if (value != null) {
                                val arr = (vars[op.variable] as? JsonArray)?.toMutableList() ?: mutableListOf()
                                while (arr.size <= idx) arr.add(JsonNull)
                                arr[idx] = value
                                assignVar(op.variable, JsonArray(arr))
                            }
                        }
                    }
                    is AgentWidgetOp.Push -> if (op.variable in vars || vars.size < MAX_VARS) {
                        val value = evalOrNull(op.expr, vars, env, random)
                        if (value != null) {
                            val cap = op.maxLen.coerceIn(1, MAX_ARRAY_ELEMENTS)
                            val arr = ((vars[op.variable] as? JsonArray).orEmpty() + value)
                            assignVar(op.variable, JsonArray(if (arr.size > cap) arr.takeLast(cap) else arr))
                        }
                    }
                    is AgentWidgetOp.Shift -> (vars[op.variable] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { vars[op.variable] = JsonArray(it.drop(1)) }
                    is AgentWidgetOp.Pop -> (vars[op.variable] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { vars[op.variable] = JsonArray(it.dropLast(1)) }
                    is AgentWidgetOp.If -> exec(if (isTruthy(eval(op.condition, vars, env, random))) op.thenOps else op.elseOps, depth)
                    is AgentWidgetOp.Repeat -> {
                        val count = toInt(eval(op.countExpr, vars, env, random)).coerceIn(0, MAX_REPEAT)
                        val prev = env[op.loopVar]
                        for (i in 0 until count) {
                            if (steps >= MAX_OPS_PER_RUN) break
                            env[op.loopVar] = JsonPrimitive(i)
                            exec(op.body, depth)
                        }
                        if (prev != null) env[op.loopVar] = prev else env.remove(op.loopVar)
                    }
                    is AgentWidgetOp.Emit -> if (depth < MAX_EMIT_DEPTH) events[op.event]?.let { exec(it, depth + 1) }
                    AgentWidgetOp.StartTick -> { startTick = true; stopTick = false }
                    AgentWidgetOp.StopTick -> { stopTick = true; startTick = false }
                }
            }
        }
        exec(ops, 0)
        return ScriptRunResult(vars = vars, startTick = startTick, stopTick = stopTick)
    }

    private fun evalOrNull(
        expr: String,
        vars: Map<String, JsonElement>,
        locals: Map<String, JsonElement> = emptyMap(),
        random: Random = Random.Default,
    ): JsonElement? = runCatching {
        val tokens = tokenize(expr)
        if (tokens.isEmpty()) JsonNull else Parser(tokens, vars, locals, random).parseExpr()
    }.getOrNull()

    fun eval(
        expr: String,
        vars: Map<String, JsonElement>,
        locals: Map<String, JsonElement> = emptyMap(),
        random: Random = Random.Default,
    ): JsonElement = evalOrNull(expr, vars, locals, random) ?: JsonNull

    fun evalDouble(expr: String, vars: Map<String, JsonElement>, locals: Map<String, JsonElement> = emptyMap(), default: Double = 0.0): Double =
        toDoubleOrNull(eval(expr, vars, locals)) ?: default

    fun evalBool(expr: String, vars: Map<String, JsonElement>, locals: Map<String, JsonElement> = emptyMap()): Boolean =
        isTruthy(eval(expr, vars, locals))

    fun interpolate(template: String, vars: Map<String, JsonElement>, locals: Map<String, JsonElement> = emptyMap()): String {
        if ("{{" !in template) return template
        return TEMPLATE_EXPR.replace(template) { m ->
            val raw = m.groupValues[1].trim()
            if (raw in RESERVED_TEMPLATES) m.value
            else eval(raw, vars, locals).let { if (it is JsonNull) "" else toDisplayString(it) }
        }
    }

    fun isTruthy(el: JsonElement): Boolean = when (el) {
        JsonNull -> false
        is JsonPrimitive -> el.booleanOrNull
            ?: el.doubleOrNull?.let { it != 0.0 }
            ?: (el.content.isNotEmpty() && !el.content.equals("false", ignoreCase = true))
        is JsonArray -> el.isNotEmpty()
        is JsonObject -> el.isNotEmpty()
    }

    fun toDoubleOrNull(el: JsonElement): Double? = (el as? JsonPrimitive)?.let { p ->
        p.doubleOrNull ?: p.booleanOrNull?.let { if (it) 1.0 else 0.0 }
    }

    fun toDouble(el: JsonElement): Double = toDoubleOrNull(el) ?: 0.0
    fun toInt(el: JsonElement): Int = toDouble(el).toInt()

    fun toDisplayString(el: JsonElement): String {
        val sb = StringBuilder()
        appendDisplay(sb, el, MAX_STRING_CHARS, 0, truncate = true)
        return sb.toString()
    }

    private fun toBoundedDisplay(el: JsonElement, maxChars: Int = MAX_STRING_CHARS): String {
        val sb = StringBuilder()
        if (!appendDisplay(sb, el, maxChars, 0, truncate = false)) throw BudgetExceeded()
        return sb.toString()
    }

    private fun appendDisplay(sb: StringBuilder, el: JsonElement, maxChars: Int, depth: Int, truncate: Boolean): Boolean {
        if (depth > MAX_NESTING_DEPTH) return truncate
        fun appendStr(s: String): Boolean {
            val rem = maxChars - sb.length
            if (s.length <= rem) { sb.append(s); return true }
            if (truncate && rem > 0) sb.append(s, 0, rem)
            return false
        }
        return when (el) {
            JsonNull -> true
            is JsonPrimitive -> {
                val s = if (el.isString) el.content else {
                    val d = el.doubleOrNull
                    if (d != null && d == d.toLong().toDouble()) d.toLong().toString() else el.content
                }
                appendStr(s)
            }
            is JsonArray -> {
                for (i in el.indices) {
                    if (i > 0 && !appendStr(", ")) return false
                    if (!appendDisplay(sb, el[i], maxChars, depth + 1, truncate)) return false
                }
                true
            }
            is JsonObject -> {
                if (estimateSize(el, maxChars - sb.length, depth) > maxChars - sb.length) return false
                appendStr(el.toString())
            }
        }
    }

    fun numberElement(v: Double): JsonPrimitive =
        if (!v.isFinite()) JsonPrimitive(0)
        else if (v == v.toLong().toDouble()) JsonPrimitive(v.toLong())
        else JsonPrimitive(v)

    private sealed interface Tok {
        data class Num(val v: Double) : Tok
        data class Str(val v: String) : Tok
        data class Ident(val v: String) : Tok
        data class Op(val v: String) : Tok
    }

    private fun tokenize(src: String): List<Tok> {
        val out = mutableListOf<Tok>()
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                c == '\'' || c == '"' -> {
                    i++
                    val sb = StringBuilder()
                    while (i < src.length && src[i] != c) {
                        if (src[i] == '\\' && i + 1 < src.length) {
                            i++
                            sb.append(when (src[i]) { 'n' -> '\n'; 't' -> '\t'; else -> src[i] })
                        } else sb.append(src[i])
                        i++
                    }
                    if (i < src.length) i++
                    out.add(Tok.Str(sb.toString()))
                }
                c.isDigit() || (c == '.' && i + 1 < src.length && src[i + 1].isDigit()) -> {
                    val s = i
                    while (i < src.length && (src[i].isDigit() || src[i] == '.')) i++
                    out.add(Tok.Num(src.substring(s, i).toDoubleOrNull() ?: 0.0))
                }
                c.isLetter() || c == '_' -> {
                    val s = i
                    while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    out.add(Tok.Ident(src.substring(s, i)))
                }
                else -> {
                    val two = if (i + 1 < src.length) src.substring(i, i + 2) else ""
                    if (two in TWO_CHAR_OPS) { out.add(Tok.Op(two)); i += 2 } else { out.add(Tok.Op(c.toString())); i++ }
                }
            }
        }
        return out
    }

    private class Parser(
        private val tokens: List<Tok>,
        private val vars: Map<String, JsonElement>,
        private val locals: Map<String, JsonElement>,
        private val random: Random,
    ) {
        private var pos = 0
        private fun peek(): Tok? = tokens.getOrNull(pos)
        private fun next(): Tok = tokens[pos++]
        private fun match(op: String): Boolean {
            if ((peek() as? Tok.Op)?.v != op) return false
            pos++
            return true
        }

        fun parseExpr(): JsonElement {
            val cond = parseBin(0)
            if (!match("?")) return cond
            val t = parseExpr()
            if (!match(":")) return t
            val f = parseExpr()
            return if (isTruthy(cond)) t else f
        }

        private fun parseBin(level: Int): JsonElement {
            if (level == 6) return parseUnary()
            var left = parseBin(level + 1)
            while (true) {
                val op = (peek() as? Tok.Op)?.v ?: return left
                val matched = when (level) {
                    0 -> op == "||"
                    1 -> op == "&&"
                    2 -> op == "==" || op == "!="
                    3 -> op == "<" || op == "<=" || op == ">" || op == ">="
                    4 -> op == "+" || op == "-"
                    5 -> op == "*" || op == "/" || op == "%"
                    else -> false
                }
                if (!matched) return left
                pos++
                val right = parseBin(level + 1)
                left = applyBin(op, left, right)
            }
        }

        private fun parseUnary(): JsonElement = when {
            match("!") -> JsonPrimitive(!isTruthy(parseUnary()))
            match("-") -> numberElement(-toDouble(parseUnary()))
            match("+") -> numberElement(toDouble(parseUnary()))
            else -> parsePostfix()
        }

        private fun applyBin(op: String, l: JsonElement, r: JsonElement): JsonElement = when (op) {
            "||" -> if (isTruthy(l)) l else r
            "&&" -> if (isTruthy(l)) r else JsonPrimitive(false)
            "==" -> JsonPrimitive(equalsVal(l, r))
            "!=" -> JsonPrimitive(!equalsVal(l, r))
            "<" -> JsonPrimitive(toDouble(l) < toDouble(r))
            "<=" -> JsonPrimitive(toDouble(l) <= toDouble(r))
            ">" -> JsonPrimitive(toDouble(l) > toDouble(r))
            ">=" -> JsonPrimitive(toDouble(l) >= toDouble(r))
            "+" -> if ((l is JsonPrimitive && l.isString) || (r is JsonPrimitive && r.isString)) {
                val sb = StringBuilder()
                if (!appendDisplay(sb, l, MAX_STRING_CHARS, 0, truncate = false)) throw BudgetExceeded()
                if (!appendDisplay(sb, r, MAX_STRING_CHARS, 0, truncate = false)) throw BudgetExceeded()
                JsonPrimitive(sb.toString())
            } else numberElement(toDouble(l) + toDouble(r))
            "-" -> numberElement(toDouble(l) - toDouble(r))
            "*" -> numberElement(toDouble(l) * toDouble(r))
            "/" -> toDouble(r).let { d -> numberElement(if (d == 0.0) 0.0 else toDouble(l) / d) }
            "%" -> toDouble(r).let { d -> numberElement(if (d == 0.0) 0.0 else toDouble(l) % d) }
            else -> JsonNull
        }

        private fun parsePostfix(): JsonElement {
            var cur = parsePrimary()
            while (true) {
                cur = when {
                    match("[") -> {
                        val idx = parseExpr(); match("]")
                        when (cur) {
                            is JsonArray -> cur.getOrNull(toInt(idx)) ?: JsonNull
                            is JsonObject -> cur[toDisplayString(idx)] ?: JsonNull
                            else -> JsonNull
                        }
                    }
                    match(".") -> {
                        val prop = (peek() as? Tok.Ident)?.let { next(); it.v } ?: return cur
                        when (cur) {
                            is JsonObject -> cur[prop] ?: JsonNull
                            is JsonArray -> if (prop == "length" || prop == "size") JsonPrimitive(cur.size) else JsonNull
                            else -> JsonNull
                        }
                    }
                    else -> return cur
                }
            }
        }

        private fun parsePrimary(): JsonElement {
            return when (val t = peek() ?: return JsonNull) {
                is Tok.Num -> { next(); numberElement(t.v) }
                is Tok.Str -> { next(); JsonPrimitive(t.v) }
                is Tok.Op -> when (t.v) {
                    "(" -> { next(); parseExpr().also { match(")") } }
                    "[" -> {
                        next()
                        val list = mutableListOf<JsonElement>()
                        if (!match("]")) {
                            do {
                                if (list.size >= MAX_ARRAY_ELEMENTS) throw BudgetExceeded()
                                list.add(parseExpr())
                            } while (match(","))
                            match("]")
                        }
                        val arr = JsonArray(list)
                        if (estimateSize(arr, MAX_VALUE_CHARS) > MAX_VALUE_CHARS) throw BudgetExceeded()
                        arr
                    }
                    else -> { next(); JsonNull }
                }
                is Tok.Ident -> {
                    next()
                    when (t.v) {
                        "true" -> JsonPrimitive(true)
                        "false" -> JsonPrimitive(false)
                        "null" -> JsonNull
                        else -> when {
                            match("(") -> {
                                val args = mutableListOf<JsonElement>()
                                if (!match(")")) { do { args.add(parseExpr()) } while (match(",")); match(")") }
                                callBuiltin(t.v.lowercase(Locale.US), args)
                            }
                            t.v == "vars" && match(".") -> (peek() as? Tok.Ident)?.let { next(); vars[it.v] } ?: JsonNull
                            else -> locals[t.v] ?: vars[t.v] ?: JsonNull
                        }
                    }
                }
            }
        }

        private fun callBuiltin(name: String, a: List<JsonElement>): JsonElement {
            fun d(i: Int, def: Double = 0.0) = a.getOrNull(i)?.let(::toDouble) ?: def
            return when (name) {
                "min" -> numberElement(min(d(0), d(1)))
                "max" -> numberElement(max(d(0), d(1)))
                "abs" -> numberElement(abs(d(0)))
                "floor" -> numberElement(floor(d(0)))
                "ceil" -> numberElement(ceil(d(0)))
                "round" -> numberElement(round(d(0)))
                "sqrt" -> numberElement(sqrt(max(0.0, d(0))))
                "sin" -> numberElement(sin(d(0)))
                "cos" -> numberElement(cos(d(0)))
                "clamp" -> numberElement(d(0).coerceIn(min(d(1), d(2, 100.0)), max(d(1), d(2, 100.0))))
                "rand" -> numberElement(d(0) + random.nextDouble() * (d(1, 1.0) - d(0)))
                "randint" -> {
                    val lo = d(0).toInt(); val hi = d(1, 10.0).toInt()
                    JsonPrimitive(if (hi <= lo) lo else random.nextInt(lo, hi + 1))
                }
                "len" -> JsonPrimitive(when (val x = a.firstOrNull()) {
                    is JsonArray -> x.size; is JsonPrimitive -> x.content.length; is JsonObject -> x.size; else -> 0
                })
                "str" -> JsonPrimitive(a.firstOrNull()?.let { toBoundedDisplay(it) }.orEmpty())
                "num" -> numberElement(d(0))
                "int" -> JsonPrimitive(d(0).toInt())
                "pad" -> {
                    val base = a.firstOrNull()?.let { toBoundedDisplay(it) }.orEmpty()
                    val width = d(1, 2.0).toInt().coerceIn(1, 8)
                    JsonPrimitive(base.padStart(width, '0'))
                }
                "join" -> {
                    val arr = (a.firstOrNull() as? JsonArray).orEmpty()
                    val sep = a.getOrNull(1)?.let { toBoundedDisplay(it) } ?: ", "
                    val sb = StringBuilder()
                    for (i in arr.indices) {
                        if (i > 0) {
                            if (sb.length + sep.length > MAX_STRING_CHARS) throw BudgetExceeded()
                            sb.append(sep)
                        }
                        if (!appendDisplay(sb, arr[i], MAX_STRING_CHARS, 0, truncate = false)) throw BudgetExceeded()
                    }
                    JsonPrimitive(sb.toString())
                }
                else -> JsonNull
            }
        }

        private fun equalsVal(a: JsonElement, b: JsonElement, depth: Int = 0): Boolean {
            if (a == b) return true
            if (depth > MAX_NESTING_DEPTH) return false
            val da = toDoubleOrNull(a); val db = toDoubleOrNull(b)
            if (da != null && db != null) return da == db
            return when {
                a is JsonArray && b is JsonArray ->
                    a.size == b.size && a.indices.all { equalsVal(a[it], b[it], depth + 1) }
                a is JsonObject && b is JsonObject ->
                    a.size == b.size && a.all { (k, v) -> b[k]?.let { equalsVal(v, it, depth + 1) } == true }
                a is JsonNull && b is JsonPrimitive && b.isString -> b.content.isEmpty()
                b is JsonNull && a is JsonPrimitive && a.isString -> a.content.isEmpty()
                a is JsonPrimitive && b is JsonPrimitive -> a.content == b.content
                else -> false
            }
        }
    }
}
