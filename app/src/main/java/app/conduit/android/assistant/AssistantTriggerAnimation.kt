package app.conduit.android.assistant

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.conduit.android.ui.theme.ConduitMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Total duration of the non-blocking full-screen assistant wave transition. */
internal const val ASSISTANT_TRIGGER_DURATION_MS: Int = 540
internal const val ASSISTANT_TRIGGER_FADE_IN_MS: Int = 150
internal const val ORB_IGNITION_START_SCALE: Float = 0.76f

internal fun assistantTriggerSweepSpec(): TweenSpec<Float> = tween(
    durationMillis = ASSISTANT_TRIGGER_DURATION_MS,
    easing = LinearEasing,
)

internal fun assistantTriggerFadeInSpec(): TweenSpec<Float> = tween(
    durationMillis = ASSISTANT_TRIGGER_FADE_IN_MS,
    easing = LinearOutSlowInEasing,
)

/**
 * Pure per-frame channel values for the full-screen prismatic wave transition and
 * synchronized overlay reveal.
 *
 * Evaluated strictly inside draw and graphicsLayer phases from a linear `0f..1f` master
 * progress so zero recompositions happen while the animation runs. Under Reduce Motion
 * (or at rest, `progress == 1f`), every wave/sweep/offset collapses cleanly to neutral.
 */
internal data class AssistantTriggerFrame(
    val waveFrontY: Float,
    val waveAlpha: Float,
    val wavePhase: Float,
    val dispersion: Float,
    val edgeGlowAlpha: Float,
    val veilSweep: Float,
    val backdropBloom: Float,
    val orbWakeAlpha: Float,
    val orbRevealAlpha: Float,
    val orbLiftFraction: Float,
    val sideAlpha: Float,
    val sideScale: Float,
    val sideOffsetXFraction: Float,
    val sideLiftFraction: Float,
    val chromeAlpha: Float,
    val chromeLiftFraction: Float,
) {
    companion object {
        internal const val WAVE_START_Y: Float = 1.08f
        internal const val WAVE_END_Y: Float = -0.24f

        val Settled = AssistantTriggerFrame(
            waveFrontY = WAVE_END_Y,
            waveAlpha = 0f,
            wavePhase = 0f,
            dispersion = 0f,
            edgeGlowAlpha = 0f,
            veilSweep = 1f,
            backdropBloom = 0f,
            orbWakeAlpha = 0f,
            orbRevealAlpha = 1f,
            orbLiftFraction = 0f,
            sideAlpha = 1f,
            sideScale = 1f,
            sideOffsetXFraction = 0f,
            sideLiftFraction = 0f,
            chromeAlpha = 1f,
            chromeLiftFraction = 0f,
        )

        fun evaluate(progress: Float, reduceMotion: Boolean): AssistantTriggerFrame {
            if (reduceMotion) return Settled
            val p = progress.coerceIn(0f, 1f)
            if (p >= 1f) return Settled

            val travelT = interval(p, 0.00f, 0.96f)
            val travelEase = 0.55f * easeOutCubic(travelT) + 0.45f * easeOutQuad(travelT)
            val waveFrontY = WAVE_START_Y + (WAVE_END_Y - WAVE_START_Y) * travelEase

            val waveRise = easeOutCubic(interval(p, 0.00f, 0.14f))
            val waveFall = 1f - smoothstep(interval(p, 0.46f, 1.00f))
            val waveAlpha = (waveRise * waveFall).coerceIn(0f, 1f)
            val wavePhase = p * 6.2f
            val dispersion = pulseEnvelope(interval(p, 0.00f, 0.94f), peak = 0.30f)

            val edgeRise = easeOutCubic(interval(p, 0.00f, 0.16f))
            val edgeFall = 1f - smoothstep(interval(p, 0.50f, 0.96f))
            val edgeGlowAlpha = (edgeRise * edgeFall).coerceIn(0f, 1f)

            val veilSweep = easeOutCubic(interval(p, 0.00f, 0.46f))
            val backdropBloom = pulseEnvelope(interval(p, 0.00f, 0.88f), peak = 0.22f)
            val orbWakeAlpha = pulseEnvelope(interval(p, 0.00f, 0.56f), peak = 0.22f)

            val orbRevealAlpha = easeOutCubic(interval(p, 0.00f, 0.30f))
            val orbLiftFraction = 1f - easeOutCubic(interval(p, 0.00f, 0.48f))

            val sideProgress = easeOutCubic(interval(p, 0.06f, 0.58f))
            val sideAlpha = easeOutCubic(interval(p, 0.05f, 0.42f))
            val sideScale = 0.93f + 0.07f * sideProgress
            val sideOffsetXFraction = 1f - sideProgress
            val sideLiftFraction = 1f - sideProgress

            val chromeProgress = easeOutCubic(interval(p, 0.04f, 0.52f))
            val chromeAlpha = easeOutCubic(interval(p, 0.03f, 0.38f))
            val chromeLiftFraction = 1f - chromeProgress

            return AssistantTriggerFrame(
                waveFrontY = waveFrontY,
                waveAlpha = waveAlpha,
                wavePhase = wavePhase,
                dispersion = dispersion,
                edgeGlowAlpha = edgeGlowAlpha,
                veilSweep = veilSweep,
                backdropBloom = backdropBloom,
                orbWakeAlpha = orbWakeAlpha,
                orbRevealAlpha = orbRevealAlpha,
                orbLiftFraction = orbLiftFraction,
                sideAlpha = sideAlpha,
                sideScale = sideScale,
                sideOffsetXFraction = sideOffsetXFraction,
                sideLiftFraction = sideLiftFraction,
                chromeAlpha = chromeAlpha,
                chromeLiftFraction = chromeLiftFraction,
            )
        }

        /** Normalized crest Y coordinate (`0f` = top, `1f` = bottom) at horizontal fraction [nx]. */
        internal fun crestYAt(nx: Float, frame: AssistantTriggerFrame, rtlSign: Float): Float {
            val x = (nx - 0.5f) * rtlSign
            val bowArch = -0.072f * cos(x * PI.toFloat())
            val diagonalTilt = -0.042f * x
            val w1 = sin(x * 7.8f + frame.wavePhase * 1.15f) * 0.022f
            val w2 = sin(x * 13.5f - frame.wavePhase * 1.65f + 1.4f) * 0.011f
            val w3 = cos(x * 4.2f + frame.wavePhase * 0.72f - 0.8f) * 0.014f
            return frame.waveFrontY + bowArch + diagonalTilt + w1 + w2 + w3
        }

        /** Normalized secondary interference ripple Y trailing behind [crestYAt]. */
        internal fun trailingRippleYAt(nx: Float, frame: AssistantTriggerFrame, rtlSign: Float): Float {
            val x = (nx - 0.5f) * rtlSign
            val offset = 0.115f +
                0.018f * sin(x * 9.2f - frame.wavePhase * 1.85f + 0.9f) +
                0.009f * cos(x * 15.0f + frame.wavePhase * 1.2f)
            return crestYAt(nx, frame, rtlSign) + offset
        }

        private fun interval(p: Float, start: Float, end: Float): Float =
            ((p - start) / (end - start)).coerceIn(0f, 1f)

        private fun easeOutQuad(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv
        }

        private fun easeOutCubic(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        private fun smoothstep(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        /** C1-continuous rise-and-decay envelope peaking at `1f` at [peak] and returning to `0f` at `1f`. */
        private fun pulseEnvelope(t: Float, peak: Float): Float {
            val c = t.coerceIn(0f, 1f)
            if (c <= 0f || c >= 1f) return 0f
            return if (c < peak) {
                easeOutCubic(c / peak)
            } else {
                1f - smoothstep((c - peak) / (1f - peak))
            }
        }
    }
}

/** Layer-phase readers for [AssistantScaffold]'s entrance, full-screen wave, and dismissal. */
@Stable
internal class AssistantScaffoldMotionState(
    private val fadeAnim: Animatable<Float, *>,
    private val riseAnim: Animatable<Float, *>,
    private val triggerAnim: Animatable<Float, *>,
) {
    val fadeAlpha: Float get() = fadeAnim.value
    val riseProgress: Float get() = riseAnim.value
    val triggerProgress: Float get() = triggerAnim.value
}

@Composable
internal fun rememberAssistantScaffoldMotion(
    visible: Boolean,
    triggerGeneration: Int,
    reduceMotion: Boolean,
    emphasizeTrigger: Boolean,
): AssistantScaffoldMotionState {
    val fadeAnim = remember { Animatable(0f) }
    val riseAnim = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val triggerAnim = remember { Animatable(if (reduceMotion || !emphasizeTrigger) 1f else 0f) }
    var lastPlayedGeneration by remember { mutableIntStateOf(Int.MIN_VALUE) }

    LaunchedEffect(triggerGeneration, visible, reduceMotion, emphasizeTrigger) {
        if (!visible) {
            triggerAnim.snapTo(1f)
            if (reduceMotion) {
                riseAnim.snapTo(1f)
                fadeAnim.animateTo(0f, ConduitMotion.profileFadeOutSpec(reduceMotion = true))
            } else {
                coroutineScope {
                    launch { fadeAnim.animateTo(0f, ConduitMotion.profileFadeOutSpec(reduceMotion = false)) }
                    launch { riseAnim.animateTo(0f, ConduitMotion.profileFadeOutSpec(reduceMotion = false)) }
                }
            }
            return@LaunchedEffect
        }

        val isFreshTrigger = lastPlayedGeneration != triggerGeneration || fadeAnim.value < 0.05f
        lastPlayedGeneration = triggerGeneration
        if (reduceMotion) {
            triggerAnim.snapTo(1f)
            riseAnim.snapTo(1f)
            if (isFreshTrigger) fadeAnim.snapTo(0f)
            fadeAnim.animateTo(1f, ConduitMotion.settleSpec(reduceMotion = true))
        } else if (isFreshTrigger) {
            fadeAnim.snapTo(0f)
            riseAnim.snapTo(0f)
            triggerAnim.snapTo(if (emphasizeTrigger) 0f else 1f)
            coroutineScope {
                launch { fadeAnim.animateTo(1f, assistantTriggerFadeInSpec()) }
                launch { riseAnim.animateTo(1f, ConduitMotion.responseSpec(reduceMotion = false)) }
                if (emphasizeTrigger) {
                    launch { triggerAnim.animateTo(1f, assistantTriggerSweepSpec()) }
                }
            }
        } else {
            coroutineScope {
                launch { fadeAnim.animateTo(1f, ConduitMotion.settleSpec(reduceMotion = false)) }
                launch { riseAnim.animateTo(1f, ConduitMotion.responseSpec(reduceMotion = false)) }
                if (triggerAnim.value < 1f) {
                    launch { triggerAnim.animateTo(1f, assistantTriggerSweepSpec()) }
                }
            }
        }
    }

    return remember(fadeAnim, riseAnim, triggerAnim) {
        AssistantScaffoldMotionState(fadeAnim, riseAnim, triggerAnim)
    }
}

/** Layer-phase readers for [AssistantReadyStage]'s orb wake and control settle. */
@Stable
internal class AssistantOrbIgnitionState(
    private val progressAnim: Animatable<Float, *>,
    private val orbScaleAnim: Animatable<Float, *>,
) {
    val progress: Float get() = progressAnim.value
    val orbScale: Float get() = orbScaleAnim.value
}

@Composable
internal fun rememberAssistantOrbIgnition(
    triggerGeneration: Int,
    reduceMotion: Boolean,
): AssistantOrbIgnitionState {
    val progressAnim = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val orbScaleAnim = remember { Animatable(if (reduceMotion) 1f else ORB_IGNITION_START_SCALE) }

    LaunchedEffect(triggerGeneration, reduceMotion) {
        if (reduceMotion) {
            progressAnim.snapTo(1f)
            orbScaleAnim.snapTo(1f)
            return@LaunchedEffect
        }
        progressAnim.snapTo(0f)
        orbScaleAnim.snapTo(ORB_IGNITION_START_SCALE)
        coroutineScope {
            launch { progressAnim.animateTo(1f, assistantTriggerSweepSpec()) }
            launch { orbScaleAnim.animateTo(1f, ConduitMotion.overshootSpec(reduceMotion = false)) }
        }
    }

    return remember(progressAnim, orbScaleAnim) {
        AssistantOrbIgnitionState(progressAnim, orbScaleAnim)
    }
}

/**
 * Full-screen non-blocking prismatic caustic wave overlay sweeping over the screen transition.
 *
 * Uses an analytical AGSL [RuntimeShader] on API 33+ with a matched multi-harmonic Canvas path
 * fallback on API 26–32 (or if shader compilation is unavailable). Evaluates [motion.triggerProgress]
 * strictly in the draw phase for zero recompositions, short-circuits at rest or under Reduce Motion,
 * and carries no touch or semantics handlers so underlying controls stay immediately interactive.
 */
@Composable
internal fun AssistantFullScreenWaveOverlay(
    motion: AssistantScaffoldMotionState,
    reduceMotion: Boolean,
    aura: Color,
    accent: Color,
    accentSoft: Color,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    if (reduceMotion) return
    val rtlSign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val canvasScratch = remember { AssistantWaveCanvasScratch() }
    val agslState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        rememberAssistantWaveShader()
    } else {
        null
    }

    Spacer(
        modifier = modifier
            .clearAndSetSemantics {}
            .drawBehind {
                val frame = AssistantTriggerFrame.evaluate(motion.triggerProgress, reduceMotion = false)
                if (frame.waveAlpha <= 0.003f) return@drawBehind
                if (size.width <= 1f || size.height <= 1f) return@drawBehind

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslState != null) {
                    drawAssistantWaveAgsl(
                        agsl = agslState,
                        frame = frame,
                        rtlSign = rtlSign,
                        isDark = isDark,
                        aura = aura,
                        accent = accent,
                        accentSoft = accentSoft,
                    )
                } else {
                    drawAssistantWaveCanvasFallback(
                        scratch = canvasScratch,
                        frame = frame,
                        rtlSign = rtlSign,
                        isDark = isDark,
                        aura = aura,
                        accent = accent,
                        accentSoft = accentSoft,
                    )
                }
            },
    )
}

/**
 * Draws the unbounded fade-to-black bottom canvas and dual-tone ambient glow, sweeping upward
 * in the wake of the full-screen wave on fresh invocation.
 */
internal fun DrawScope.drawAssistantTriggerBackdrop(
    gradientStops: Array<Pair<Float, Color>>,
    aura: Color,
    accent: Color,
    isDark: Boolean,
    frame: AssistantTriggerFrame,
) {
    if (size.width <= 1f || size.height <= 1f) return

    val sweepStartY = (size.height * (1f - frame.veilSweep) * 0.52f).coerceIn(0f, size.height - 1f)
    drawRect(
        brush = Brush.verticalGradient(
            colorStops = gradientStops,
            startY = sweepStartY,
            endY = size.height,
        ),
    )

    val bloom = frame.backdropBloom
    val orbCenter = Offset(size.width * 0.5f, size.height * 0.84f)
    val auraAlpha = (if (isDark) 0.16f else 0.10f) + (if (isDark) 0.22f else 0.12f) * bloom
    val warmAlpha = (if (isDark) 0.11f else 0.06f) + (if (isDark) 0.20f else 0.11f) * bloom
    val auraReach = (size.width * (0.68f + 0.16f * bloom)).coerceAtLeast(1f)
    val warmReach = (size.width * (0.48f + 0.14f * bloom)).coerceAtLeast(1f)

    drawCircle(
        brush = Brush.radialGradient(listOf(aura.copy(alpha = auraAlpha), Color.Transparent), orbCenter, auraReach),
        radius = auraReach,
        center = orbCenter,
    )
    drawCircle(
        brush = Brush.radialGradient(listOf(accent.copy(alpha = warmAlpha), Color.Transparent), orbCenter, warmReach),
        radius = warmReach,
        center = orbCenter,
    )
}

/**
 * Draws a brief luminous wake bloom behind the LiquidOrb as the full-screen wave launches from
 * the bottom center. Must be attached outside any circular clip.
 */
internal fun DrawScope.drawAssistantOrbWake(
    aura: Color,
    accent: Color,
    accentSoft: Color,
    isDark: Boolean,
    frame: AssistantTriggerFrame,
) {
    if (frame.orbWakeAlpha <= 0.004f || size.width <= 1f || size.height <= 1f) return
    val minDim = min(size.width, size.height)
    val a = frame.orbWakeAlpha
    val bloomRadius = (minDim * (0.52f + 0.36f * (1f - frame.orbLiftFraction))).coerceAtLeast(1f)
    val highlight = if (isDark) Color.White else accent

    drawCircle(
        brush = Brush.radialGradient(
            0.00f to highlight.copy(alpha = (if (isDark) 0.34f else 0.18f) * a),
            0.34f to accentSoft.copy(alpha = (if (isDark) 0.42f else 0.24f) * a),
            0.68f to aura.copy(alpha = (if (isDark) 0.24f else 0.14f) * a),
            1.00f to Color.Transparent,
            center = center,
            radius = bloomRadius,
        ),
        radius = bloomRadius,
        center = center,
    )
}

internal class AssistantWaveCanvasScratch {
    val wakePath = Path()
    val crestPath = Path()
    val ripplePath = Path()
}

private const val WAVE_CANVAS_SEGMENTS = 24

/**
 * API 26–32 Canvas renderer matching the AGSL prismatic wave: sculpted undulating aurora wake,
 * leading blue aura dispersion, warm gold/accent body ribbon, specular caustic ridge, trailing
 * interference ripple, and left/right bezel meniscus catchlights.
 */
internal fun DrawScope.drawAssistantWaveCanvasFallback(
    scratch: AssistantWaveCanvasScratch,
    frame: AssistantTriggerFrame,
    rtlSign: Float,
    isDark: Boolean,
    aura: Color,
    accent: Color,
    accentSoft: Color,
) {
    val w = size.width
    val h = size.height
    val intensity = frame.waveAlpha * if (isDark) 1f else 0.78f
    val highlight = if (isDark) Color.White else accentSoft

    scratch.crestPath.rewind()
    scratch.wakePath.rewind()
    scratch.ripplePath.rewind()

    var minCrestY = Float.POSITIVE_INFINITY
    var maxCrestY = Float.NEGATIVE_INFINITY
    var leftEdgeY = 0f
    var rightEdgeY = 0f

    for (i in 0..WAVE_CANVAS_SEGMENTS) {
        val nx = i.toFloat() / WAVE_CANVAS_SEGMENTS
        val px = nx * w
        val cy = AssistantTriggerFrame.crestYAt(nx, frame, rtlSign) * h
        val ry = AssistantTriggerFrame.trailingRippleYAt(nx, frame, rtlSign) * h
        if (cy < minCrestY) minCrestY = cy
        if (cy > maxCrestY) maxCrestY = cy
        if (i == 0) {
            leftEdgeY = cy
            scratch.crestPath.moveTo(px, cy)
            scratch.wakePath.moveTo(px, cy)
            scratch.ripplePath.moveTo(px, ry)
        } else {
            scratch.crestPath.lineTo(px, cy)
            scratch.wakePath.lineTo(px, cy)
            scratch.ripplePath.lineTo(px, ry)
        }
        if (i == WAVE_CANVAS_SEGMENTS) rightEdgeY = cy
    }

    val wakeBottomY = maxCrestY + h * 0.36f
    scratch.wakePath.lineTo(w, wakeBottomY)
    scratch.wakePath.lineTo(0f, wakeBottomY)
    scratch.wakePath.close()

    // 1. Trailing full-screen aurora wake wash behind the wave crest.
    val wakeStartY = minCrestY.coerceAtMost(wakeBottomY - 1f)
    drawPath(
        path = scratch.wakePath,
        brush = Brush.verticalGradient(
            0.00f to accentSoft.copy(alpha = 0.28f * intensity),
            0.22f to accent.copy(alpha = 0.22f * intensity),
            0.56f to aura.copy(alpha = 0.16f * intensity),
            1.00f to Color.Transparent,
            startY = wakeStartY,
            endY = wakeBottomY,
        ),
    )

    // 2. Leading chromatic Aura halo pushing ahead of the crest.
    val splitPx = h * (0.015f + 0.016f * frame.dispersion)
    val auraHaloWidth = (h * 0.056f).coerceAtLeast(18.dp.toPx())
    val bodyWidth = (h * 0.032f).coerceAtLeast(10.dp.toPx())
    val causticGlowWidth = (h * 0.016f).coerceAtLeast(5.dp.toPx())
    val causticCoreWidth = 2.4.dp.toPx()

    translate(top = -splitPx) {
        drawPath(
            path = scratch.crestPath,
            brush = Brush.horizontalGradient(
                0.00f to aura.copy(alpha = 0.42f * intensity),
                0.50f to aura.copy(alpha = 0.62f * intensity),
                1.00f to aura.copy(alpha = 0.42f * intensity),
            ),
            style = Stroke(width = auraHaloWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    // 3. Warm gold/accent chromatic body ribbon & specular caustic ridge.
    val crestBrush = Brush.horizontalGradient(
        0.00f to aura.copy(alpha = 0.72f * intensity),
        0.26f to accentSoft.copy(alpha = 0.86f * intensity),
        0.50f to highlight.copy(alpha = 0.94f * intensity),
        0.74f to accent.copy(alpha = 0.86f * intensity),
        1.00f to aura.copy(alpha = 0.72f * intensity),
    )
    translate(top = splitPx * 0.65f) {
        drawPath(
            path = scratch.crestPath,
            brush = Brush.horizontalGradient(
                0.00f to accent.copy(alpha = 0.50f * intensity),
                0.50f to accentSoft.copy(alpha = 0.68f * intensity),
                1.00f to accent.copy(alpha = 0.50f * intensity),
            ),
            style = Stroke(width = bodyWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
    drawPath(
        path = scratch.crestPath,
        brush = crestBrush,
        style = Stroke(width = causticGlowWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        alpha = 0.62f,
    )
    drawPath(
        path = scratch.crestPath,
        brush = crestBrush,
        style = Stroke(width = causticCoreWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    // 4. Secondary trailing interference ripple for layered fluid depth.
    drawPath(
        path = scratch.ripplePath,
        brush = Brush.horizontalGradient(
            0.00f to aura.copy(alpha = 0.24f * intensity),
            0.35f to accentSoft.copy(alpha = 0.40f * intensity),
            0.65f to aura.copy(alpha = 0.44f * intensity),
            1.00f to aura.copy(alpha = 0.24f * intensity),
        ),
        style = Stroke(width = (splitPx * 0.55f).coerceAtLeast(3.dp.toPx()), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    // 5. Screen-edge bezel meniscus catchlights climbing both edges with the wave.
    val edgeAlpha = frame.edgeGlowAlpha * if (isDark) 0.58f else 0.40f
    if (edgeAlpha > 0.005f) {
        val edgeRadius = (min(w, h) * 0.28f).coerceAtLeast(1f)
        val leftColor = if (rtlSign > 0f) aura else accentSoft
        val rightColor = if (rtlSign > 0f) accentSoft else aura
        drawCircle(
            brush = Brush.radialGradient(
                listOf(leftColor.copy(alpha = edgeAlpha), Color.Transparent),
                center = Offset(0f, leftEdgeY),
                radius = edgeRadius,
            ),
            radius = edgeRadius,
            center = Offset(0f, leftEdgeY),
        )
        drawCircle(
            brush = Brush.radialGradient(
                listOf(rightColor.copy(alpha = edgeAlpha), Color.Transparent),
                center = Offset(w, rightEdgeY),
                radius = edgeRadius,
            ),
            radius = edgeRadius,
            center = Offset(w, rightEdgeY),
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AssistantWaveAgslState(
    val shader: RuntimeShader,
    val brush: ShaderBrush,
)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun rememberAssistantWaveShader(): AssistantWaveAgslState? = remember {
    runCatching {
        val shader = RuntimeShader(ASSISTANT_WAVE_AGSL)
        AssistantWaveAgslState(shader = shader, brush = ShaderBrush(shader))
    }.getOrNull()
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun DrawScope.drawAssistantWaveAgsl(
    agsl: AssistantWaveAgslState,
    frame: AssistantTriggerFrame,
    rtlSign: Float,
    isDark: Boolean,
    aura: Color,
    accent: Color,
    accentSoft: Color,
) {
    val shader = agsl.shader
    shader.setFloatUniform("uSize", size.width, size.height)
    shader.setFloatUniform("uFrontY", frame.waveFrontY)
    shader.setFloatUniform("uAlpha", frame.waveAlpha)
    shader.setFloatUniform("uPhase", frame.wavePhase)
    shader.setFloatUniform("uDispersion", frame.dispersion)
    shader.setFloatUniform("uEdgeGlow", frame.edgeGlowAlpha)
    shader.setFloatUniform("uRtlSign", rtlSign)
    shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
    shader.setFloatUniform("uAura", aura.red, aura.green, aura.blue)
    shader.setFloatUniform("uAccent", accent.red, accent.green, accent.blue)
    shader.setFloatUniform("uAccentSoft", accentSoft.red, accentSoft.green, accentSoft.blue)
    drawRect(brush = agsl.brush)
}

/**
 * Analytical AGSL full-screen prismatic liquid-light wave shader (API 33+).
 *
 * Renders an upward-sweeping bowed liquid meniscus with chromatic dispersion (leading Aura blue,
 * trailing Accent gold, crisp caustic specular ridge), a counter-flowing secondary interference
 * ripple, a silky aurora transition wake, and screen-edge meniscus catchlights. Pixels outside
 * the active wave band early-out in a few ALU ops; output is strictly premultiplied RGBA.
 */
internal const val ASSISTANT_WAVE_AGSL: String = """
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

    float bowArch = -0.072 * cos(x * 3.1415926);
    float tilt = -0.042 * x;
    float w1 = sin(x * 7.8 + uPhase * 1.15) * 0.022;
    float w2 = sin(x * 13.5 - uPhase * 1.65 + 1.4) * 0.011;
    float w3 = cos(x * 4.2 + uPhase * 0.72 - 0.8) * 0.014;
    float crestY = uFrontY + bowArch + tilt + w1 + w2 + w3;

    float d = uv.y - crestY;
    if (d < -0.22 || d > 0.52) return half4(0.0);

    float split = (0.013 + 0.017 * uDispersion) * (0.85 + 0.30 * sin(x * 6.0 - uPhase));
    float dBlue = d + split;
    float dGold = d - split;

    float ahead = max(-dBlue, 0.0) / 0.076;
    float leadFade = smoothstep(-0.21, -0.13, d);
    float leadAura = exp(-ahead * (0.45 + 0.55 * ahead)) * (1.0 - smoothstep(-0.005, 0.11, dBlue)) * leadFade;
    float blueRibbon = exp(-(dBlue * dBlue) / 0.00058);
    float goldRibbon = exp(-(dGold * dGold) / 0.00072);

    float shimmer = 0.68 + 0.32 * (0.5 + 0.5 * sin(x * 16.0 + uPhase * 2.1) * cos(x * 9.5 - uPhase * 1.4));
    float causticCore = exp(-(d * d) / 0.00010) * shimmer;
    float causticBloom = exp(-(d * d) / 0.00095) * (0.75 + 0.25 * shimmer);

    float rippleOffset = 0.115
        + 0.018 * sin(x * 9.2 - uPhase * 1.85 + 0.9)
        + 0.009 * cos(x * 15.0 + uPhase * 1.2);
    float d2 = d - rippleOffset;
    float rippleBand = exp(-(d2 * d2) / 0.00042);
    float rippleCore = exp(-(d2 * d2) / 0.00009) * shimmer;

    float wakeRise = smoothstep(-0.025, 0.045, d);
    float wakeDecay = exp(-max(d, 0.0) / 0.195) * (1.0 - smoothstep(0.36, 0.50, d));
    float wakeFlow = 0.80 + 0.20 * sin(x * 5.2 + d * 11.0 - uPhase * 1.3);
    float wake = wakeRise * wakeDecay * wakeFlow;
    float wakeMix = clamp(0.50 + 0.38 * sin(x * 3.8 - uPhase * 0.8) - d * 1.15, 0.0, 1.0);
    float3 wakeColor = mix(uAura, uAccent, wakeMix);

    float edgeDist = min(uv.x, 1.0 - uv.x);
    float edgeH = exp(-edgeDist / 0.042);
    float edgeV = exp(-(d * d) / 0.016) * leadFade;
    float edgeMeniscus = edgeH * edgeV * uEdgeGlow;
    float3 edgeColor = mix(uAura, uAccentSoft, smoothstep(-0.45, 0.45, x));

    float3 highlight = uIsDark > 0.5 ? float3(1.0, 0.985, 0.94) : mix(uAccentSoft, float3(1.0), 0.72);
    float themeGain = uIsDark > 0.5 ? 1.0 : 0.76;

    float wWake = wake * 0.36;
    float wLead = leadAura * 0.40;
    float wBlue = blueRibbon * 0.68;
    float wGold = goldRibbon * 0.72;
    float wBloom = causticBloom * 0.54;
    float wCore = causticCore * 0.92;
    float wRip = rippleBand * 0.44;
    float wRipCore = rippleCore * 0.36;
    float wEdge = edgeMeniscus * 0.66;
    float wEdgeSpec = edgeMeniscus * edgeH * 0.30;

    float3 rgbSum = wakeColor * wWake
        + uAura * (wLead + wBlue + wRip)
        + uAccent * wGold
        + uAccentSoft * (wBloom + wRipCore)
        + highlight * (wCore + wEdgeSpec)
        + edgeColor * wEdge;
    float weightSum = wWake + wLead + wBlue + wGold + wBloom + wCore + wRip + wRipCore + wEdge + wEdgeSpec;

    if (weightSum <= 0.0001) return half4(0.0);

    float3 color = clamp(rgbSum / weightSum, 0.0, 1.0);
    float maxAlpha = uIsDark > 0.5 ? 0.90 : 0.78;
    float alpha = clamp((1.0 - exp(-weightSum * 0.88 * themeGain)) * uAlpha, 0.0, maxAlpha);
    return half4(color * alpha, alpha);
}
"""
