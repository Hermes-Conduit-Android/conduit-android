// Ported from thinking-orbs' official SwiftUI port, ThinkingOrbsKit
// (github.com/Jakubantalik/Libraries.dev, packages/thinking-orbs/ports/ios),
// MIT, © 2026 Jakub Antalik; full notice in ThinkingOrb.kt.

package app.conduit.android.ui.orbs

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAU = 2.0 * PI
private fun Map<String, Double>.d(k: String, def: Double): Double = this[k] ?: def
private fun Map<String, Double>.n(k: String, def: Double): Int = (this[k] ?: def).toInt()
private fun depth01(z: Double, scale: Double = 1.0): Double = (z / scale + 1.0) / 2.0

private inline fun forEachRing(
    rings: Int,
    lonDensity: Double,
    body: (i: Int, cosLat: Double, sinLat: Double, lonCount: Int) -> Unit,
) {
    for (i in 0..rings) {
        val lat = -PI / 2.0 + (i.toDouble() / rings) * PI
        val cosLat = cos(lat)
        body(i, cosLat, sin(lat), max(1, roundAwayFromZero(abs(cosLat) * lonDensity).toInt()))
    }
}

private fun OrbScratch.addGhostSphere(n: Int, pt: Projector, r: Double, rs: Double, rMin: Double) {
    val p = this.p
    val d = this.fib
    for (i in 0 until n) {
        fibDir(i, n, d)
        pt.project(d[0] * r, d[1] * r, d[2] * r, p)
        addDot(p[0], p[1], p[2], 0.8 * rs, 0.78, 0.1 + 0.22 * depth01(p[2], r), rMin)
    }
}

// --- Orbits: tilted particle paths (working) ---

internal fun frameOrbits(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val r = half * 0.82
    val pt = Projector(t * 0.12, 0.3, half)
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val orbitN = o.n("orbitN", 12.0)
    val ghostN = o.n("ghostN", 40.0)
    val particles = o.n("particles", 3.0)
    val ghostR = o.d("ghostR", 0.9) * rs
    val ghostA = o.d("ghostA", 0.5)
    val partR = o.d("partR", 1.2)
    val partRDepth = o.d("partRDepth", 1.6)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    for (orb in 0 until orbitN) {
        val h1 = hashD(orb.toDouble(), 1.7)
        val h2 = hashD(orb.toDouble(), 5.2)
        val h3 = hashD(orb.toDouble(), 8.9)
        val ro = r * (0.45 + 0.52 * h1)
        val th = h1 * TAU
        val phi = acos(2.0 * h2 - 1.0)
        val nx = sin(phi) * cos(th)
        val ny = cos(phi)
        val nz = sin(phi) * sin(th)
        val ul = max(1e-6, sqrt(ny * ny + nx * nx))
        val ux = -ny / ul
        val uy = nx / ul
        val vx = -nz * uy
        val vy = nz * ux
        val vz = nx * uy - ny * ux
        val speed = (0.25 + 0.55 * h3) * if (h3 > 0.5) 1.0 else -1.0

        for (k in 0 until ghostN) {
            val a = (k.toDouble() / ghostN) * TAU
            val ca = cos(a)
            val sa = sin(a)
            pt.project((ux * ca + vx * sa) * ro, (uy * ca + vy * sa) * ro, (vz * sa) * ro, p)
            scratch.addDot(p[0], p[1], p[2], ghostR, 0.72, ghostA * (0.4 + 0.6 * depth01(p[2], ro)), rMin)
        }
        for (m in 0 until particles) {
            val a = t * speed + (m.toDouble() / particles) * TAU + h2 * 6.0
            val ca = cos(a)
            val sa = sin(a)
            pt.project((ux * ca + vx * sa) * ro, (uy * ca + vy * sa) * ro, (vz * sa) * ro, p)
            val depth = depth01(p[2], ro)
            scratch.addDot(p[0], p[1], p[2], (partR + partRDepth * depth) * rs, 0.3 - 0.22 * depth, 1.0, rMin)
        }
    }
    return scratch.finish()
}

// --- Lattice modes: globe (searching), rubik (solving), wave (listening) ---

private class RubikMove(val axis: Int, val lo: Double, val hi: Double, val ang: Double)

private val rubikMovesCache = ConcurrentHashMap<Int, List<RubikMove>>()

private fun rubikMoves(count: Int): List<RubikMove> = rubikMovesCache.computeIfAbsent(count) { n ->
    List(n) { i ->
        val axis = min(2, floor(hashD(i.toDouble(), 2.3) * 3.0).toInt())
        val lo = -1.0 + 0.5 * min(3, floor(hashD(i.toDouble(), 5.9) * 4.0).toInt())
        val dir = if (hashD(i.toDouble(), 7.7) < 0.5) 1.0 else -1.0
        RubikMove(axis, lo, lo + 0.5, dir * PI / 2.0)
    }
}

internal fun frameGlobe(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val spin = 0.5
    val half = size / 2.0
    val pt = Projector(t * spin, 0.4 + 0.06 * sin(t * 0.35), half, half * 0.82)
    val scan = t * (spin + (1.7 - spin) * o.d("scanMul", 1.0))
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val dimBase = o.d("dimBase", 1.0)
    val rBase = o.d("rBase", 0.6)
    val rDepth = o.d("rDepth", 1.7)
    val rBoost = o.d("rBoost", 1.0)
    val inkFar = o.d("inkFar", 0.62)
    val inkSpan = o.d("inkSpan", 0.54)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    forEachRing(o.n("latRings", 17.0), o.d("lonDensity", 44.0)) { _, cosLat, sinLat, lonCount ->
        for (lj in 0 until lonCount) {
            val lon = (lj.toDouble() / lonCount) * TAU
            pt.project(cosLat * cos(lon), sinLat, cosLat * sin(lon), p)
            val depth = depth01(p[2])
            val d = angleDelta(lon + t * spin, scan)
            val boost = exp(-(d * d) / 0.18) * max(0.0, p[2])
            scratch.addDot(p[0], p[1], p[2], (rBase + rDepth * depth + rBoost * boost) * rs, inkFar - inkSpan * depth, dimBase + (1.0 - dimBase) * min(1.0, boost), rMin)
        }
    }
    return scratch.finish()
}

internal fun frameRubik(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val pt = Projector(t * 0.55, 0.35 + 0.1 * sin(t * 0.9), half, half * 0.82)
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val moveCount = o.n("moveCount", 14.0)
    val moves = rubikMoves(moveCount)
    if (scratch.rubikAmount.size < moveCount) scratch.rubikAmount = DoubleArray(moveCount)
    val amount = scratch.rubikAmount
    amount.fill(0.0, 0, moveCount)
    var active = -1
    val tc = positiveMod(t, 2.0 * moveCount * 0.42 + 1.2)
    if (tc < 2.0 * moveCount * 0.42) {
        val slot = floor(tc / 0.42).toInt().coerceIn(0, 2 * moveCount - 1)
        val cl = min(1.0, (tc - slot * 0.42) / 0.42 / 0.7)
        val ep = 1.0 - (1.0 - cl).pow(3.0)
        val forward = slot < moveCount
        active = if (forward) slot else 2 * moveCount - 1 - slot
        for (i in 0 until active) amount[i] = 1.0
        amount[active] = if (forward) ep else 1.0 - ep
    }
    val rBase = o.d("rBase", 0.6)
    val rDepth = o.d("rDepth", 1.7)
    val rActive = o.d("rActive", 0.3)
    val inkFar = o.d("inkFar", 0.62)
    val inkSpan = o.d("inkSpan", 0.54)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    forEachRing(o.n("latRings", 15.0), o.d("lonDensity", 40.0)) { _, cosLat, sinLat, lonCount ->
        for (lj in 0 until lonCount) {
            val lon = (lj.toDouble() / lonCount) * TAU
            var x = cosLat * cos(lon)
            var y = sinLat
            var z = cosLat * sin(lon)
            var inActive = false
            for (i in moves.indices) {
                val amt = amount[i]
                if (amt <= 0.0) continue
                val mv = moves[i]
                val coord = when (mv.axis) { 0 -> x; 1 -> y; else -> z }
                if (coord < mv.lo || coord >= mv.hi) continue
                if (i == active) inActive = true
                val ca = cos(mv.ang * amt)
                val sa = sin(mv.ang * amt)
                when (mv.axis) {
                    0 -> { val y2 = y * ca - z * sa; z = y * sa + z * ca; y = y2 }
                    1 -> { val x2 = x * ca + z * sa; z = -x * sa + z * ca; x = x2 }
                    else -> { val x2 = x * ca - y * sa; y = x * sa + y * ca; x = x2 }
                }
            }
            pt.project(x, y, z, p)
            val depth = depth01(p[2])
            scratch.addDot(p[0], p[1], p[2], (rBase + rDepth * depth + if (inActive) rActive else 0.0) * rs, inkFar - inkSpan * depth - if (inActive) 0.14 else 0.0, 1.0, rMin)
        }
    }
    return scratch.finish()
}

internal fun frameWave(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val r = half * 0.874
    val pt = Projector(t * 0.18, 0.38, half)
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val rBase = o.d("rBase", 0.6)
    val rDepth = o.d("rDepth", 1.7)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    forEachRing(o.n("rings", 15.0), o.d("lonDensity", 40.0)) { ri, cosLat, sinLat, lonCount ->
        val w = 0.62 * sin(t * 2.1 - ri * 0.52) + 0.38 * sin(t * 1.27 + ri * 0.83)
        val rr = r * (0.88 + 0.105 * w)
        val crest = max(0.0, w)
        for (lj in 0 until lonCount) {
            val lon = (lj.toDouble() / lonCount) * TAU
            pt.project(cosLat * cos(lon) * rr, sinLat * rr, cosLat * sin(lon) * rr, p)
            val depth = depth01(p[2], r)
            scratch.addDot(p[0], p[1], p[2], (rBase + rDepth * depth) * (1.0 + 0.4 * crest) * rs, 0.66 - 0.56 * depth - 0.1 * crest, 1.0, rMin)
        }
    }
    return scratch.finish()
}

// --- Web: constellation wiring itself (connecting) ---

internal fun frameWeb(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val pt = Projector(t * 0.12, 0.32, half, half * 0.8 * o.d("spread", 1.0))
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val nodeN = o.n("nodeN", 30.0)
    val thr = o.d("thr", 0.72)
    val nodeR = o.d("nodeR", 1.4)
    val nodeRDepth = o.d("nodeRDepth", 1.8)
    val lineW = max(0.6, o.d("lineW", 0.8) * rs)
    val rMin = o.d("rMin", 0.3)

    if (scratch.webNodes.size < nodeN * 3) {
        scratch.webNodes = DoubleArray(nodeN * 3)
        scratch.webProj = DoubleArray(nodeN * 3)
    }
    val nodes = scratch.webNodes
    val proj = scratch.webProj
    val d = scratch.fib
    val p = scratch.p

    for (i in 0 until nodeN) {
        fibDir(i, nodeN, d)
        val x = d[0] + 0.6 * (vnoise(i * 0.31 + 9.0, t * 0.24) - 0.5)
        val y = d[1] + 0.6 * (vnoise(i * 0.53 + 27.0, t * 0.21) - 0.5)
        val z = d[2] + 0.6 * (vnoise(i * 0.77 + 55.0, t * 0.27) - 0.5)
        val l = sqrt(x * x + y * y + z * z)
        val b = i * 3
        nodes[b] = x / l
        nodes[b + 1] = y / l
        nodes[b + 2] = z / l
        pt.project(nodes[b], nodes[b + 1], nodes[b + 2], p)
        proj[b] = p[0]
        proj[b + 1] = p[1]
        proj[b + 2] = p[2]
    }

    for (i in 0 until nodeN) {
        val bi = i * 3
        val nix = nodes[bi]; val niy = nodes[bi + 1]; val niz = nodes[bi + 2]
        val pix = proj[bi]; val piy = proj[bi + 1]; val piz = proj[bi + 2]
        for (j in (i + 1) until nodeN) {
            val bj = j * 3
            val dx = nix - nodes[bj]
            val dy = niy - nodes[bj + 1]
            val dz = niz - nodes[bj + 2]
            val dist = sqrt(dx * dx + dy * dy + dz * dz)
            if (dist >= thr) continue
            scratch.addLine(pix, piy, proj[bj], proj[bj + 1], 0.42, (1.0 - dist / thr) * (0.3 + 0.55 * depth01((piz + proj[bj + 2]) / 2.0)), lineW)
        }
    }

    for (i in 0 until nodeN) {
        val bi = i * 3
        val depth = depth01(proj[bi + 2])
        val pulse = 1.0 + 0.25 * sin(t * 1.4 + i * 2.7)
        scratch.addDot(proj[bi], proj[bi + 1], proj[bi + 2], (nodeR + nodeRDepth * depth) * pulse * rs, 0.55 - 0.45 * depth, 1.0, rMin)
    }

    val signals = o.n("signals", 5.0)
    for (s in 0 until signals) {
        val st = t * 0.55 + s * 7.31
        val seg = floor(st)
        val a = floor(hashD(seg, s * 3.1 + 1.7) * nodeN).toInt().coerceIn(0, nodeN - 1)
        val b = floor(hashD(seg, s * 5.7 + 4.2) * nodeN).toInt().coerceIn(0, nodeN - 1)
        if (a == b) continue
        val f = frac(st)
        val ba = a * 3
        val bb = b * 3
        val x = lerp(nodes[ba], nodes[bb], f)
        val y = lerp(nodes[ba + 1], nodes[bb + 1], f)
        val z = lerp(nodes[ba + 2], nodes[bb + 2], f)
        val l = max(1e-6, sqrt(x * x + y * y + z * z))
        pt.project(x / l, y / l, z / l, p)
        val depth = depth01(p[2])
        scratch.addDot(p[0], p[1], p[2], (nodeR * 1.5 + nodeRDepth * depth) * rs, 0.05, 0.5 + 0.5 * depth, rMin)
    }
    return scratch.finish()
}

// --- Strands: braid (weaving), ribbon (composing), ring (breathing) ---

internal fun frameBraid(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val r = half * 0.76
    val pt = Projector(t * 0.4, 0.3, half)
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val ghostN = o.n("ghostN", 150.0)
    val strandN = o.n("strandN", 52.0)
    val turns = o.d("turns", 3.0)
    val rBase = o.d("rBase", 1.2)
    val rDepth = o.d("rDepth", 1.8)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    scratch.addGhostSphere(ghostN, pt, r, rs, rMin)
    for (s in 0 until 3) {
        val phase = (s / 3.0) * TAU
        for (i in 0 until strandN) {
            val u = (frac(i.toDouble() / strandN + t * 0.045) * 2.0 - 1.0) * 0.96
            val surf = sqrt(max(0.0, 1.0 - u * u))
            val endFade = min(1.0, (1.0 - abs(u)) / 0.1)
            val a = u * PI * turns + phase
            val weave = 1.0 + 0.075 * sin(u * PI * turns * 2.0 + phase * 2.0 + t * 0.8)
            val rr = surf * r * weave
            pt.project(cos(a) * rr, u * r * weave, sin(a) * rr, p)
            val depth = depth01(p[2], r)
            scratch.addDot(p[0], p[1], p[2], (rBase + rDepth * depth) * rs, 0.55 - 0.45 * depth, endFade * (0.45 + 0.55 * depth), rMin)
        }
    }
    return scratch.finish()
}

internal fun frameRibbon(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val half = size / 2.0
    val r = half * 0.78
    val spin = o.d("spin", 1.0)
    val camTilt = 0.3
    val faceOn = o.d("faceOn", 0.0) != 0.0
    val pt = Projector(t * 0.1 * spin, camTilt, half)
    val rs = radiusScale(size, o.d("rsPow", 0.6))
    val ghostN = o.n("ghostN", 150.0)
    val segs = o.n("segs", 88.0)
    val lanes = max(1, roundAwayFromZero(o.d("lanes", 5.0) * o.d("bandMul", 1.0)).toInt())
    val rBase = o.d("rBase", 1.1)
    val rDepth = o.d("rDepth", 1.7)
    val rMin = o.d("rMin", 0.3)
    val p = scratch.p

    scratch.addGhostSphere(ghostN, pt, r, rs, rMin)

    val ya = t * 0.24 * spin
    val ta = if (faceOn) -camTilt else 0.55 + 0.3 * sin(t * 0.18) * spin
    val ux = cos(ya)
    val uz = sin(ya)
    val vx = -uz * sin(ta)
    val vy = cos(ta)
    val vz = ux * sin(ta)
    val nx = -uz * vy
    val ny = uz * vx - ux * vz
    val nz = ux * vy

    val wobMul = o.d("wobMul", 1.0)
    val baseR = if (faceOn) r / (1.0 + 0.85 * 0.23 * wobMul) else r
    val halfSpan = (lanes - 1) / 2.0

    for (w in 0 until lanes) {
        val laneOff = (w - halfSpan) * 0.075
        val edge = abs(w - halfSpan) / max(1.0, halfSpan)
        for (k in 0 until segs) {
            val a = (k.toDouble() / segs) * TAU
            val wob = (0.16 * sin(a * 3.0 - t * 1.7 + w * 0.22) + 0.07 * sin(a * 5.0 + t * 1.1)) * wobMul
            val off = if (faceOn) laneOff else laneOff + wob
            val ca = cos(a)
            val sa = sin(a)
            val x = ux * ca + vx * sa + nx * off
            val y = vy * sa + ny * off
            val z = uz * ca + vz * sa + nz * off
            val rr = (if (faceOn) baseR * (1.0 + wob) else baseR) / sqrt(x * x + y * y + z * z)
            pt.project(x * rr, y * rr, z * rr, p)
            val depth = depth01(p[2], r)
            scratch.addDot(p[0], p[1], p[2], (rBase + rDepth * depth) * (1.0 - 0.25 * edge) * rs, 0.52 - 0.44 * depth + 0.18 * edge, 0.4 + 0.6 * depth, rMin)
        }
    }
    return scratch.finish()
}

// --- Morph: circle → triangle → square → circle (shaping) ---

private class PolyPath(val xs: DoubleArray, val ys: DoubleArray) {
    val segLengths = DoubleArray(xs.size)
    val total: Double

    init {
        var sum = 0.0
        for (i in xs.indices) {
            val j = (i + 1) % xs.size
            val dx = xs[j] - xs[i]
            val dy = ys[j] - ys[i]
            val l = sqrt(dx * dx + dy * dy)
            segLengths[i] = l
            sum += l
        }
        total = sum
    }

    fun point(f: Double, out: DoubleArray) {
        var target = f * total
        var i = 0
        while (target > segLengths[i] && i < xs.size - 1) target -= segLengths[i++]
        val j = (i + 1) % xs.size
        val ff = if (segLengths[i] != 0.0) min(1.0, target / segLengths[i]) else 0.0
        out[0] = lerp(xs[i], xs[j], ff)
        out[1] = lerp(ys[i], ys[j], ff)
    }
}

private val MORPH_TRIANGLE = PolyPath(doubleArrayOf(0.0, 0.24, -0.24), doubleArrayOf(-0.26, 0.16, 0.16))
private val MORPH_SQUARE = PolyPath(doubleArrayOf(0.0, 0.2, 0.2, -0.2, -0.2), doubleArrayOf(-0.2, -0.2, 0.2, 0.2, -0.2))

private fun morphShapePoint(index: Int, f: Double, out: DoubleArray) = when (index) {
    0 -> { val a = -PI / 2.0 + f * TAU; out[0] = cos(a) * 0.24; out[1] = sin(a) * 0.24 }
    1 -> MORPH_TRIANGLE.point(f, out)
    else -> MORPH_SQUARE.point(f, out)
}

internal fun frameMorph(size: Double, t: Double, o: Map<String, Double>, scratch: OrbScratch): OrbFrame {
    scratch.reset()
    val segDur = 2.3 // 1.4 hold + 0.9 morph
    val tc = positiveMod(t, segDur * 3.0)
    val k = floor(tc / segDur).toInt().coerceIn(0, 2)
    val local = tc - k * segDur
    val m = if (local > 1.4) ((local - 1.4) / 0.9).let { it * it * (3.0 - 2.0 * it) } else 0.0
    val sprd = o.d("spread", 1.0)
    val rMin = o.d("rMin", 0.3)

    val px = scratch.morphX
    val py = scratch.morphY
    val segLens = scratch.morphSegs
    val samples = px.size
    val ptA = scratch.ptA
    val ptB = scratch.ptB
    for (i in 0 until samples) {
        val f = i.toDouble() / samples
        morphShapePoint(k, f, ptA)
        morphShapePoint((k + 1) % 3, f, ptB)
        px[i] = lerp(ptA[0], ptB[0], m) * sprd
        py[i] = lerp(ptA[1], ptB[1], m) * sprd
    }

    var total = 0.0
    for (i in 0 until samples) {
        val j = (i + 1) % samples
        val dx = px[j] - px[i]
        val dy = py[j] - py[i]
        val l = sqrt(dx * dx + dy * dy)
        segLens[i] = l
        total += l
    }

    val n = max(6, roundAwayFromZero(34.0 * o.d("iconD", 1.0)).toInt())
    val dotR = max(0.35, o.d("rDot", 0.021) * 1.35 * sprd * size)
    val pulse = 1.0 + 0.02 * sin(local * 3.1)
    val c2 = size / 2.0

    var seg = 0
    var acc = 0.0
    for (k2 in 0 until n) {
        val target = (k2.toDouble() / n) * total
        while (acc + segLens[seg] < target && seg < samples - 1) acc += segLens[seg++]
        val j = (seg + 1) % samples
        val f = if (segLens[seg] != 0.0) min(1.0, (target - acc) / segLens[seg]) else 0.0
        val x = lerp(px[seg], px[j], f) * pulse
        val y = lerp(py[seg], py[j], f) * pulse
        scratch.addDot(c2 + x * size, c2 + y * size, 0.0, dotR, 0.1, 1.0, rMin)
    }
    return scratch.finish()
}
