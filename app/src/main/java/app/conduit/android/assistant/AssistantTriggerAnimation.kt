package app.conduit.android.assistant

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import app.conduit.android.ui.theme.ConduitMotion
import kotlin.math.min
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Total duration of the non-blocking assistant invocation animation. */
internal const val ASSISTANT_TRIGGER_DURATION_MS: Int = 420
internal const val ASSISTANT_TRIGGER_FADE_IN_MS: Int = 160
internal const val ORB_IGNITION_START_SCALE: Float = 0.72f

internal fun assistantTriggerSweepSpec(): TweenSpec<Float> = tween(
    durationMillis = ASSISTANT_TRIGGER_DURATION_MS,
    easing = LinearEasing,
)

internal fun assistantTriggerFadeInSpec(): TweenSpec<Float> = tween(
    durationMillis = ASSISTANT_TRIGGER_FADE_IN_MS,
    easing = LinearOutSlowInEasing,
)

/**
 * Pure per-frame channel values for the assistant trigger choreography.
 *
 * Evaluated strictly inside draw and graphicsLayer phases from a linear `0f..1f` master
 * progress so zero recompositions happen while the animation runs. Under Reduce Motion
 * (or at rest, `progress == 1f`), every pulse/sweep/offset collapses cleanly to neutral.
 */
internal data class AssistantTriggerFrame(
    val veilSweep: Float,
    val backdropBloom: Float,
    val horizonAlpha: Float,
    val horizonSpread: Float,
    val orbRevealAlpha: Float,
    val orbLiftFraction: Float,
    val coreBloomAlpha: Float,
    val coreBloomScale: Float,
    val primaryRingAlpha: Float,
    val primaryRingScale: Float,
    val primaryRingStrokeFraction: Float,
    val primaryRingSweepDeg: Float,
    val echoRingAlpha: Float,
    val echoRingScale: Float,
    val echoRingStrokeFraction: Float,
    val sideAlpha: Float,
    val sideScale: Float,
    val sideOffsetXFraction: Float,
    val sideLiftFraction: Float,
    val chromeAlpha: Float,
    val chromeLiftFraction: Float,
) {
    companion object {
        val Settled = AssistantTriggerFrame(
            veilSweep = 1f,
            backdropBloom = 0f,
            horizonAlpha = 0f,
            horizonSpread = 1f,
            orbRevealAlpha = 1f,
            orbLiftFraction = 0f,
            coreBloomAlpha = 0f,
            coreBloomScale = 1.4f,
            primaryRingAlpha = 0f,
            primaryRingScale = 1.5f,
            primaryRingStrokeFraction = 0f,
            primaryRingSweepDeg = 24f,
            echoRingAlpha = 0f,
            echoRingScale = 1.24f,
            echoRingStrokeFraction = 0f,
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

            val veilSweep = easeOutCubic(interval(p, 0.00f, 0.58f))
            val backdropBloom = pulseEnvelope(interval(p, 0.00f, 0.95f), peak = 0.26f)
            val horizonAlpha = pulseEnvelope(interval(p, 0.00f, 0.78f), peak = 0.22f)
            val horizonSpread = 0.26f + 0.74f * easeOutQuart(interval(p, 0.00f, 0.72f))

            val orbRevealAlpha = easeOutCubic(interval(p, 0.00f, 0.36f))
            val orbLiftFraction = 1f - easeOutCubic(interval(p, 0.00f, 0.62f))

            val coreT = interval(p, 0.00f, 0.82f)
            val coreBloomAlpha = pulseEnvelope(coreT, peak = 0.24f)
            val coreBloomScale = 0.62f + 0.78f * easeOutCubic(coreT)

            val ringT = interval(p, 0.02f, 0.92f)
            val primaryRingAlpha = pulseEnvelope(ringT, peak = 0.22f)
            val primaryRingScale = 0.56f + 0.94f * easeOutQuart(ringT)
            val primaryRingStrokeFraction = 1f - ringT
            val primaryRingSweepDeg = -32f + 56f * easeOutCubic(ringT)

            val echoT = interval(p, 0.14f, 1.00f)
            val echoRingAlpha = 0.62f * pulseEnvelope(echoT, peak = 0.25f)
            val echoRingScale = 0.52f + 0.72f * easeOutCubic(echoT)
            val echoRingStrokeFraction = 1f - echoT

            val sideProgress = easeOutCubic(interval(p, 0.10f, 0.76f))
            val sideAlpha = easeOutCubic(interval(p, 0.08f, 0.52f))
            val sideScale = 0.92f + 0.08f * sideProgress
            val sideOffsetXFraction = 1f - sideProgress
            val sideLiftFraction = 1f - sideProgress

            val chromeProgress = easeOutCubic(interval(p, 0.06f, 0.68f))
            val chromeAlpha = easeOutCubic(interval(p, 0.04f, 0.48f))
            val chromeLiftFraction = 1f - chromeProgress

            return AssistantTriggerFrame(
                veilSweep = veilSweep,
                backdropBloom = backdropBloom,
                horizonAlpha = horizonAlpha,
                horizonSpread = horizonSpread,
                orbRevealAlpha = orbRevealAlpha,
                orbLiftFraction = orbLiftFraction,
                coreBloomAlpha = coreBloomAlpha,
                coreBloomScale = coreBloomScale,
                primaryRingAlpha = primaryRingAlpha,
                primaryRingScale = primaryRingScale,
                primaryRingStrokeFraction = primaryRingStrokeFraction,
                primaryRingSweepDeg = primaryRingSweepDeg,
                echoRingAlpha = echoRingAlpha,
                echoRingScale = echoRingScale,
                echoRingStrokeFraction = echoRingStrokeFraction,
                sideAlpha = sideAlpha,
                sideScale = sideScale,
                sideOffsetXFraction = sideOffsetXFraction,
                sideLiftFraction = sideLiftFraction,
                chromeAlpha = chromeAlpha,
                chromeLiftFraction = chromeLiftFraction,
            )
        }

        private fun interval(p: Float, start: Float, end: Float): Float =
            ((p - start) / (end - start)).coerceIn(0f, 1f)

        private fun easeOutCubic(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        private fun easeOutQuart(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            val sq = inv * inv
            return 1f - sq * sq
        }

        private fun smoothstep(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        /** C1-continuous rise-and-decay envelope peaking at 1f at [peak] and returning to 0f at 1f. */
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

/** Layer-phase readers for [AssistantScaffold]'s entrance, trigger sweep, and dismissal. */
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

/** Layer-phase readers for [AssistantReadyStage]'s orb ignition and control settle. */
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
 * Draws the unbounded fade-to-black bottom canvas, dual-tone ambient glow, and on fresh
 * invocation an upward veil sweep + bottom-edge gold/blue horizon flare.
 */
internal fun DrawScope.drawAssistantTriggerBackdrop(
    gradientStops: Array<Pair<Float, Color>>,
    aura: Color,
    accent: Color,
    accentSoft: Color,
    isDark: Boolean,
    frame: AssistantTriggerFrame,
) {
    if (size.width <= 1f || size.height <= 1f) return

    val sweepStartY = (size.height * (1f - frame.veilSweep) * 0.48f).coerceIn(0f, size.height - 1f)
    drawRect(
        brush = Brush.verticalGradient(
            colorStops = gradientStops,
            startY = sweepStartY,
            endY = size.height,
        ),
    )

    val bloom = frame.backdropBloom
    val orbCenter = Offset(size.width * 0.5f, size.height * 0.84f)
    val auraAlpha = (if (isDark) 0.16f else 0.10f) + (if (isDark) 0.24f else 0.14f) * bloom
    val warmAlpha = (if (isDark) 0.11f else 0.06f) + (if (isDark) 0.22f else 0.12f) * bloom
    val auraReach = (size.width * (0.68f + 0.18f * bloom)).coerceAtLeast(1f)
    val warmReach = (size.width * (0.48f + 0.16f * bloom)).coerceAtLeast(1f)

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

    val horizonAlpha = frame.horizonAlpha
    if (horizonAlpha <= 0.005f) return

    // Elliptical horizon dome hugging the bottom edge as the overlay ignites.
    val bottomCenter = Offset(size.width * 0.5f, size.height)
    val domeRadius = (size.width * 0.48f * (0.72f + 0.38f * frame.horizonSpread)).coerceAtLeast(1f)
    val domePeak = (if (isDark) 0.34f else 0.20f) * horizonAlpha
    withTransform({
        scale(scaleX = 1.45f, scaleY = 0.42f, pivot = bottomCenter)
    }) {
        drawCircle(
            brush = Brush.radialGradient(
                0.00f to accentSoft.copy(alpha = domePeak),
                0.45f to aura.copy(alpha = domePeak * 0.65f),
                1.00f to Color.Transparent,
                center = bottomCenter,
                radius = domeRadius,
            ),
            radius = domeRadius,
            center = bottomCenter,
        )
    }

    // Crisp luminous ribbon shooting outward from bottom center along the edge.
    val halfWidth = (size.width * 0.5f * frame.horizonSpread).coerceAtLeast(1f)
    val startX = size.width * 0.5f - halfWidth
    val endX = size.width * 0.5f + halfWidth
    val edgeY = size.height - 1.5.dp.toPx()
    val filamentPeak = (if (isDark) 0.88f else 0.65f) * horizonAlpha
    val centerCatchlight = if (isDark) Color.White else accent
    val ribbonBrush = Brush.horizontalGradient(
        0.00f to Color.Transparent,
        0.18f to aura.copy(alpha = filamentPeak * 0.72f),
        0.38f to accentSoft.copy(alpha = filamentPeak * 0.90f),
        0.50f to centerCatchlight.copy(alpha = filamentPeak),
        0.62f to accentSoft.copy(alpha = filamentPeak * 0.90f),
        0.82f to aura.copy(alpha = filamentPeak * 0.72f),
        1.00f to Color.Transparent,
        startX = startX,
        endX = endX,
    )
    drawLine(
        brush = ribbonBrush,
        start = Offset(startX, edgeY),
        end = Offset(endX, edgeY),
        strokeWidth = 4.5.dp.toPx(),
        cap = StrokeCap.Round,
        alpha = 0.36f,
    )
    drawLine(
        brush = ribbonBrush,
        start = Offset(startX, edgeY),
        end = Offset(endX, edgeY),
        strokeWidth = 1.5.dp.toPx(),
        cap = StrokeCap.Round,
    )
}

/**
 * Draws the luminous core flash and dual expanding gold/blue ignition rings behind the LiquidOrb.
 * Must be attached outside any circular clip so the rings radiate freely into the dark canvas.
 */
internal fun DrawScope.drawAssistantOrbIgnition(
    aura: Color,
    accent: Color,
    accentSoft: Color,
    isDark: Boolean,
    frame: AssistantTriggerFrame,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val minDim = min(size.width, size.height)
    val highlight = if (isDark) Color.White else accent

    if (frame.coreBloomAlpha > 0.005f) {
        val bloomRadius = (minDim * 0.5f * frame.coreBloomScale).coerceAtLeast(1f)
        val a = frame.coreBloomAlpha
        drawCircle(
            brush = Brush.radialGradient(
                0.00f to highlight.copy(alpha = (if (isDark) 0.34f else 0.20f) * a),
                0.34f to accentSoft.copy(alpha = (if (isDark) 0.44f else 0.26f) * a),
                0.68f to aura.copy(alpha = (if (isDark) 0.22f else 0.14f) * a),
                1.00f to Color.Transparent,
                center = center,
                radius = bloomRadius,
            ),
            radius = bloomRadius,
            center = center,
        )
    }

    if (frame.primaryRingAlpha > 0.005f) {
        val radius = (minDim * 0.5f * frame.primaryRingScale).coerceAtLeast(1f)
        val alpha = frame.primaryRingAlpha * if (isDark) 0.86f else 0.68f
        val strokePx = (0.8f + 1.6f * frame.primaryRingStrokeFraction).dp.toPx()
        val ringBrush = Brush.sweepGradient(
            0.00f to accentSoft.copy(alpha = alpha),
            0.24f to aura.copy(alpha = alpha * 0.92f),
            0.48f to highlight.copy(alpha = alpha),
            0.72f to accent.copy(alpha = alpha * 0.90f),
            0.88f to aura.copy(alpha = alpha * 0.85f),
            1.00f to accentSoft.copy(alpha = alpha),
            center = center,
        )
        rotate(degrees = frame.primaryRingSweepDeg, pivot = center) {
            drawCircle(
                brush = ringBrush,
                radius = radius,
                center = center,
                style = Stroke(width = strokePx * 3.0f),
                alpha = 0.24f,
            )
            drawCircle(
                brush = ringBrush,
                radius = radius,
                center = center,
                style = Stroke(width = strokePx),
            )
        }
    }

    if (frame.echoRingAlpha > 0.005f) {
        val radius = (minDim * 0.5f * frame.echoRingScale).coerceAtLeast(1f)
        val alpha = frame.echoRingAlpha * if (isDark) 0.64f else 0.48f
        val strokePx = (0.6f + 0.8f * frame.echoRingStrokeFraction).dp.toPx()
        val echoBrush = Brush.sweepGradient(
            0.00f to aura.copy(alpha = alpha),
            0.35f to accentSoft.copy(alpha = alpha * 0.85f),
            0.70f to aura.copy(alpha = alpha * 0.92f),
            1.00f to aura.copy(alpha = alpha),
            center = center,
        )
        rotate(degrees = -frame.primaryRingSweepDeg * 0.7f, pivot = center) {
            drawCircle(
                brush = echoBrush,
                radius = radius,
                center = center,
                style = Stroke(width = strokePx),
            )
        }
    }
}
