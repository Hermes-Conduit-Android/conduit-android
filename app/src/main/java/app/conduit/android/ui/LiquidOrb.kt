package app.conduit.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RuntimeShader
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.rememberReduceMotion
import app.conduit.android.voice.VoiceState
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Visual state driving the Siri Liquid Glass orb (ported from iOS Conduit's
 * `LiquidOrbView.swift` / `LiquidOrb.metal` via `KingDomino/conduit-android`).
 *
 * Calm grey-gold at rest, slow cool blue while listening/connecting/thinking,
 * and fast bright gold while speaking.
 */
enum class LiquidOrbState {
    IDLE,
    LISTENING,
    SPEAKING,
}

/** Maps a voice conversation state to its Liquid Orb visual preset. */
fun VoiceState.toLiquidOrbState(
    paused: Boolean = false,
    connecting: Boolean = false,
): LiquidOrbState = when {
    this is VoiceState.Failed -> LiquidOrbState.IDLE
    this == VoiceState.Speaking -> LiquidOrbState.SPEAKING
    paused -> LiquidOrbState.IDLE
    connecting ||
        this == VoiceState.Listening ||
        this == VoiceState.Thinking ||
        this == VoiceState.Transcribing -> LiquidOrbState.LISTENING
    else -> LiquidOrbState.IDLE
}

/** Target opacity matching iOS `LiveVoiceOrb.motion(for:)` per call phase. */
internal fun orbTargetOpacity(
    state: VoiceState,
    paused: Boolean,
    connecting: Boolean,
): Float = when {
    state is VoiceState.Failed -> 0.90f
    state == VoiceState.Speaking -> 1.0f
    paused -> 0.80f
    connecting -> 0.65f
    state == VoiceState.Listening -> 1.0f
    state == VoiceState.Thinking || state == VoiceState.Transcribing -> 0.85f
    else -> 0.80f
}

/** Exact shader uniform snapshot for one frame of the Liquid Orb. */
@Immutable
data class LiquidOrbUniforms(
    val speed: Float,
    val radius: Float,
    val zoom: Float,
    val warp: Float,
    val ridgeAmt: Float,
    val exposure: Float,
    val sheen: Float,
    val contourDeform: Float,
    val colorA: Color,
    val colorB: Color,
    val colorC: Color,
    val colorD: Color,
    val highlight: Color,
    val glowColor: Color,
)

/** Preset uniform tables matching iOS `LiquidOrbView.swift` (`style == 9`). */
object LiquidOrbPresets {
    val CANVAS_COLOR: Color = Color(0xFF0B0D12)
    val SHELL_MID: Color = Color(0xFFB9CEFF)
    val SHELL_EDGE: Color = Color(0xFFF2D69B)
    val SHEEN_COLOR: Color = Color(0xFFFFF4E0)

    const val SHEEN_BASE: Float = 0.28f
    const val ENTER_ACTIVE_TRANSITION_SEC: Float = 0.22f
    const val SETTLE_IDLE_TRANSITION_SEC: Float = 0.65f

    val IDLE: LiquidOrbUniforms = LiquidOrbUniforms(
        speed = 0.246f,
        radius = 0.72f,
        zoom = 0.3384f,
        warp = 1.664f,
        ridgeAmt = 0.24f,
        exposure = 1.36f,
        sheen = SHEEN_BASE,
        contourDeform = 0f,
        colorA = Color(0xFFB59B6A),
        colorB = Color(0xFF5E7598),
        colorC = Color(0xFF9A8158),
        colorD = Color(0xFF56679A),
        highlight = Color(0xFFC9C4B8),
        glowColor = Color(0xFF6E6450),
    )

    val LISTENING: LiquidOrbUniforms = LiquidOrbUniforms(
        speed = 0.55f,
        radius = 0.72f,
        zoom = 0.36f,
        warp = 2.60f,
        ridgeAmt = 0.50f,
        exposure = 1.80f,
        sheen = SHEEN_BASE,
        contourDeform = 0f,
        colorA = Color(0xFF8FB4FF),
        colorB = Color(0xFF6194FA),
        colorC = Color(0xFFC9D8FF),
        colorD = Color(0xFF3F6FD8),
        highlight = Color(0xFFFFFFFF),
        glowColor = Color(0xFF6194FA),
    )

    val SPEAKING: LiquidOrbUniforms = LiquidOrbUniforms(
        speed = 1.20f,
        radius = 0.72f,
        zoom = 0.36f,
        warp = 3.80f,
        ridgeAmt = 0.50f,
        exposure = 2.20f,
        sheen = SHEEN_BASE,
        contourDeform = 0f,
        colorA = Color(0xFFFAD47A),
        colorB = Color(0xFFE0AB47),
        colorC = Color(0xFFFFE3A3),
        colorD = Color(0xFFC98A2E),
        highlight = Color(0xFFFFFFFF),
        glowColor = Color(0xFFE0AB47),
    )

    fun forState(state: LiquidOrbState): LiquidOrbUniforms = when (state) {
        LiquidOrbState.IDLE -> IDLE
        LiquidOrbState.LISTENING -> LISTENING
        LiquidOrbState.SPEAKING -> SPEAKING
    }
}

/** Linear-light RGB interpolation and preset transition easing (matches iOS `LiquidOrbView.swift`). */
object LiquidOrbColorMath {
    fun srgbToLinear(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f
    }

    fun lerpLinearRgb(from: Color, to: Color, fraction: Float): Color {
        val t = fraction.coerceIn(0f, 1f)
        val r = linearToSrgb(lerpFloat(srgbToLinear(from.red), srgbToLinear(to.red), t))
        val g = linearToSrgb(lerpFloat(srgbToLinear(from.green), srgbToLinear(to.green), t))
        val b = linearToSrgb(lerpFloat(srgbToLinear(from.blue), srgbToLinear(to.blue), t))
        val a = lerpFloat(from.alpha, to.alpha, t)
        return Color(red = r, green = g, blue = b, alpha = a)
    }

    fun easeOutCubic(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val inv = 1f - p
        return 1f - inv * inv * inv
    }

    fun smoothstep(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }

    fun blend(from: LiquidOrbUniforms, to: LiquidOrbUniforms, fraction: Float): LiquidOrbUniforms {
        val t = fraction.coerceIn(0f, 1f)
        return LiquidOrbUniforms(
            speed = lerpFloat(from.speed, to.speed, t),
            radius = lerpFloat(from.radius, to.radius, t),
            zoom = lerpFloat(from.zoom, to.zoom, t),
            warp = lerpFloat(from.warp, to.warp, t),
            ridgeAmt = lerpFloat(from.ridgeAmt, to.ridgeAmt, t),
            exposure = lerpFloat(from.exposure, to.exposure, t),
            sheen = lerpFloat(from.sheen, to.sheen, t),
            contourDeform = lerpFloat(from.contourDeform, to.contourDeform, t),
            colorA = lerpLinearRgb(from.colorA, to.colorA, t),
            colorB = lerpLinearRgb(from.colorB, to.colorB, t),
            colorC = lerpLinearRgb(from.colorC, to.colorC, t),
            colorD = lerpLinearRgb(from.colorD, to.colorD, t),
            highlight = lerpLinearRgb(from.highlight, to.highlight, t),
            glowColor = lerpLinearRgb(from.glowColor, to.glowColor, t),
        )
    }

    private fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}

/** Audio reactivity & synthetic syllable-band modulation matching iOS `LiquidOrbAudio`. */
object LiquidOrbAudio {
    const val DEFAULT_STRENGTH: Float = 0.8f

    @Immutable
    data class Bands(
        val low: Float,
        val mid: Float,
        val high: Float,
        val all: Float,
    )

    fun smoothSpeechLevel(current: Float, target: Float, frameDeltaSec: Float): Float {
        val clampedTarget = target.coerceIn(0f, 1f)
        val factor = min(1f, frameDeltaSec.coerceAtLeast(0f) * 4f)
        return (current + (clampedTarget - current) * factor).coerceIn(0f, 1f)
    }

    fun syntheticBands(timeSec: Float, intensity: Float): Bands {
        val clamped = intensity.coerceIn(0f, 1f)
        if (clamped <= 0f) return Bands(0f, 0f, 0f, 0f)
        fun wave(a: Float, b: Float, phase: Float): Float =
            (0.5f + 0.3f * sin(timeSec * a + phase) + 0.2f * sin(timeSec * b + phase * 2.3f))
                .coerceIn(0f, 1f)

        return Bands(
            low = clamped * wave(3.1f, 5.7f, 0f),
            mid = clamped * wave(5.3f, 2.9f, 1.2f) * 0.85f,
            high = clamped * wave(8.7f, 6.1f, 0.4f) * 0.6f,
            all = clamped * wave(4.2f, 1.9f, 0.7f),
        )
    }

    fun modulate(
        base: LiquidOrbUniforms,
        bands: Bands,
        strength: Float = DEFAULT_STRENGTH,
    ): LiquidOrbUniforms {
        val s = strength.coerceIn(0f, 1f)
        return base.copy(
            speed = min(5f, base.speed * (1f + 0.7f * bands.all * s)),
            warp = min(7f, base.warp + 0.85f * bands.mid * s),
            contourDeform = min(1f, base.contourDeform + 0.075f * bands.low * s),
            sheen = min(2f, base.sheen + 0.16f * bands.high * s),
            exposure = min(4f, base.exposure * (1f + 0.12f * bands.all * s)),
            // Breathing pulse intentionally skips the 0.8 strength multiplier, matching iOS.
            radius = base.radius * (1f + 0.08f * bands.all.coerceIn(0f, 1f)),
        )
    }
}

/** Frame-rate and thermal/battery budget matching iOS `LiveVoiceOrbPower`. */
object LiquidOrbFramePolicy {
    /** Mirrors [PowerManager.THERMAL_STATUS_NONE] without requiring API 29 at call sites. */
    const val THERMAL_NONE: Int = 0
    /** Mirrors [PowerManager.THERMAL_STATUS_MODERATE] (API 29). */
    const val THERMAL_MODERATE: Int = 2
    /** Mirrors [PowerManager.THERMAL_STATUS_SEVERE] (API 29). */
    const val THERMAL_SEVERE: Int = 3

    /** Set `true` in UI test harnesses so frame loops settle deterministically. */
    @Volatile
    var isHeldStillForTests: Boolean = false

    fun targetFps(
        state: LiquidOrbState,
        isVisible: Boolean,
        lifecycleResumed: Boolean,
        reduceMotion: Boolean,
        isPowerSaveMode: Boolean,
        thermalStatus: Int,
        animateCallOrb: Boolean = true,
    ): Int {
        if (isHeldStillForTests || !animateCallOrb || reduceMotion || !isVisible || !lifecycleResumed) return 0
        if (thermalStatus >= THERMAL_SEVERE) return 0
        val allowHighRate = state == LiquidOrbState.SPEAKING &&
            !isPowerSaveMode &&
            thermalStatus < THERMAL_MODERATE
        return if (allowHighRate) 60 else 30
    }
}

/**
 * Full Siri Liquid Glass AGSL `LiquidOrb` (ported from `KingDomino/conduit-android` &
 * iOS Conduit's `LiquidOrbView.swift` / `LiveVoiceCallSheet.swift`).
 *
 * Uses `RuntimeShader` (`style == 9`) on Android 13+ (API 33+) with continuous `motionPhase`,
 * linear-light state transitions (`220 ms` active ease-out / `650 ms` idle smoothstep),
 * `LiquidOrbAudio` modulation, and 60/30/0 fps battery & thermal pacing. Degrades cleanly to a
 * dual-radial + luminous-core + glass-rim `Canvas` fallback on API 26–32, and renders iOS's
 * unmistakable red gradient orb when [failed] is true.
 */
@Composable
fun LiquidOrb(
    state: LiquidOrbState,
    modifier: Modifier = Modifier,
    audioLevel: Float = 0f,
    animates: Boolean = true,
    failed: Boolean = false,
    targetAlpha: Float = 1f,
    isVisible: Boolean = true,
    reduceMotionOverride: Boolean? = null,
    thermalThrottleOverride: Boolean = false,
) {
    val context = LocalContext.current
    val systemReduceMotion = rememberReduceMotion()
    val reduceMotion = reduceMotionOverride ?: systemReduceMotion
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val lifecycleResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    var isPowerSave by remember(powerManager) {
        mutableStateOf(powerManager?.isPowerSaveMode == true)
    }
    var thermalStatus by remember(powerManager) {
        mutableIntStateOf(readThermalStatus(powerManager))
    }

    DisposableEffect(context, powerManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                isPowerSave = powerManager?.isPowerSaveMode == true
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        val unregisterThermal = registerThermalListener(powerManager) { status ->
            thermalStatus = status
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            unregisterThermal()
        }
    }

    val effectiveThermal = if (thermalThrottleOverride) {
        LiquidOrbFramePolicy.THERMAL_SEVERE
    } else {
        thermalStatus
    }
    val targetFps = LiquidOrbFramePolicy.targetFps(
        state = state,
        isVisible = isVisible,
        lifecycleResumed = lifecycleResumed,
        reduceMotion = reduceMotion,
        isPowerSaveMode = isPowerSave,
        thermalStatus = effectiveThermal,
        animateCallOrb = animates && !failed,
    )

    val latestState by rememberUpdatedState(state)
    val latestAudioLevel by rememberUpdatedState(audioLevel)

    var renderedUniforms by remember { mutableStateOf(LiquidOrbPresets.forState(state)) }
    var motionPhase by remember { mutableFloatStateOf(0f) }
    var smoothedSpeech by remember { mutableFloatStateOf(audioLevel.coerceIn(0f, 1f)) }

    // Track continuous preset transition state across recompositions without jumping waves.
    val transitionHolder = remember {
        OrbTransitionState(
            currentState = state,
            fromUniforms = LiquidOrbPresets.forState(state),
            toUniforms = LiquidOrbPresets.forState(state),
            progress = 1f,
            durationSec = LiquidOrbPresets.ENTER_ACTIVE_TRANSITION_SEC,
            settlingToIdle = false,
            elapsedSec = 0f,
        )
    }

    LaunchedEffect(state) {
        if (transitionHolder.currentState != state) {
            val blendedNow = transitionHolder.evaluateBase()
            transitionHolder.currentState = state
            transitionHolder.fromUniforms = blendedNow
            transitionHolder.toUniforms = LiquidOrbPresets.forState(state)
            transitionHolder.progress = if (targetFps == 0) 1f else 0f
            transitionHolder.settlingToIdle = state == LiquidOrbState.IDLE
            transitionHolder.durationSec = if (state == LiquidOrbState.IDLE) {
                LiquidOrbPresets.SETTLE_IDLE_TRANSITION_SEC
            } else {
                LiquidOrbPresets.ENTER_ACTIVE_TRANSITION_SEC
            }
            if (targetFps == 0) {
                renderedUniforms = transitionHolder.toUniforms
            }
        }
    }

    LaunchedEffect(targetFps) {
        if (targetFps == 0) {
            transitionHolder.progress = 1f
            val base = LiquidOrbPresets.forState(latestState)
            val level = if (animates) latestAudioLevel.coerceIn(0f, 1f) else 0f
            smoothedSpeech = level
            val bands = if (latestState == LiquidOrbState.IDLE || !animates) {
                LiquidOrbAudio.Bands(0f, 0f, 0f, 0f)
            } else {
                LiquidOrbAudio.Bands(low = level * 0.4f, mid = level * 0.4f, high = level * 0.3f, all = level * 0.45f)
            }
            renderedUniforms = LiquidOrbAudio.modulate(base, bands)
            return@LaunchedEffect
        }

        val minFrameIntervalNanos = 1_000_000_000L / targetFps.toLong()
        var lastTickNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastTickNanos == 0L) {
                    lastTickNanos = frameNanos
                    return@withFrameNanos
                }
                val elapsedNanos = frameNanos - lastTickNanos
                if (elapsedNanos < minFrameIntervalNanos) return@withFrameNanos
                lastTickNanos = frameNanos

                val dt = (elapsedNanos / 1_000_000_000f).coerceIn(0.001f, 0.1f)
                transitionHolder.elapsedSec += dt
                if (transitionHolder.progress < 1f) {
                    transitionHolder.progress = (transitionHolder.progress + dt / transitionHolder.durationSec)
                        .coerceIn(0f, 1f)
                }

                val base = transitionHolder.evaluateBase()
                val speechTarget = when (latestState) {
                    LiquidOrbState.SPEAKING -> latestAudioLevel.coerceIn(0f, 1f).let { if (it < 0.05f) 0.62f else it }
                    LiquidOrbState.LISTENING -> latestAudioLevel.coerceIn(0f, 1f) * 0.65f
                    LiquidOrbState.IDLE -> 0f
                }
                val nextSpeech = LiquidOrbAudio.smoothSpeechLevel(smoothedSpeech, speechTarget, dt)
                smoothedSpeech = nextSpeech
                val bands = LiquidOrbAudio.syntheticBands(transitionHolder.elapsedSec, nextSpeech)
                val modulated = LiquidOrbAudio.modulate(base, bands)

                motionPhase += dt * modulated.speed
                renderedUniforms = modulated
            }
        }
    }

    val animatedAlpha by animateFloatAsState(
        targetValue = targetAlpha.coerceIn(0f, 1f),
        animationSpec = if (reduceMotion || !animates) tween(0) else tween(durationMillis = 450),
        label = "liquidOrbAlpha",
    )

    val cleanModifier = modifier
        .alpha(animatedAlpha)
        .clearAndSetSemantics {}
    if (failed) {
        FailedGradientOrbCanvas(modifier = cleanModifier)
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        LiquidOrbAgslCanvas(
            uniforms = renderedUniforms,
            motionPhase = motionPhase,
            modifier = cleanModifier,
        )
    } else {
        LiquidOrbFallbackCanvas(
            uniforms = renderedUniforms,
            motionPhase = motionPhase,
            speechLevel = smoothedSpeech,
            modifier = cleanModifier,
        )
    }
}

/**
 * Compatibility overload accepting a tint [color] and normalized audio [level], rendering the
 * full Siri Liquid Glass pipeline mapped to [LiquidOrbState].
 */
@Composable
fun LiquidOrb(
    color: Color,
    modifier: Modifier = Modifier,
    level: Float = 0.5f,
    reduceMotion: Boolean = false,
    thermalThrottle: Boolean = false,
) {
    val derivedState = when {
        level >= 0.45f -> LiquidOrbState.SPEAKING
        level > 0.08f -> LiquidOrbState.LISTENING
        else -> LiquidOrbState.IDLE
    }
    Box(
        modifier = modifier.drawBehind {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color.copy(alpha = 0.24f), Color.Transparent),
                ),
            )
        },
    ) {
        LiquidOrb(
            state = derivedState,
            audioLevel = level.coerceIn(0f, 1f),
            reduceMotionOverride = reduceMotion,
            thermalThrottleOverride = thermalThrottle,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

internal fun readThermalStatus(powerManager: PowerManager?): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
        readThermalStatusApi29(powerManager)
    } else {
        LiquidOrbFramePolicy.THERMAL_NONE
    }

@RequiresApi(Build.VERSION_CODES.Q)
private fun readThermalStatusApi29(powerManager: PowerManager): Int =
    runCatching { powerManager.currentThermalStatus }.getOrDefault(LiquidOrbFramePolicy.THERMAL_NONE)

internal fun registerThermalListener(
    powerManager: PowerManager?,
    onChange: (Int) -> Unit,
): () -> Unit =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
        registerThermalListenerApi29(powerManager, onChange)
    } else {
        {}
    }

@RequiresApi(Build.VERSION_CODES.Q)
private fun registerThermalListenerApi29(
    powerManager: PowerManager,
    onChange: (Int) -> Unit,
): () -> Unit {
    val listener = PowerManager.OnThermalStatusChangedListener { status -> onChange(status) }
    val added = runCatching { powerManager.addThermalStatusListener(listener) }.isSuccess
    return {
        if (added) runCatching { powerManager.removeThermalStatusListener(listener) }
    }
}

private class OrbTransitionState(
    var currentState: LiquidOrbState,
    var fromUniforms: LiquidOrbUniforms,
    var toUniforms: LiquidOrbUniforms,
    var progress: Float,
    var durationSec: Float,
    var settlingToIdle: Boolean,
    var elapsedSec: Float,
) {
    fun evaluateBase(): LiquidOrbUniforms {
        if (progress >= 1f) return toUniforms
        val eased = if (settlingToIdle) {
            LiquidOrbColorMath.smoothstep(progress)
        } else {
            LiquidOrbColorMath.easeOutCubic(progress)
        }
        return LiquidOrbColorMath.blend(fromUniforms, toUniforms, eased)
    }
}

/** Matches iOS `LiveVoiceOrb.gradientOrb` for `.failed`: unmistakable red sphere with soft glow. */
@Composable
private fun FailedGradientOrbCanvas(modifier: Modifier = Modifier) {
    val tint = ConduitColors.Destructive
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val minDim = min(size.width, size.height)
        val orbRadius = (minDim * 0.5f * LiquidOrbPresets.IDLE.radius).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    tint.copy(alpha = 0.42f),
                    tint.copy(alpha = 0.14f),
                    Color.Transparent,
                ),
                center = center,
                radius = (orbRadius * 1.42f).coerceAtLeast(1f),
            ),
            radius = orbRadius * 1.42f,
            center = center,
        )
        val highlightCenter = Offset(
            x = center.x - orbRadius * 0.32f,
            y = center.y - orbRadius * 0.44f,
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.80f),
                    tint,
                    tint.copy(alpha = 0.78f),
                    Color.Black.copy(alpha = 0.55f),
                ),
                center = highlightCenter,
                radius = (orbRadius * 1.56f).coerceAtLeast(1f),
            ),
            radius = orbRadius,
            center = center,
        )
        val rimStroke = 1.dp.toPx()
        drawCircle(
            color = Color.White.copy(alpha = 0.22f),
            radius = (orbRadius - rimStroke * 0.5f).coerceAtLeast(1f),
            center = center,
            style = Stroke(width = rimStroke),
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun LiquidOrbAgslCanvas(
    uniforms: LiquidOrbUniforms,
    motionPhase: Float,
    modifier: Modifier = Modifier,
) {
    val shader = remember { runCatching { RuntimeShader(LIQUID_ORB_AGSL) }.getOrNull() }
    if (shader == null) {
        LiquidOrbFallbackCanvas(
            uniforms = uniforms,
            motionPhase = motionPhase,
            speechLevel = 0f,
            modifier = modifier,
        )
        return
    }
    val brush = remember(shader) { ShaderBrush(shader) }

    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val minDim = min(size.width, size.height)
        val haloRadius = (minDim * 0.50f).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    uniforms.glowColor.copy(alpha = 0.34f),
                    uniforms.glowColor.copy(alpha = 0.12f),
                    Color.Transparent,
                ),
                center = center,
                radius = haloRadius,
            ),
            radius = haloRadius,
            center = center,
        )

        shader.setFloatUniform("uSize", size.width, size.height)
        shader.setFloatUniform("uPhase", motionPhase)
        shader.setFloatUniform("uRadius", uniforms.radius)
        shader.setFloatUniform("uZoom", uniforms.zoom)
        shader.setFloatUniform("uWarp", uniforms.warp)
        shader.setFloatUniform("uRidgeAmt", uniforms.ridgeAmt)
        shader.setFloatUniform("uExposure", uniforms.exposure)
        shader.setFloatUniform("uSheen", uniforms.sheen)
        shader.setFloatUniform("uContourDeform", uniforms.contourDeform)
        shader.setFloatUniform("uColorA", uniforms.colorA.red, uniforms.colorA.green, uniforms.colorA.blue)
        shader.setFloatUniform("uColorB", uniforms.colorB.red, uniforms.colorB.green, uniforms.colorB.blue)
        shader.setFloatUniform("uColorC", uniforms.colorC.red, uniforms.colorC.green, uniforms.colorC.blue)
        shader.setFloatUniform("uColorD", uniforms.colorD.red, uniforms.colorD.green, uniforms.colorD.blue)
        shader.setFloatUniform("uHighlight", uniforms.highlight.red, uniforms.highlight.green, uniforms.highlight.blue)

        drawRect(brush = brush)
    }
}

/**
 * Faithful API 26–32 Canvas fallback:
 * Clipped circle over `CANVAS_COLOR` with two counter-rotating soft radial gradients, a central
 * luminous highlight core scaling with [speechLevel], and a `1.5.dp` angled glass-rim SweepGradient.
 */
@Composable
internal fun LiquidOrbFallbackCanvas(
    uniforms: LiquidOrbUniforms,
    motionPhase: Float,
    speechLevel: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas
        val minDim = min(size.width, size.height)
        val orbRadius = (minDim * 0.5f * uniforms.radius).coerceAtLeast(1f)

        // Outer ambient aura halo
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    uniforms.glowColor.copy(alpha = 0.34f),
                    uniforms.glowColor.copy(alpha = 0.10f),
                    Color.Transparent,
                ),
                center = center,
                radius = (orbRadius * 1.42f).coerceAtLeast(1f),
            ),
            radius = orbRadius * 1.42f,
            center = center,
        )

        val clipCircle = Path().apply {
            addOval(
                Rect(
                    left = center.x - orbRadius,
                    top = center.y - orbRadius,
                    right = center.x + orbRadius,
                    bottom = center.y + orbRadius,
                ),
            )
        }

        clipPath(clipCircle) {
            drawCircle(
                color = LiquidOrbPresets.CANVAS_COLOR,
                radius = orbRadius,
                center = center,
            )

            // Counter-rotating soft radial gradient #1 (uColorA / uColorB)
            val orbitA = orbRadius * 0.34f
            val centerA = Offset(
                x = center.x + cos(motionPhase * 0.85f) * orbitA,
                y = center.y + sin(motionPhase * 0.85f) * orbitA,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        uniforms.colorA.copy(alpha = 0.92f),
                        uniforms.colorB.copy(alpha = 0.62f),
                        Color.Transparent,
                    ),
                    center = centerA,
                    radius = (orbRadius * 1.12f).coerceAtLeast(1f),
                ),
                radius = orbRadius * 1.12f,
                center = centerA,
            )

            // Counter-rotating soft radial gradient #2 (uColorC / uColorD)
            val orbitB = orbRadius * 0.38f
            val centerB = Offset(
                x = center.x + cos(-motionPhase * 0.68f + 2.1f) * orbitB,
                y = center.y + sin(-motionPhase * 0.68f + 2.1f) * orbitB,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        uniforms.colorC.copy(alpha = 0.84f),
                        uniforms.colorD.copy(alpha = 0.56f),
                        Color.Transparent,
                    ),
                    center = centerB,
                    radius = (orbRadius * 1.05f).coerceAtLeast(1f),
                ),
                radius = orbRadius * 1.05f,
                center = centerB,
            )

            // Central luminous core scaling with speechLevel
            val coreRadius = (orbRadius * (0.36f + 0.24f * speechLevel.coerceIn(0f, 1f))).coerceAtLeast(1f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        uniforms.highlight.copy(alpha = 0.58f + 0.26f * speechLevel.coerceIn(0f, 1f)),
                        uniforms.colorC.copy(alpha = 0.24f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = coreRadius,
                ),
                radius = coreRadius,
                center = center,
            )
        }

        // 1.5.dp angled glass-rim SweepGradient (shellMid -> sheenColor -> shellEdge)
        val rimStroke = 1.5.dp.toPx()
        drawCircle(
            brush = Brush.sweepGradient(
                0.00f to LiquidOrbPresets.SHELL_MID.copy(alpha = 0.72f),
                0.28f to LiquidOrbPresets.SHEEN_COLOR.copy(alpha = 0.86f),
                0.56f to LiquidOrbPresets.SHELL_EDGE.copy(alpha = 0.74f),
                0.82f to Color.White.copy(alpha = 0.32f),
                1.00f to LiquidOrbPresets.SHELL_MID.copy(alpha = 0.72f),
                center = center,
            ),
            radius = (orbRadius - rimStroke * 0.5f).coerceAtLeast(1f),
            center = center,
            style = Stroke(width = rimStroke),
        )
    }
}

/** Exact Siri Liquid Glass (`style == 9`) AGSL RuntimeShader matching iOS `LiquidOrb.metal`. */
internal const val LIQUID_ORB_AGSL: String = """
uniform float2 uSize;
uniform float uPhase;
uniform float uRadius;
uniform float uZoom;
uniform float uWarp;
uniform float uRidgeAmt;
uniform float uExposure;
uniform float uSheen;
uniform float uContourDeform;
uniform float3 uColorA;
uniform float3 uColorB;
uniform float3 uColorC;
uniform float3 uColorD;
uniform float3 uHighlight;

float3 glsOver(float3 dst, float3 src, float a) {
    float k = clamp(a, 0.0, 1.0);
    return src * k + dst * (1.0 - k);
}

float glsHighlightLobe(float2 n, float2 dir, float cut, float pwr) {
    return pow(clamp((dot(n, dir) - cut) / max(1.0 - cut, 0.001), 0.0, 1.0), pwr);
}

float2 glsContourWave(float angle, float t) {
    float w = sin(angle * 3.0 + t * 0.62) * 0.52
            + sin(angle * 5.0 - t * 0.41 + 1.7) * 0.31
            + sin(angle * 2.0 + t * 0.23 + 3.1) * 0.17;
    float s = cos(angle * 3.0 + t * 0.62) * 1.56
            + cos(angle * 5.0 - t * 0.41 + 1.7) * 1.55
            + cos(angle * 2.0 + t * 0.23 + 3.1) * 0.34;
    return float2(w, s);
}

float2 glsSiriBand(float2 q, float drift, float ph, float amp, float mainY, float env, float soft) {
    float y = amp * env * sin(q.x + drift + ph);
    float dLine = abs(q.y - y);
    float line = 0.018 / (sqrt(dLine * dLine + soft * soft) + 0.026);
    float dBand = max(0.0, max(q.y - max(mainY, y), min(mainY, y) - q.y));
    float band = 0.018 / (dBand + 0.075);
    return float2(line, band);
}

float3 glsSiriFluid(float2 p, float t) {
    float2 q = p / (0.74 + uZoom * 0.34);
    float envBase = cos(1.5707964 * min(abs(0.9 * q.x), 1.0));
    float env = envBase * envBase;
    float low = 0.5 + 0.5 * cos(t * 0.37);
    float mid = 0.5 + 0.5 * sin(t * 0.51 + 1.2);
    float high = 0.5 + 0.5 * cos(t * 0.73 + 2.1);
    float drift = t * 2.4;
    float mainAmp = 0.25 + uRidgeAmt * 0.075 + low * 0.018;
    float bandAmp = mainAmp + mid * 0.025 + high * 0.018;
    float mainY = mainAmp * env * sin(q.x * 1.1 + drift);
    float sep = 1.85 + uWarp * 0.2 + mid * 0.28;
    float soft = 0.035 + (1.0 - uRidgeAmt) * 0.018 + mid * 0.006;

    float2 b0 = glsSiriBand(q, drift, -sep, bandAmp, mainY, env, soft);
    float2 b1 = glsSiriBand(q, drift, -sep * 0.34, bandAmp, mainY, env, soft);
    float2 b2 = glsSiriBand(q, drift,  sep * 0.34, bandAmp, mainY, env, soft);
    float2 b3 = glsSiriBand(q, drift,  sep, bandAmp, mainY, env, soft);

    float w0 = b0.x + b0.y, w1 = b1.x + b1.y, w2 = b2.x + b2.y, w3 = b3.x + b3.y;
    float d0 = w0 * w0, d1 = w1 * w1, d2 = w2 * w2, d3 = w3 * w3;
    float3 spectral = (uColorA * d0 + uColorC * d1 + uColorB * d2 + uColorD * d3)
                    / max(d0 + d1 + d2 + d3, 0.0001);
    float energy = (1.0 - exp(-(w0 + w1 + w2 + w3) * 0.58)) * env;
    float dMain = abs(q.y - mainY);
    float whiteCore = exp(-(dMain * dMain) / 0.0028) * env;
    float3 atmo = mix(uColorD, uColorB, smoothstep(-0.7, 0.7, q.y)) * 0.018;

    float3 c = atmo + spectral * energy * 1.14 + uHighlight * whiteCore * (0.18 + 0.1 * low);
    c /= (1.0 + c * 0.18);
    c = mix(c, uHighlight, 0.0264 * smoothstep(0.15, 1.15, dot(p, float2(-0.32, 0.78))));
    c *= 1.0 - 0.0408 * smoothstep(-0.1, 1.2, dot(p, float2(0.45, -0.62)));
    c *= 1.0 - 0.0264 * smoothstep(0.72, 1.08, length(p));
    return clamp(c, 0.0, 1.0);
}

half4 main(float2 fragCoord) {
    float2 fc = float2(fragCoord.x, uSize.y - fragCoord.y);
    float minDim = max(min(uSize.x, uSize.y), 1.0);
    float2 uv = (2.0 * fc - uSize) / minDim;
    float rad = max(uRadius, 0.05);
    float t = uPhase;

    float cScale = 1.0;
    float2 normal = length(uv) > 0.0001 ? normalize(uv) : float2(0.0);
    if (uContourDeform > 0.0) {
        float2 cw = glsContourWave(atan(uv.y, uv.x), t);
        float amt = clamp(uContourDeform, 0.0, 1.0) * 0.09;
        cScale = 1.0 + amt * cw.x;
        float dist = max(length(uv), 0.0001);
        float2 tang = float2(-normal.y, normal.x);
        normal = normalize(normal - tang * ((rad * amt * cw.y) / dist));
    }
    float contourRad = rad * cScale;
    if (length(uv) > contourRad * 1.01) return half4(0.0);

    float2 p = uv / contourRad;
    float pd = length(p);
    float clearFa = 1.0 - smoothstep(0.995, 1.04, pd);
    float edgeDepth = max(1.0 - pd, 0.0);
    float rT = clamp(edgeDepth / 0.186, 0.0, 1.0);
    float rProf = pow(1.0 - sqrt(max(1.0 - (1.0 - rT) * (1.0 - rT), 0.0)), 0.68);
    float2 rP = p - normal * (0.704 * rProf);
    float split = 0.014784 * rProf;

    float3 fcol = float3(0.0);
    if (clearFa > 0.0) {
        fcol = float3(
            glsSiriFluid(rP - normal * split, t).x,
            glsSiriFluid(rP, t).y,
            glsSiriFluid(rP + normal * split, t).z
        );
    }
    float lum = dot(fcol, float3(0.213, 0.715, 0.072));
    float3 sat = clamp(float3(lum) + (fcol - float3(lum)) * 1.22, 0.0, 1.0);
    float3 col = glsOver(float3(0.0431, 0.0510, 0.0706), sat, 0.99 * clearFa);

    float band = (1.0 - smoothstep(0.0, 0.0359, edgeDepth)) * clearFa;
    float rim = pow(band, 1.8);
    col = glsOver(col, float3(1.0), rim * 0.198);
    float disp = rim * 0.22656;
    col = glsOver(col, float3(0.7255, 0.8078, 1.0), disp * glsHighlightLobe(normal, normalize(float2(0.84, 0.54)), -0.32, 1.8));
    col = glsOver(col, float3(0.9490, 0.8392, 0.6078), disp * glsHighlightLobe(normal, normalize(float2(-0.62, -0.78)), -0.28, 2.0));
    col *= 1.0 - rim * 0.042 * (0.15 + 0.85 * max(dot(normal, float2(0.45, -0.89)), 0.0));
    col = glsOver(col, float3(1.0, 0.9569, 0.8784), rim * glsHighlightLobe(normal, normalize(float2(-0.68, 0.73)), 0.2, 2.8) * uSheen * 1.4);
    col = glsOver(col, float3(1.0, 0.9412, 0.8392), rim * glsHighlightLobe(normal, normalize(float2(0.74, -0.67)), 0.4, 3.6) * uSheen);

    float ballA = 1.0 - smoothstep(0.99, 1.01, pd);
    col = clamp(col * max(uExposure, 0.0), 0.0, 1.0) * ballA;
    float alpha = clamp(max(ballA, max(col.x, max(col.y, col.z))), 0.0, 1.0);
    float2 qFit = (2.0 * fc - uSize) / uSize;
    float fitStart = min(mix(contourRad, 1.0, 0.5), 1.0 - 2.0 / minDim);
    float fit = 1.0 - smoothstep(fitStart, 1.0, max(abs(qFit.x), abs(qFit.y)));
    return half4(col * fit, alpha * fit);
}
"""
