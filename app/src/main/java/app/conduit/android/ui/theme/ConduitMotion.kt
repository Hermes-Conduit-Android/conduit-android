package app.conduit.android.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Shared iOS-matched spring & timing curves for Hermes Conduit.
 *
 * Every spring collapses cleanly to a 220 ms ease-out tween when Reduce Motion is active.
 */
object ConduitMotion {
    const val SETTLE_DURATION_MS: Int = 220
    const val REDUCED_SETTLE_DURATION_MS: Int = SETTLE_DURATION_MS
    const val PROFILE_FADE_OUT_MS: Int = 170
    const val PRESS_SCALE: Float = 0.95f
    const val REDUCED_PRESS_ALPHA: Float = 0.70f

    fun <T> easeSpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) settleSpec(reduceMotion = true) else spring(dampingRatio = 0.90f, stiffness = 220f)

    fun <T> overshootSpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) settleSpec(reduceMotion = true) else spring(dampingRatio = 0.72f, stiffness = 260f)

    fun <T> responseSpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) settleSpec(reduceMotion = true) else spring(dampingRatio = 0.82f, stiffness = 400f)

    fun <T> settleSpec(reduceMotion: Boolean = false): TweenSpec<T> = tween(
        durationMillis = if (reduceMotion) REDUCED_SETTLE_DURATION_MS else SETTLE_DURATION_MS,
        easing = LinearOutSlowInEasing,
    )

    fun <T> profileFadeOutSpec(reduceMotion: Boolean = false): TweenSpec<T> = tween(
        durationMillis = if (reduceMotion) 120 else PROFILE_FADE_OUT_MS,
        easing = FastOutLinearInEasing,
    )

    val easeFloatSpring: SpringSpec<Float> = spring(dampingRatio = 0.90f, stiffness = 220f)
    val overshootFloatSpring: SpringSpec<Float> = spring(dampingRatio = 0.72f, stiffness = 260f)
}

internal fun isReduceMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f
}.getOrDefault(false)

/** Returns `true` when Android's global animator duration scale is disabled (`0f`). */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { isReduceMotionEnabled(context) }
}

/**
 * Tactile press scale (`0.95f` on [ConduitMotion.overshootSpec]) applied in the graphics layer
 * with zero relayout and zero recompositions. Under Reduce Motion, keeps scale at `1f` and
 * subtly dims alpha instead.
 *
 * When [reduceMotion] is `null`, automatically queries Android's `ANIMATOR_DURATION_SCALE`.
 */
fun Modifier.conduitPressable(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = ConduitMotion.PRESS_SCALE,
    reduceMotion: Boolean? = null,
): Modifier = this then ConduitPressableElement(
    interactionSource = interactionSource,
    enabled = enabled,
    pressedScale = pressedScale,
    reduceMotion = reduceMotion,
)

private data class ConduitPressableElement(
    val interactionSource: InteractionSource,
    val enabled: Boolean,
    val pressedScale: Float,
    val reduceMotion: Boolean?,
) : ModifierNodeElement<ConduitPressableNode>() {
    override fun create(): ConduitPressableNode = ConduitPressableNode(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = pressedScale,
        reduceMotion = reduceMotion,
    )

    override fun update(node: ConduitPressableNode) {
        node.updateParams(
            interactionSource = interactionSource,
            enabled = enabled,
            pressedScale = pressedScale,
            reduceMotion = reduceMotion,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "conduitPressable"
        properties["enabled"] = enabled
        properties["pressedScale"] = pressedScale
        properties["reduceMotion"] = reduceMotion
    }
}

private class ConduitPressableNode(
    private var interactionSource: InteractionSource,
    private var enabled: Boolean,
    private var pressedScale: Float,
    private var reduceMotion: Boolean?,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {

    private val scaleAnim = Animatable(1f)
    private val alphaAnim = Animatable(1f)
    private var collectJob: Job? = null

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
    }

    fun updateParams(
        interactionSource: InteractionSource,
        enabled: Boolean,
        pressedScale: Float,
        reduceMotion: Boolean?,
    ) {
        val sourceChanged = this.interactionSource !== interactionSource
        this.interactionSource = interactionSource
        this.enabled = enabled
        this.pressedScale = pressedScale
        this.reduceMotion = reduceMotion
        if (sourceChanged && isAttached) {
            startCollecting()
        }
        if (!enabled && isAttached) {
            coroutineScope.launch {
                scaleAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
            }
        }
    }

    private fun effectiveReduceMotion(): Boolean =
        reduceMotion ?: if (isAttached) isReduceMotionEnabled(currentValueOf(LocalContext)) else false

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            var activePresses = 0
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> activePresses++
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        activePresses = (activePresses - 1).coerceAtLeast(0)
                    }
                    else -> return@collect
                }
                val isPressed = enabled && activePresses > 0
                if (effectiveReduceMotion()) {
                    launch { scaleAnim.snapTo(1f) }
                    launch {
                        alphaAnim.animateTo(
                            targetValue = if (isPressed) ConduitMotion.REDUCED_PRESS_ALPHA else 1f,
                            animationSpec = ConduitMotion.settleSpec(reduceMotion = true),
                        )
                    }
                } else {
                    launch { alphaAnim.snapTo(1f) }
                    launch {
                        scaleAnim.animateTo(
                            targetValue = if (isPressed) pressedScale else 1f,
                            animationSpec = ConduitMotion.overshootSpec(reduceMotion = false),
                        )
                    }
                }
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val s = scaleAnim.value
                scaleX = s
                scaleY = s
                alpha = alphaAnim.value
            }
        }
    }
}

/**
 * Soft alpha edge dissolve (`0.0 -> 0%`, `0.45 -> 15%`, `1.0 -> 100%`) using an offscreen layer
 * and [BlendMode.DstIn] so scrollable content fades smoothly beneath floating top/bottom chrome.
 */
fun Modifier.conduitSoftEdgeFade(
    top: Dp = 0.dp,
    bottom: Dp = 0.dp,
): Modifier {
    if (top <= 0.dp && bottom <= 0.dp) return this
    return this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            val topPx = top.toPx().coerceIn(0f, size.height * 0.5f)
            if (topPx > 0f) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.45f to Color.Black.copy(alpha = 0.15f),
                        1.0f to Color.Black,
                        startY = 0f,
                        endY = topPx,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(size.width, topPx),
                    blendMode = BlendMode.DstIn,
                )
            }
            val bottomPx = bottom.toPx().coerceIn(0f, size.height * 0.5f)
            if (bottomPx > 0f) {
                val startY = size.height - bottomPx
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Black,
                        0.55f to Color.Black.copy(alpha = 0.15f),
                        1.0f to Color.Transparent,
                        startY = startY,
                        endY = size.height,
                    ),
                    topLeft = Offset(0f, startY),
                    size = Size(size.width, bottomPx),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
}

/**
 * Frosted translucent glass chrome fill paired with a `1.dp` vertical specular
 * [ConduitColors.glassBorderBrush] rim. Reads [AppearanceSettings.isDark] directly so it
 * recomposes when the app theme switches.
 */
fun Modifier.conduitGlassChrome(
    shape: Shape,
    fillAlphaDark: Float = 0.08f,
    fillAlphaLight: Float = 0.72f,
): Modifier {
    val fill = Color.White.copy(
        alpha = if (AppearanceSettings.isDark) fillAlphaDark else fillAlphaLight,
    )
    return this
        .clip(shape)
        .background(fill, shape)
        .border(width = 1.dp, brush = ConduitColors.glassBorderBrush(), shape = shape)
}
