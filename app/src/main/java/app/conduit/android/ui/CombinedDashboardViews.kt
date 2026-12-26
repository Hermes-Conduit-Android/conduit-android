package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.KeptDashboard
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.CombinedDashboardBadge
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitCountBadge
import app.conduit.android.ui.theme.ConduitSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The combined dashboard whose chat, Pulse or tasks are open in place, or null on the dashboard on
 * screen. What belongs to the one on screen (its saved pictures, voice, location) leaves these alone.
 */
val LocalFarDashboard = staticCompositionLocalOf<KeptDashboard?> { null }

/** The profile a card in a chat on [far] acts for: its author's, else the one [far] runs as. */
internal fun farAuthorProfile(far: KeptDashboard, author: String?): String =
    author?.trim()?.ifEmpty { null } ?: far.link.savedCredentials()?.profile?.ifEmpty { null } ?: "default"

@Composable
fun DashboardBadge(mark: DashboardMark, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    CombinedDashboardBadge(
        letter = mark.letter,
        colorIndex = mark.colorIndex,
        dashboardName = mark.name,
        modifier = modifier,
        size = size,
    )
}

/** A chip per combined dashboard: its badge, its name and what is new there (iOS Pulse's chips). */
@Composable
fun DashboardChips(
    marks: List<DashboardMark>,
    selectedId: String?,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
    counts: Map<String, Int> = emptyMap(),
    /** Leads with All, picked as null, for a page that lists every dashboard at once. */
    showsAll: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showsAll) DashboardChip(tr("All"), mark = null, count = 0, isOn = selectedId == null) { onPick(null) }
        marks.forEach { mark ->
            DashboardChip(
                label = mark.name,
                mark = mark,
                count = counts[mark.dashboardId] ?: 0,
                isOn = selectedId == mark.dashboardId,
            ) { onPick(mark.dashboardId) }
        }
    }
}

@Composable
private fun DashboardChip(label: String, mark: DashboardMark?, count: Int, isOn: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    Row(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .background(if (isOn) ConduitColors.Accent.copy(alpha = 0.18f) else ConduitColors.CardFill, CircleShape)
            .border(1.dp, if (isOn) ConduitColors.Accent else ConduitColors.CardStroke, CircleShape)
            .clickable(role = Role.Tab) {
                Haptics.tap(view)
                onClick()
            }
            .semantics { selected = isOn }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (mark != null) DashboardBadge(mark)
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = ConduitColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        ConduitCountBadge(count = count, containerColor = ConduitColors.Accent)
    }
}

/**
 * A page that shows one combined dashboard at a time, in place: [content] gets the picked
 * dashboard's connection and the chips to draw under its title. Without a group there are none.
 */
@Composable
fun DashboardPicker(
    group: List<CombinedDashboard>,
    connection: ConduitConnection,
    counts: Map<String, Int> = emptyMap(),
    content: @Composable (link: ConduitConnection, far: KeptDashboard?, chips: @Composable () -> Unit) -> Unit,
) {
    var pickedId by rememberSaveable { mutableStateOf<String?>(null) }
    val far = group.firstOrNull { it.id == pickedId }?.kept
    val shownId = far?.id ?: group.firstOrNull { it.kept == null }?.id
    CompositionLocalProvider(LocalFarDashboard provides far) {
        key(far) {
            content(far?.link ?: connection, far) {
                if (group.isNotEmpty()) {
                    DashboardChips(marks = group.map { it.mark }, selectedId = shownId, onPick = { pickedId = it }, counts = counts)
                }
            }
        }
    }
}

/**
 * Pulse with a chip per combined dashboard on top (iOS stage 4d): each shows that dashboard's Pulse
 * in place, with how many of its cards are new. One whose Pulse doesn't answer has no chip.
 */
@Composable
fun CombinedPulseScreen(
    group: List<CombinedDashboard>,
    connection: ConduitConnection,
    onBack: () -> Unit,
    onOpenChat: (storedId: String, profile: String?) -> Unit,
    onOpenFarChat: (dashboardId: String, storedId: String, profile: String?) -> Unit,
    onNewChat: () -> Unit,
    showBackButton: Boolean = true,
    initialShowSettings: Boolean = false,
    initialCardId: Int? = null,
    onSeen: () -> Unit = {},
    onOpenPhoneSettings: () -> Unit = {},
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val unseen by produceState(emptyMap<String, Int>(), group) {
        value = value.filterKeys { id -> group.any { it.id == id } }
        if (group.isEmpty()) return@produceState
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Each on its own, so one that never answers holds no other's chip back.
            for (member in group) launch {
                while (true) {
                    // One that misses an answer keeps its chip and last count.
                    newPulseCards(member)?.let { value = value + (member.id to it) }
                    delay(PULSE_COUNT_POLL_MS)
                }
            }
        }
    }
    val answering = group.filter { it.kept == null || it.id in unseen }
    DashboardPicker(answering.takeIf { it.size > 1 }.orEmpty(), connection, counts = unseen) { link, far, chips ->
        PulseScreen(
            connection = link,
            onBack = onBack,
            onOpenChat = { stored, profile ->
                if (far == null) onOpenChat(stored, profile) else onOpenFarChat(far.id, stored, profile)
            },
            onNewChat = onNewChat,
            showBackButton = showBackButton,
            initialShowSettings = initialShowSettings && far == null,
            initialCardId = initialCardId.takeIf { far == null },
            onSeen = { if (far == null) onSeen() },
            onOpenPhoneSettings = onOpenPhoneSettings,
            chips = chips,
        )
    }
}

private suspend fun newPulseCards(member: CombinedDashboard): Int? = try {
    withTimeoutOrNull(PULSE_ANSWER_LIMIT_MS) { member.link.pulseApi()?.feed(proposals = false, looks = false)?.unseen }
} catch (e: Exception) {
    if (e is CancellationException && e !is TimeoutCancellationException) throw e
    null
}

private const val PULSE_COUNT_POLL_MS = 60_000L
private const val PULSE_ANSWER_LIMIT_MS = 20_000L
