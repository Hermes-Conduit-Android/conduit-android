package app.conduit.android.ui.theme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.conduit.android.ui.LiquidOrbFramePolicy
import app.conduit.android.ui.readThermalStatus
import app.conduit.android.ui.registerThermalListener
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos

private const val DRIFT_CYCLE_MS = 26_000L
private const val DRIFT_FRAME_MS = 100L // 10 fps: 72-84 dp soft glows move <3 dp/tick
private const val GLOW_TRANSITION_MS = 600

/**
 * iOS ConduitBackdrop (Theme.swift:591-677): the navy/alabaster base, the warm
 * accent glow over the upper half and the blue aura along the bottom, then a
 * dark bottom vignette in dark mode (or a 5% accent wash in light mode).
 *
 * Pass [drifts] = true only for main surfaces (chat, sessions, sign-in); sheets
 * and pushed screens keep the still composition. Drift pauses automatically when
 * animations are disabled, Power Save or thermal throttling is active, the user
 * turns off Moving background, or nothing has interacted for two minutes.
 *
 * Pass [glowTint] to tint the upper glow (e.g. a bot's extracted avatar hue);
 * defaults to [ConduitColors.Accent] and cross-fades over 600 ms when motion is allowed.
 */
@Composable
fun ConduitBackdrop(
    modifier: Modifier = Modifier,
    drifts: Boolean = false,
    glowTint: Color? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val isDark = AppearanceSettings.isDark
    val context = LocalContext.current
    val motionAllowed = remember(context) { isMotionAllowed(context) }
    val animatedAccent = animateColorAsState(
        targetValue = glowTint ?: ConduitColors.Accent,
        animationSpec = tween(
            durationMillis = if (motionAllowed) GLOW_TRANSITION_MS else 0,
            easing = EaseInOut,
        ),
        label = "conduitBackdropGlow",
    )
    val aura = ConduitColors.Aura
    val drift = rememberBackdropDrift(drifts)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ConduitColors.Background),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val t = drift.value
            val accent = animatedAccent.value
            if (!isDark) drawRect(accent.copy(alpha = 0.05f))
            drawGlow(
                color = accent,
                alpha = if (isDark) 0.20f else 0.24f,
                diameter = minOf(size.width * 0.92f, size.height),
                blurPx = 72.dp.toPx(),
                center = Offset(
                    size.width * (0.32f + 0.48f * t),
                    size.height * (0.26f - 0.10f * t),
                ),
                intensities = WarmProfile,
            )
            drawGlow(
                color = aura,
                alpha = if (isDark) 0.14f else 0.10f,
                diameter = minOf(size.width * 0.84f, size.height),
                blurPx = 84.dp.toPx(),
                center = Offset(
                    size.width * (0.76f - 0.58f * t),
                    size.height * (0.78f + 0.08f * t),
                ),
                intensities = AuraProfile,
            )
            // LinearGradient black.opacity(0.18) → clear, bottom → center.
            if (isDark) drawRect(
                brush = Brush.verticalGradient(
                    0.5f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.18f),
                ),
            )
        }
        CompositionLocalProvider(LocalContentColor provides ConduitColors.TextPrimary) {
            content()
        }
    }
}

/** Smooth 0..1..0 out-and-back drift over 26 s (iOS `ConduitBackdropMotionPolicy.progress`). */
internal fun backdropDriftProgress(elapsedMs: Long): Float {
    val phase = ((elapsedMs % DRIFT_CYCLE_MS) + DRIFT_CYCLE_MS) % DRIFT_CYCLE_MS
    val radians = 2.0 * Math.PI * phase / DRIFT_CYCLE_MS
    return ((1.0 - cos(radians)) / 2.0).toFloat()
}

/** Whether the backdrop glows may drift now (iOS `ConduitBackdropMotionPolicy.shouldAnimate`). */
internal fun backdropShouldAnimate(
    drifts: Boolean,
    userEnabled: Boolean,
    reduceMotion: Boolean,
    powerSave: Boolean,
    thermalThrottled: Boolean,
    idle: Boolean,
): Boolean = drifts && userEnabled && !reduceMotion && !powerSave && !thermalThrottled && !idle

/**
 * When the user last interacted, for the drift's two-minute idle pause.
 * [noteInteraction] only touches a volatile timestamp on every touch; the
 * idle [StateFlow] flips on the edge to or from idle, so touches never
 * recompose. Until the first interaction is noted, the backdrop is not idle.
 */
object BackdropIdleTracker {
    const val IDLE_TIMEOUT_MS: Long = 120_000L

    @Volatile
    private var lastInteractionUptimeMs: Long = -1L

    private val _isIdle = MutableStateFlow(false)

    /** True once two minutes pass without an interaction, until the next one. */
    val isIdleState: StateFlow<Boolean> = _isIdle.asStateFlow()

    fun noteInteraction() {
        noteInteraction(SystemClock.uptimeMillis())
    }

    internal fun noteInteraction(nowMs: Long) {
        lastInteractionUptimeMs = nowMs
        if (_isIdle.value) _isIdle.value = false
    }

    internal fun markIdle() {
        if (!_isIdle.value) _isIdle.value = true
    }

    internal fun isIdleAt(nowMs: Long): Boolean {
        val last = lastInteractionUptimeMs
        return last >= 0L && nowMs - last >= IDLE_TIMEOUT_MS
    }

    /** Restores the never-interacted state (tests only). */
    internal fun resetForTests() {
        lastInteractionUptimeMs = -1L
        _isIdle.value = false
    }
}

@Composable
private fun rememberBackdropDrift(drifts: Boolean): State<Float> {
    val drift = remember { mutableFloatStateOf(0f) }
    if (!drifts) {
        drift.floatValue = 0f
        return drift
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reduceMotion = rememberReduceMotion()
    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    var isPowerSave by remember(powerManager) {
        mutableStateOf(powerManager?.isPowerSaveMode == true)
    }
    var thermalThrottled by remember(powerManager) {
        mutableStateOf(isThermalThrottled(powerManager))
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
            thermalThrottled = status >= LiquidOrbFramePolicy.THERMAL_SEVERE
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            unregisterThermal()
        }
    }
    val idle by BackdropIdleTracker.isIdleState.collectAsState()
    val shouldAnimate = backdropShouldAnimate(
        drifts = drifts,
        userEnabled = AppearanceSettings.backdropDrift,
        reduceMotion = reduceMotion,
        powerSave = isPowerSave,
        thermalThrottled = thermalThrottled,
        idle = idle,
    )
    // Kept across pauses (and the effect restarts they cause) so resuming
    // continues from the frozen phase; no tick loop runs while paused.
    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(shouldAnimate, lifecycle) {
        if (!shouldAnimate) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Idle time that passed while another pause held the drift (power
            // save, thermal) never flipped the tracker; flip it now so the
            // next touch wakes the drift through the idle state alone.
            if (BackdropIdleTracker.isIdleAt(SystemClock.uptimeMillis())) {
                BackdropIdleTracker.markIdle()
                return@repeatOnLifecycle
            }
            var lastTick = SystemClock.uptimeMillis()
            while (true) {
                delay(DRIFT_FRAME_MS)
                val now = SystemClock.uptimeMillis()
                elapsedMs += (now - lastTick).coerceAtLeast(0L)
                lastTick = now
                drift.floatValue = backdropDriftProgress(elapsedMs)
                if (BackdropIdleTracker.isIdleAt(now)) {
                    BackdropIdleTracker.markIdle()
                    break
                }
            }
        }
    }
    return drift
}

/** Off under Reduce Motion and Power Save. */
internal fun isMotionAllowed(context: Context): Boolean {
    if (isReduceMotionEnabled(context)) return false
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return power?.isPowerSaveMode != true
}

private fun isThermalThrottled(powerManager: PowerManager?): Boolean =
    readThermalStatus(powerManager) >= LiquidOrbFramePolicy.THERMAL_SEVERE

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlow(
    color: Color,
    alpha: Float,
    diameter: Float,
    blurPx: Float,
    center: Offset,
    intensities: List<Float>,
) {
    val radius = diameter / 2f
    val reach = radius + 3f * blurPx
    drawCircle(
        brush = Brush.radialGradient(
            colors = intensities.map { intensity ->
                color.copy(alpha = alpha * intensity)
            },
            center = center,
            radius = reach,
        ),
        radius = reach,
        center = center,
    )
}

/** The warm disc's brightness at 20 stops, radius 198.7 pt, blur 72. */
private val WarmProfile = listOf(
    0.978f, 0.974f, 0.961f, 0.937f, 0.898f, 0.84f, 0.762f, 0.665f, 0.554f, 0.438f,
    0.327f, 0.229f, 0.15f, 0.091f, 0.051f, 0.027f, 0.013f, 0.006f, 0.002f, 0.001f,
)

/** The aura's brightness at 20 stops, radius 181.4 pt, blur 84. */
private val AuraProfile = listOf(
    0.903f, 0.895f, 0.869f, 0.826f, 0.766f, 0.689f, 0.599f, 0.5f, 0.4f, 0.305f,
    0.221f, 0.152f, 0.098f, 0.06f, 0.034f, 0.019f, 0.009f, 0.004f, 0.002f, 0.001f,
)
