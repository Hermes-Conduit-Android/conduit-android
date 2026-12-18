package app.conduit.android.assistant

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.conduit.android.ui.theme.ConduitMotion
import kotlin.math.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal const val ORB_IGNITION_START_SCALE = 0.76f
private val TriggerSweepSpec = tween<Float>(540, easing = LinearEasing)
private val TriggerFadeInSpec = tween<Float>(150, easing = LinearOutSlowInEasing)

/** Per-frame channels for the full-screen prismatic wave and reveal; evaluated in draw/graphicsLayer phases. */
internal data class AssistantTriggerFrame(
    val waveFrontY: Float = WAVE_END_Y,
    val waveAlpha: Float = 0f,
    val wavePhase: Float = 0f,
    val dispersion: Float = 0f,
    val edgeGlowAlpha: Float = 0f,
    val veilSweep: Float = 1f,
    val backdropBloom: Float = 0f,
    val orbWakeAlpha: Float = 0f,
    val reveal: Float = 1f,
) {
    val sideScale: Float get() = 0.93f + 0.07f * reveal
    val liftFraction: Float get() = 1f - reveal

    companion object {
        internal const val WAVE_START_Y = 1.08f
        internal const val WAVE_END_Y = -0.24f
        val Settled = AssistantTriggerFrame()

        fun evaluate(progress: Float, reduceMotion: Boolean): AssistantTriggerFrame {
            if (reduceMotion) return Settled
            val p = progress.coerceIn(0f, 1f)
            if (p >= 1f) return Settled
            val t = band(p, 0f, 0.96f)
            val travelEase = 0.55f * easeOut(t) + 0.45f * (1f - (1f - t) * (1f - t))
            return AssistantTriggerFrame(
                waveFrontY = WAVE_START_Y + (WAVE_END_Y - WAVE_START_Y) * travelEase,
                waveAlpha = (easeOut(band(p, 0f, 0.14f)) * (1f - smooth(band(p, 0.46f, 1f)))).coerceIn(0f, 1f),
                wavePhase = p * 6.2f,
                dispersion = pulse(band(p, 0f, 0.94f), peak = 0.30f),
                edgeGlowAlpha = (easeOut(band(p, 0f, 0.16f)) * (1f - smooth(band(p, 0.50f, 0.96f)))).coerceIn(0f, 1f),
                veilSweep = easeOut(band(p, 0f, 0.46f)),
                backdropBloom = pulse(band(p, 0f, 0.88f), peak = 0.22f),
                orbWakeAlpha = pulse(band(p, 0f, 0.56f), peak = 0.22f),
                reveal = easeOut(band(p, 0.04f, 0.50f)),
            )
        }

        /** Normalized crest Y (`0f` = top, `1f` = bottom) at horizontal fraction [nx]. */
        internal fun crestYAt(nx: Float, frame: AssistantTriggerFrame, rtlSign: Float): Float {
            val x = (nx - 0.5f) * rtlSign
            return frame.waveFrontY - 0.072f * cos(x * PI.toFloat()) - 0.042f * x +
                sin(x * 7.8f + frame.wavePhase * 1.15f) * 0.022f +
                sin(x * 13.5f - frame.wavePhase * 1.65f + 1.4f) * 0.011f +
                cos(x * 4.2f + frame.wavePhase * 0.72f - 0.8f) * 0.014f
        }

        /** Normalized secondary interference ripple Y trailing behind [crestYAt]. */
        internal fun trailingRippleYAt(nx: Float, frame: AssistantTriggerFrame, rtlSign: Float): Float {
            val x = (nx - 0.5f) * rtlSign
            return crestYAt(nx, frame, rtlSign) + 0.115f +
                0.018f * sin(x * 9.2f - frame.wavePhase * 1.85f + 0.9f) +
                0.009f * cos(x * 15.0f + frame.wavePhase * 1.2f)
        }

        private fun band(p: Float, s: Float, e: Float) = ((p - s) / (e - s)).coerceIn(0f, 1f)
        private fun easeOut(t: Float) = (1f - t.coerceIn(0f, 1f)).let { 1f - it * it * it }
        private fun smooth(t: Float) = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        private fun pulse(t: Float, peak: Float) = t.coerceIn(0f, 1f).let { c ->
            if (c <= 0f || c >= 1f) 0f else if (c < peak) easeOut(c / peak) else 1f - smooth((c - peak) / (1f - peak))
        }
    }
}

/** Layer-phase readers for entrance, full-screen wave, orb ignition, and dismissal. */
@Stable
internal class AssistantTriggerMotion(
    private val fadeAnim: Animatable<Float, *>,
    private val triggerAnim: Animatable<Float, *>,
    private val orbScaleAnim: Animatable<Float, *>,
    private val reduceMotion: Boolean,
) {
    val fadeAlpha: Float get() = fadeAnim.value
    val riseProgress: Float get() = if (reduceMotion) 1f else fadeAnim.value
    val triggerProgress: Float get() = triggerAnim.value
    val orbScale: Float get() = orbScaleAnim.value

    companion object {
        val Settled = AssistantTriggerMotion(Animatable(1f), Animatable(1f), Animatable(1f), reduceMotion = true)
    }
}

internal val LocalAssistantTriggerMotion = compositionLocalOf { AssistantTriggerMotion.Settled }

@Composable
internal fun rememberAssistantTriggerMotion(
    visible: Boolean, triggerGeneration: Int, reduceMotion: Boolean, emphasizeTrigger: Boolean,
): AssistantTriggerMotion {
    val skipWave = reduceMotion || !emphasizeTrigger
    val fadeAnim = remember { Animatable(0f) }
    val triggerAnim = remember { Animatable(if (skipWave) 1f else 0f) }
    val orbScaleAnim = remember { Animatable(if (skipWave) 1f else ORB_IGNITION_START_SCALE) }
    var lastGen by remember { mutableIntStateOf(Int.MIN_VALUE) }

    LaunchedEffect(triggerGeneration, visible, reduceMotion, emphasizeTrigger) {
        if (!visible) {
            triggerAnim.snapTo(1f); orbScaleAnim.snapTo(1f)
            fadeAnim.animateTo(0f, ConduitMotion.profileFadeOutSpec(reduceMotion))
            return@LaunchedEffect
        }
        val fresh = lastGen != triggerGeneration || fadeAnim.value < 0.05f
        lastGen = triggerGeneration
        if (reduceMotion) {
            triggerAnim.snapTo(1f); orbScaleAnim.snapTo(1f)
            if (fresh) fadeAnim.snapTo(0f)
            fadeAnim.animateTo(1f, ConduitMotion.settleSpec(true))
            return@LaunchedEffect
        }
        if (fresh) {
            fadeAnim.snapTo(0f)
            triggerAnim.snapTo(if (emphasizeTrigger) 0f else 1f)
            orbScaleAnim.snapTo(if (emphasizeTrigger) ORB_IGNITION_START_SCALE else 1f)
        }
        coroutineScope {
            launch { fadeAnim.animateTo(1f, if (fresh) TriggerFadeInSpec else ConduitMotion.settleSpec(false)) }
            if (triggerAnim.value < 1f) launch { triggerAnim.animateTo(1f, TriggerSweepSpec) }
            if (orbScaleAnim.value != 1f) launch { orbScaleAnim.animateTo(1f, ConduitMotion.overshootSpec(false)) }
        }
    }
    return remember(fadeAnim, triggerAnim, orbScaleAnim, reduceMotion) {
        AssistantTriggerMotion(fadeAnim, triggerAnim, orbScaleAnim, reduceMotion)
    }
}

/** Non-blocking full-screen prismatic wave overlay (AGSL on API 33+, matched Canvas fallback on API 26–32). */
@Composable
internal fun AssistantFullScreenWaveOverlay(
    motion: AssistantTriggerMotion, reduceMotion: Boolean, aura: Color, accent: Color, accentSoft: Color, isDark: Boolean, modifier: Modifier = Modifier,
) {
    if (reduceMotion) return
    val rtlSign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val crestPath = remember { Path() }
    val wakePath = remember { Path() }
    val ripplePath = remember { Path() }
    val agsl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        remember { runCatching { RuntimeShader(ASSISTANT_WAVE_AGSL).let { it to ShaderBrush(it) } }.getOrNull() }
    } else null

    Spacer(
        modifier.clearAndSetSemantics {}.drawBehind {
            val frame = AssistantTriggerFrame.evaluate(motion.triggerProgress, reduceMotion = false)
            if (frame.waveAlpha <= 0.003f || size.width <= 1f || size.height <= 1f) return@drawBehind
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agsl != null) {
                val (s, brush) = agsl
                s.setFloatUniform("uSize", size.width, size.height); s.setFloatUniform("uFrontY", frame.waveFrontY)
                s.setFloatUniform("uAlpha", frame.waveAlpha); s.setFloatUniform("uPhase", frame.wavePhase)
                s.setFloatUniform("uDispersion", frame.dispersion); s.setFloatUniform("uEdgeGlow", frame.edgeGlowAlpha)
                s.setFloatUniform("uRtlSign", rtlSign)
                s.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
                s.setFloatUniform("uAura", aura.red, aura.green, aura.blue)
                s.setFloatUniform("uAccent", accent.red, accent.green, accent.blue)
                s.setFloatUniform("uAccentSoft", accentSoft.red, accentSoft.green, accentSoft.blue)
                drawRect(brush)
            } else {
                drawWaveCanvasFallback(crestPath, wakePath, ripplePath, frame, rtlSign, isDark, aura, accent, accentSoft)
            }
        },
    )
}

/** Draws the fade-to-black bottom canvas and dual-tone ambient glow in the wave's wake. */
internal fun DrawScope.drawAssistantTriggerBackdrop(
    gradientStops: Array<Pair<Float, Color>>, aura: Color, accent: Color, isDark: Boolean, frame: AssistantTriggerFrame,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val startY = (size.height * (1f - frame.veilSweep) * 0.52f).coerceIn(0f, size.height - 1f)
    drawRect(Brush.verticalGradient(colorStops = gradientStops, startY = startY, endY = size.height))
    val b = frame.backdropBloom
    val center = Offset(size.width * 0.5f, size.height * 0.84f)
    drawGlow(center, (size.width * (0.68f + 0.16f * b)).coerceAtLeast(1f), aura.copy((if (isDark) 0.16f else 0.10f) + (if (isDark) 0.22f else 0.12f) * b))
    drawGlow(center, (size.width * (0.48f + 0.14f * b)).coerceAtLeast(1f), accent.copy((if (isDark) 0.11f else 0.06f) + (if (isDark) 0.20f else 0.11f) * b))
}

/** Draws the brief luminous wake bloom behind the LiquidOrb (outside any circular clip). */
internal fun DrawScope.drawAssistantOrbWake(aura: Color, accent: Color, accentSoft: Color, isDark: Boolean, frame: AssistantTriggerFrame) {
    if (frame.orbWakeAlpha <= 0.004f || size.width <= 1f || size.height <= 1f) return
    val a = frame.orbWakeAlpha
    val r = (min(size.width, size.height) * (0.52f + 0.36f * frame.reveal)).coerceAtLeast(1f)
    val hi = if (isDark) Color.White else accent
    drawCircle(
        Brush.radialGradient(
            0f to hi.copy((if (isDark) 0.34f else 0.18f) * a), 0.34f to accentSoft.copy((if (isDark) 0.42f else 0.24f) * a),
            0.68f to aura.copy((if (isDark) 0.24f else 0.14f) * a), 1f to Color.Transparent, center = center, radius = r,
        ),
        r, center,
    )
}

private fun DrawScope.drawGlow(center: Offset, radius: Float, color: Color) =
    drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), center, radius), radius, center)

private fun DrawScope.drawWaveCanvasFallback(
    crest: Path, wake: Path, ripple: Path, frame: AssistantTriggerFrame, rtlSign: Float,
    isDark: Boolean, aura: Color, accent: Color, accentSoft: Color,
) {
    val w = size.width
    val h = size.height
    val k = frame.waveAlpha * if (isDark) 1f else 0.78f
    val hi = if (isDark) Color.White else accentSoft
    crest.rewind()
    wake.rewind()
    ripple.rewind()
    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    var leftY = 0f
    var rightY = 0f
    for (i in 0..20) {
        val nx = i / 20f
        val px = nx * w
        val cy = AssistantTriggerFrame.crestYAt(nx, frame, rtlSign) * h
        val ry = AssistantTriggerFrame.trailingRippleYAt(nx, frame, rtlSign) * h
        minY = min(minY, cy)
        maxY = max(maxY, cy)
        if (i == 0) {
            leftY = cy
            crest.moveTo(0f, cy)
            wake.moveTo(0f, cy)
            ripple.moveTo(0f, ry)
        } else {
            crest.lineTo(px, cy)
            wake.lineTo(px, cy)
            ripple.lineTo(px, ry)
        }
        if (i == 20) rightY = cy
    }
    val wakeBottom = maxY + h * 0.36f
    wake.lineTo(w, wakeBottom)
    wake.lineTo(0f, wakeBottom)
    wake.close()
    fun stroke(px: Float) = Stroke(px, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val splitPx = h * (0.015f + 0.016f * frame.dispersion)

    drawPath(wake, Brush.verticalGradient(0f to accentSoft.copy(0.28f * k), 0.22f to accent.copy(0.22f * k), 0.56f to aura.copy(0.16f * k), 1f to Color.Transparent, startY = minY.coerceAtMost(wakeBottom - 1f), endY = wakeBottom))
    translate(top = -splitPx) {
        drawPath(crest, Brush.horizontalGradient(0f to aura.copy(0.42f * k), 0.5f to aura.copy(0.62f * k), 1f to aura.copy(0.42f * k)), style = stroke((h * 0.056f).coerceAtLeast(18.dp.toPx())))
    }
    val bodyBrush = Brush.horizontalGradient(0f to accent.copy(0.50f * k), 0.5f to accentSoft.copy(0.68f * k), 1f to accent.copy(0.50f * k))
    translate(top = splitPx * 0.65f) {
        drawPath(crest, bodyBrush, style = stroke((h * 0.032f).coerceAtLeast(10.dp.toPx())))
    }
    val crestBrush = Brush.horizontalGradient(0f to aura.copy(0.72f * k), 0.26f to accentSoft.copy(0.86f * k), 0.50f to hi.copy(0.94f * k), 0.74f to accent.copy(0.86f * k), 1f to aura.copy(0.72f * k))
    drawPath(crest, crestBrush, style = stroke((h * 0.016f).coerceAtLeast(5.dp.toPx())), alpha = 0.62f)
    drawPath(crest, crestBrush, style = stroke(2.4.dp.toPx()))
    val rippleBrush = Brush.horizontalGradient(0f to aura.copy(0.24f * k), 0.35f to accentSoft.copy(0.40f * k), 0.65f to aura.copy(0.44f * k), 1f to aura.copy(0.24f * k))
    drawPath(ripple, rippleBrush, style = stroke((splitPx * 0.55f).coerceAtLeast(3.dp.toPx())))
    val edgeA = frame.edgeGlowAlpha * if (isDark) 0.58f else 0.40f
    if (edgeA > 0.005f) {
        val r = (min(w, h) * 0.28f).coerceAtLeast(1f)
        val (lc, rc) = if (rtlSign > 0f) aura to accentSoft else accentSoft to aura
        drawGlow(Offset(0f, leftY), r, lc.copy(edgeA))
        drawGlow(Offset(w, rightY), r, rc.copy(edgeA))
    }
}

/** Analytical AGSL full-screen prismatic wave shader (API 33+, premultiplied RGBA). */
internal const val ASSISTANT_WAVE_AGSL = """
uniform float2 uSize;
uniform float uFrontY;
uniform float uAlpha;
uniform float uPhase;
uniform float uDispersion;
uniform float uEdgeGlow;
uniform float uRtlSign;
uniform float uIsDark;
uniform float3 uAura;
uniform float3 uAccent;
uniform float3 uAccentSoft;

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uSize, float2(1.0));
    float x = (uv.x - 0.5) * uRtlSign;
    float crestY = uFrontY - 0.072 * cos(x * 3.1415926) - 0.042 * x
        + sin(x * 7.8 + uPhase * 1.15) * 0.022 + sin(x * 13.5 - uPhase * 1.65 + 1.4) * 0.011
        + cos(x * 4.2 + uPhase * 0.72 - 0.8) * 0.014;
    float d = uv.y - crestY;
    if (d < -0.22 || d > 0.52) return half4(0.0);
    float split = (0.013 + 0.017 * uDispersion) * (0.85 + 0.30 * sin(x * 6.0 - uPhase));
    float dBlue = d + split, dGold = d - split, ahead = max(-dBlue, 0.0) / 0.076, leadFade = smoothstep(-0.21, -0.13, d);
    float leadAura = exp(-ahead * (0.45 + 0.55 * ahead)) * (1.0 - smoothstep(-0.005, 0.11, dBlue)) * leadFade;
    float shimmer = 0.68 + 0.32 * (0.5 + 0.5 * sin(x * 16.0 + uPhase * 2.1) * cos(x * 9.5 - uPhase * 1.4));
    float d2 = d - (0.115 + 0.018 * sin(x * 9.2 - uPhase * 1.85 + 0.9) + 0.009 * cos(x * 15.0 + uPhase * 1.2));
    float wake = smoothstep(-0.025, 0.045, d) * exp(-max(d, 0.0) / 0.195) * (1.0 - smoothstep(0.36, 0.50, d)) * (0.80 + 0.20 * sin(x * 5.2 + d * 11.0 - uPhase * 1.3));
    float3 wakeColor = mix(uAura, uAccent, clamp(0.50 + 0.38 * sin(x * 3.8 - uPhase * 0.8) - d * 1.15, 0.0, 1.0));
    float edgeH = exp(-min(uv.x, 1.0 - uv.x) / 0.042), edgeMeniscus = edgeH * exp(-(d * d) / 0.016) * leadFade * uEdgeGlow;
    float3 edgeColor = mix(uAura, uAccentSoft, smoothstep(-0.45, 0.45, x));
    float3 highlight = uIsDark > 0.5 ? float3(1.0, 0.985, 0.94) : mix(uAccentSoft, float3(1.0), 0.72);
    float wWake = wake * 0.36, wLead = leadAura * 0.40, wBlue = exp(-(dBlue * dBlue) / 0.00058) * 0.68, wGold = exp(-(dGold * dGold) / 0.00072) * 0.72;
    float wBloom = exp(-(d * d) / 0.00095) * (0.75 + 0.25 * shimmer) * 0.54, wCore = exp(-(d * d) / 0.00010) * shimmer * 0.92;
    float wRip = exp(-(d2 * d2) / 0.00042) * 0.44, wRipCore = exp(-(d2 * d2) / 0.00009) * shimmer * 0.36;
    float wEdge = edgeMeniscus * 0.66, wEdgeSpec = edgeMeniscus * edgeH * 0.30;
    float3 rgb = wakeColor * wWake + uAura * (wLead + wBlue + wRip) + uAccent * wGold + uAccentSoft * (wBloom + wRipCore) + highlight * (wCore + wEdgeSpec) + edgeColor * wEdge;
    float wSum = wWake + wLead + wBlue + wGold + wBloom + wCore + wRip + wRipCore + wEdge + wEdgeSpec;
    if (wSum <= 0.0001) return half4(0.0);
    float alpha = clamp((1.0 - exp(-wSum * 0.88 * (uIsDark > 0.5 ? 1.0 : 0.76))) * uAlpha, 0.0, uIsDark > 0.5 ? 0.90 : 0.78);
    return half4(clamp(rgb / wSum, 0.0, 1.0) * alpha, alpha);
}
"""
