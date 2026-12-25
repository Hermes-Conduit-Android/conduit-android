package app.conduit.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.SettingsLandingController
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.rememberReduceMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

/** Active Settings search landing controller for the open Settings subpage. */
val LocalSettingsLanding = staticCompositionLocalOf<SettingsLandingController?> { null }

/** Anchor already attached by [SettingsSubpageScaffold], so nested children skip duplicate anchoring. */
internal val LocalAnchoredByScaffold = staticCompositionLocalOf<String?> { null }

/** Scrolls off-screen [LazyColumn] items into view so [settingsSearchAnchor] can mount and highlight. */
@Composable
fun SettingsLandingScrollEffect(
    listState: LazyListState,
    keyToIndex: StateFlow<Map<Any, Int>>,
    anchorItemKeys: Map<String, Any> = emptyMap(),
) {
    val landing = LocalSettingsLanding.current ?: return
    val reduceMotion = rememberReduceMotion()
    LaunchedEffect(landing, listState, keyToIndex, anchorItemKeys) {
        val scrolled = HashSet<String>()
        combine(keyToIndex, snapshotFlow { listState.layoutInfo.totalItemsCount }) { keys, _ -> keys }.collect { keys ->
            val anchor = landing.anchors.firstOrNull {
                it !in scrolled && landing.wantsAnchor(it) && !landing.isDrawn(it) && (anchorItemKeys[it] ?: it) in keys
            } ?: return@collect
            delay(SettingsLandingController.PUSH_SETTLE_MS)
            if (!landing.wantsAnchor(anchor) || landing.isDrawn(anchor)) return@collect
            val index = keyToIndex.value[anchorItemKeys[anchor] ?: anchor] ?: return@collect
            scrolled += anchor
            val offset = -((listState.layoutInfo.viewportEndOffset - listState.layoutInfo.viewportStartOffset).coerceAtLeast(0) / 4)
            landing.setScrolling(true)
            try {
                if (reduceMotion) listState.scrollToItem(index, offset) else listState.animateScrollToItem(index, offset)
                landing.markScrolled(anchor)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
            } finally {
                landing.setScrolling(false)
            }
        }
    }
}

/** Registers a card or row with [LocalSettingsLanding], scrolls into view, highlights for 2.4 s, and focuses it. */
fun Modifier.settingsSearchAnchor(
    anchorKey: String?,
    cornerRadius: Dp = ConduitRadius.SettingsCard,
): Modifier = composed {
    val landing = LocalSettingsLanding.current
    if (anchorKey == null || landing == null || anchorKey !in landing.anchors || LocalAnchoredByScaffold.current == anchorKey) {
        return@composed this
    }

    val reduceMotion = rememberReduceMotion()
    val bringIntoView = remember { BringIntoViewRequester() }
    val focusRequester = remember { FocusRequester() }
    val target by landing.target.collectAsStateWithLifecycle()
    var marked by remember(landing, anchorKey) { mutableStateOf(false) }

    DisposableEffect(landing, anchorKey) {
        landing.drew(anchorKey)
        onDispose { landing.erased(anchorKey) }
    }
    LaunchedEffect(landing, target, anchorKey) {
        if (target != anchorKey) { marked = false; return@LaunchedEffect }
        if (!landing.claim(anchorKey)) return@LaunchedEffect
        var completed = false
        try {
            if (landing.scrolling.value) {
                landing.scrolling.first { !it }
            } else if (!landing.wasScrolled(anchorKey)) {
                delay(SettingsLandingController.PUSH_SETTLE_MS)
            }
            runCatching { bringIntoView.bringIntoView() }
            marked = true
            completed = true
            delay(SettingsLandingController.FOCUS_DELAY_MS)
            runCatching { focusRequester.requestFocus() }
            delay(SettingsLandingController.MARK_DURATION_MS)
            marked = false
        } finally {
            if (!completed) landing.unclaim(anchorKey)
        }
    }

    val duration = when {
        reduceMotion -> 0
        marked -> SettingsLandingController.FADE_IN_MS
        else -> SettingsLandingController.FADE_OUT_MS
    }
    val alpha by animateFloatAsState(if (marked) 1f else 0f, tween(duration), label = "settingsSearchHighlight")
    val accent = ConduitColors.Accent
    val outset = if (cornerRadius >= ConduitRadius.SettingsCard) 4.dp else 0.dp
    this
        .bringIntoViewRequester(bringIntoView)
        .focusRequester(focusRequester)
        .focusable(enabled = marked)
        .drawWithContent {
            drawContent()
            if (alpha > 0.001f) {
                val r = CornerRadius(cornerRadius.toPx())
                val stroke = 2.dp.toPx()
                val pad = outset.toPx()
                val origin = Offset(-pad + stroke / 2f, -pad + stroke / 2f)
                val box = Size((size.width + pad * 2f - stroke).coerceAtLeast(0f), (size.height + pad * 2f - stroke).coerceAtLeast(0f))
                drawRoundRect(accent.copy(alpha = 0.10f * alpha), origin, box, r)
                drawRoundRect(accent.copy(alpha = alpha), origin, box, r, style = Stroke(stroke))
            }
        }
}
