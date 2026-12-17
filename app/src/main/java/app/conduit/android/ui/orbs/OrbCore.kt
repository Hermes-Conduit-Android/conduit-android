// Ported from thinking-orbs' official SwiftUI port, ThinkingOrbsKit
// (github.com/Jakubantalik/Libraries.dev, packages/thinking-orbs/ports/ios),
// MIT, © 2026 Jakub Antalik; full notice in ThinkingOrb.kt.
// spec 1.0.0 · thinking-orbs 0.3.1

package app.conduit.android.ui.orbs

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Which procedural orb animation to show. */
enum class OrbState(val mode: OrbMode) {
    Working(OrbMode.Orbits), Searching(OrbMode.Globe), Solving(OrbMode.Rubik),
    Listening(OrbMode.Wave), Connecting(OrbMode.Web), Weaving(OrbMode.Braid),
    Composing(OrbMode.Ribbon), Breathing(OrbMode.Ring), Shaping(OrbMode.Morph),
}

/** Tuned geometry presets in dp-equivalent points (separate designs, not a scale factor). */
enum class OrbSize(val px: Int) {
    Px64(64),
    Px20(20),
    ;

    val value: Double get() = px.toDouble()
}

enum class OrbMode { Orbits, Globe, Rubik, Wave, Web, Braid, Ribbon, Ring, Morph }

internal object OrbSpec {
    const val REDUCED_MOTION_T: Double = 0.6

    data class Preset(val speed: Double, val count: Double, val size: Double, val extra: Map<String, Double> = emptyMap())

    // Defaults shared across modes: rsPow = 0.6, rMin = 0.3 (only Morph overrides rMin = 0.25).
    val baseProfiles: Map<OrbMode, Map<String, Double>> = mapOf(
        OrbMode.Orbits to mapOf("orbitN" to 12.0, "ghostN" to 40.0, "ghostR" to 0.9, "ghostA" to 0.5, "particles" to 3.0, "partR" to 1.2, "partRDepth" to 1.6),
        OrbMode.Globe to mapOf("latRings" to 17.0, "lonDensity" to 44.0, "rBase" to 0.6, "rDepth" to 1.7, "rBoost" to 1.0, "inkFar" to 0.62, "inkSpan" to 0.54),
        OrbMode.Rubik to mapOf("latRings" to 15.0, "lonDensity" to 40.0, "moveCount" to 14.0, "rBase" to 0.6, "rDepth" to 1.7, "rActive" to 0.3, "inkFar" to 0.62, "inkSpan" to 0.54),
        OrbMode.Wave to mapOf("rings" to 15.0, "lonDensity" to 40.0, "rBase" to 0.6, "rDepth" to 1.7),
        OrbMode.Web to mapOf("nodeN" to 30.0, "thr" to 0.72, "signals" to 5.0, "nodeR" to 1.4, "nodeRDepth" to 1.8, "lineW" to 0.8),
        OrbMode.Braid to mapOf("strandN" to 52.0, "turns" to 3.0, "ghostN" to 150.0, "rBase" to 1.2, "rDepth" to 1.8),
        OrbMode.Ribbon to mapOf("lanes" to 5.0, "segs" to 88.0, "ghostN" to 150.0, "rBase" to 1.1, "rDepth" to 1.7),
        OrbMode.Ring to mapOf("lanes" to 5.0, "segs" to 88.0, "ghostN" to 0.0, "faceOn" to 1.0, "rBase" to 1.1, "rDepth" to 1.7),
        OrbMode.Morph to mapOf("rDot" to 0.021, "iconD" to 1.0, "rMin" to 0.25),
    )

    // Per-mode (Px64 to Px20) baked tuning.
    val presets: Map<OrbMode, Pair<Preset, Preset>> = mapOf(
        OrbMode.Orbits to (Preset(1.885, 1.0, 1.0) to Preset(3.9, 0.238, 2.4)),
        OrbMode.Globe to (Preset(2.015, 0.42, 1.15, mapOf("scanMul" to 4.08, "dimBase" to 0.45)) to Preset(2.665, 0.105, 1.75, mapOf("scanMul" to 4.335, "dimBase" to 0.45))),
        OrbMode.Rubik to (Preset(1.82, 0.35, 1.05) to Preset(1.95, 0.088, 1.9)),
        OrbMode.Wave to (Preset(4.388, 0.341, 1.0) to Preset(3.998, 0.105, 1.6)),
        OrbMode.Web to (Preset(3.315, 1.35, 0.95) to Preset(6.63, 0.25, 1.52)),
        OrbMode.Braid to (Preset(1.625, 0.5, 1.0) to Preset(2.75, 0.1125, 1.36)),
        OrbMode.Ribbon to (Preset(2.34, 0.25, 0.85, mapOf("spin" to 0.0, "bandMul" to 3.9, "wobMul" to 1.0)) to Preset(3.12, 0.051, 1.073, mapOf("spin" to 0.0, "bandMul" to 4.94, "wobMul" to 1.0))),
        OrbMode.Ring to (Preset(3.24, 0.25, 0.956, mapOf("spin" to 0.0, "bandMul" to 3.627, "wobMul" to 0.368)) to Preset(3.78, 0.028, 1.622, mapOf("spin" to 0.0, "bandMul" to 3.968, "wobMul" to 0.565))),
        OrbMode.Morph to (Preset(2.405, 0.702, 0.395, mapOf("spread" to 1.45)) to Preset(2.08, 0.53, 1.011, mapOf("spread" to 1.45))),
    )

    val countPairs = listOf("latRings" to "lonDensity", "rings" to "lonDensity", "lanes" to "segs")
    val countKeys = setOf("orbitN", "ghostN", "nodeN", "strandN", "signals")
    val radiusKeys = setOf("rBase", "rDepth", "rActive", "rDot", "ghostR", "partR", "partRDepth", "nodeR", "nodeRDepth")
}

internal data class ResolvedPreset(val mode: OrbMode, val speed: Double, val opts: Map<String, Double>)
internal data class OrbDot(var x: Double, var y: Double, var z: Double, var r: Double, var white: Double, var a: Double = 1.0)
internal data class OrbLine(var x1: Double, var y1: Double, var x2: Double, var y2: Double, var white: Double, var a: Double, var w: Double)
internal data class OrbFrame(val dots: List<OrbDot>, val lines: List<OrbLine>)

private val Z_COMPARATOR = Comparator<OrbDot> { a, b -> a.z.compareTo(b.z) }

/**
 * Reusable per-composable scratch buffers so animated orbs avoid steady-state
 * per-frame dot, line, list, and coordinate-array allocations on the UI thread.
 */
internal class OrbScratch {
    private val dotPool = ArrayList<OrbDot>()
    private val linePool = ArrayList<OrbLine>()
    private var dotUsed = 0
    private var lineUsed = 0
    private val dots = ArrayList<OrbDot>()
    private val lines = ArrayList<OrbLine>()
    private val frame = OrbFrame(dots, lines)
    val p = DoubleArray(3)
    val fib = DoubleArray(3)
    val ptA = DoubleArray(2)
    val ptB = DoubleArray(2)
    val morphX = DoubleArray(160)
    val morphY = DoubleArray(160)
    val morphSegs = DoubleArray(160)
    var rubikAmount = DoubleArray(0)
    var webNodes = DoubleArray(0)
    var webProj = DoubleArray(0)

    fun reset() {
        dotUsed = 0
        lineUsed = 0
        dots.clear()
        lines.clear()
    }

    fun addDot(x: Double, y: Double, z: Double, r: Double, white: Double, a: Double = 1.0, rMin: Double = 0.3) {
        if (a < 0.02) return
        val cr = max(rMin, r)
        val dot = if (dotUsed < dotPool.size) {
            dotPool[dotUsed].also { it.x = x; it.y = y; it.z = z; it.r = cr; it.white = white; it.a = a }
        } else {
            OrbDot(x, y, z, cr, white, a).also { dotPool.add(it) }
        }
        dotUsed++
        dots.add(dot)
    }

    fun addLine(x1: Double, y1: Double, x2: Double, y2: Double, white: Double, a: Double, w: Double) {
        if (a < 0.02) return
        val line = if (lineUsed < linePool.size) {
            linePool[lineUsed].also { it.x1 = x1; it.y1 = y1; it.x2 = x2; it.y2 = y2; it.white = white; it.a = a; it.w = w }
        } else {
            OrbLine(x1, y1, x2, y2, white, a, w).also { linePool.add(it) }
        }
        lineUsed++
        lines.add(line)
    }

    fun finish(): OrbFrame {
        dots.sortWith(Z_COMPARATOR)
        return frame
    }
}

private val presetCache = ConcurrentHashMap<Pair<OrbState, OrbSize>, ResolvedPreset>()

/** Resolves and caches a `(state, size)` pair for the lifetime of the process. */
internal fun resolvePreset(state: OrbState, size: OrbSize): ResolvedPreset =
    presetCache.computeIfAbsent(state to size) {
        val mode = state.mode
        val (p64, p20) = OrbSpec.presets.getValue(mode)
        val p = if (size == OrbSize.Px64) p64 else p20
        val o = OrbSpec.baseProfiles.getValue(mode).toMutableMap()
        if (p.count != 1.0) {
            val rt = sqrt(p.count)
            for ((a, b) in OrbSpec.countPairs) if (a in o && b in o) {
                o[a] = max(2.0, roundAwayFromZero(o.getValue(a) * rt))
                o[b] = max(2.0, roundAwayFromZero(o.getValue(b) * rt))
            }
            for (k in OrbSpec.countKeys) {
                // 0 means the mode opted out of that layer (e.g. Ring has no ghost sphere).
                o[k]?.takeIf { it != 0.0 }?.let { o[k] = max(1.0, roundAwayFromZero(it * p.count)) }
            }
            o["iconD"]?.let { o["iconD"] = max(0.02, it * p.count) }
        }
        if (p.size != 1.0) for (k in OrbSpec.radiusKeys) o[k]?.let { o[k] = it * p.size }
        o.putAll(p.extra)
        ResolvedPreset(mode, p.speed, o)
    }

internal fun orbFrame(
    preset: ResolvedPreset,
    size: Double,
    t: Double,
    scratch: OrbScratch = OrbScratch(),
): OrbFrame = when (preset.mode) {
    OrbMode.Orbits -> frameOrbits(size, t, preset.opts, scratch)
    OrbMode.Globe -> frameGlobe(size, t, preset.opts, scratch)
    OrbMode.Rubik -> frameRubik(size, t, preset.opts, scratch)
    OrbMode.Wave -> frameWave(size, t, preset.opts, scratch)
    OrbMode.Web -> frameWeb(size, t, preset.opts, scratch)
    OrbMode.Braid -> frameBraid(size, t, preset.opts, scratch)
    OrbMode.Ribbon, OrbMode.Ring -> frameRibbon(size, t, preset.opts, scratch)
    OrbMode.Morph -> frameMorph(size, t, preset.opts, scratch)
}

internal fun orbFrame(state: OrbState, size: OrbSize, t: Double, scratch: OrbScratch = OrbScratch()): OrbFrame =
    orbFrame(resolvePreset(state, size), size.value, t, scratch)

/** Matches Swift `.rounded(.toNearestOrAwayFromZero)` rather than JVM banker's rounding. */
internal fun roundAwayFromZero(v: Double): Double = if (v >= 0.0) floor(v + 0.5) else ceil(v - 0.5)

internal fun hashD(a: Double, b: Double): Double = frac(sin(a * 12.9898 + b * 78.233) * 43758.5453)

internal fun vnoise(x: Double, y: Double): Double {
    val xi = floor(x)
    val yi = floor(y)
    var fx = x - xi
    var fy = y - yi
    fx = fx * fx * (3.0 - 2.0 * fx)
    fy = fy * fy * (3.0 - 2.0 * fy)
    val a = hashD(xi, yi)
    val b = hashD(xi + 1.0, yi)
    val c = hashD(xi, yi + 1.0)
    val d = hashD(xi + 1.0, yi + 1.0)
    return a + (b - a) * fx + (c - a) * fy + (a - b - c + d) * fx * fy
}

private val GOLDEN_ANGLE: Double = PI * (3.0 - sqrt(5.0))

internal fun fibDir(i: Int, n: Int, out: DoubleArray) {
    val y = 1.0 - (2.0 * (i + 0.5)) / n
    val rad = sqrt(max(0.0, 1.0 - y * y))
    val a = i * GOLDEN_ANGLE
    out[0] = rad * cos(a)
    out[1] = y
    out[2] = rad * sin(a)
}

internal fun angleDelta(a: Double, b: Double): Double = atan2(sin(a - b), cos(a - b))
internal fun lerp(a: Double, b: Double, f: Double): Double = a + (b - a) * f
internal fun frac(x: Double): Double = x - floor(x)
internal fun positiveMod(value: Double, period: Double): Double = ((value % period) + period) % period
internal fun radiusScale(size: Double, pow: Double): Double = (size / 300.0).pow(pow)

/** Shared yaw + tilt orthographic projector centered at `(half, half)`, writing into a caller buffer. */
internal class Projector(yaw: Double, tilt: Double, private val half: Double, private val scale: Double = 1.0) {
    private val st = sin(tilt)
    private val ct = cos(tilt)
    private val sy = sin(yaw)
    private val cyw = cos(yaw)

    fun project(x: Double, y: Double, z: Double, out: DoubleArray) {
        val x1 = x * cyw + z * sy
        val z1 = -x * sy + z * cyw
        val y1 = y * ct - z1 * st
        out[0] = half + x1 * scale
        out[1] = half - y1 * scale
        out[2] = y * st + z1 * ct
    }
}

/** Drops invisible marks, clamps radii to [rMin], and stably z-sorts far→near (TimSort). */
internal fun finalizeFrame(dots: List<OrbDot>, lines: List<OrbLine> = emptyList(), rMin: Double = 0.3): OrbFrame {
    val visible = ArrayList<OrbDot>(dots.size)
    for (d in dots) {
        if (d.a >= 0.02) visible.add(if (d.r < rMin) d.copy(r = rMin) else d)
    }
    visible.sortWith(Z_COMPARATOR)
    return OrbFrame(visible, if (lines.isEmpty()) emptyList() else lines.filter { it.a >= 0.02 })
}
