package app.conduit.android.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.ChatCache
import app.conduit.android.data.OfflineBot
import app.conduit.android.data.OfflineChatKeeper
import app.conduit.android.data.OfflineChats
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val AMOUNTS_EVERY_MS = 5_000L
private const val LOCKED_RETRY_MS = 1_000L

/** What one bot has on this phone. */
private data class SavedAmount(val chats: Int, val bytes: Long, val newest: Long?)

/** Settings > Offline chats: which bots keep chats here that were never opened, how far back, and the space they take. */
@Composable
internal fun OfflineChatsScreen(
    dashboard: String,
    /** Every bot of the dashboard: its profile and its name. */
    bots: List<Pair<String, String>>,
    cache: ChatCache,
    keeper: OfflineChatKeeper,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress by keeper.progress.collectAsStateWithLifecycle()
    val full by keeper.full.collectAsStateWithLifecycle()
    var chosen by remember(dashboard) { mutableStateOf<OfflineChats?>(null) }
    var amounts by remember(dashboard) { mutableStateOf(emptyMap<String, SavedAmount>()) }
    var failed by remember { mutableStateOf(false) }
    var latest by remember { mutableIntStateOf(0) }
    var refresh by remember(dashboard) { mutableIntStateOf(0) }
    val isSaving = progress != null
    LaunchedEffect(dashboard) {
        while (chosen == null) {
            val loaded = withContext(Dispatchers.IO) { cache.offlineChatsOrNull(dashboard) }
            if (loaded != null) chosen = loaded else delay(LOCKED_RETRY_MS)
        }
    }
    LaunchedEffect(dashboard, bots, isSaving, chosen, refresh) {
        // A bot with a choice kept here but gone from the dashboard still needs its space shown.
        val profiles = (bots.map { it.first } + (chosen?.bots?.keys ?: emptySet())).distinct()
        withContext(Dispatchers.IO) {
            // While chats come in, only now and then: this opens every saved chat.
            do {
                amounts = profiles.associateWith { profile ->
                    val saved = cache.savedChats(dashboard, profile)
                    SavedAmount(saved.size, saved.sumOf { it.bytes }, saved.maxOfOrNull { it.savedAt })
                }
                delay(AMOUNTS_EVERY_MS)
            } while (isSaving)
        }
    }
    fun choose(next: OfflineChats) {
        chosen = next
        latest += 1
        val mine = latest
        scope.launch {
            val isSaved = keeper.choose(dashboard, next)
            // An older choice says nothing about the one made after it.
            if (mine != latest) return@launch
            failed = !isSaved
            if (isSaved) {
                // Cleanup has finished: the space used is new even though nothing else changed.
                refresh += 1
                return@launch
            }
            val kept = withContext(Dispatchers.IO) { cache.offlineChatsOrNull(dashboard) }
            if (mine == latest) chosen = kept
        }
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Offline chats"),
        onBack = onBack,
        anchorItemKeys = mapOf(tr("Keep more chats") to "bots", tr("Saving") to "saving"),
    ) {
        item(key = "about") {
            Footnote(tr("The search in Chats looks through every chat saved on this phone, with or without a connection. Chats you open are saved. Turn a bot on to also keep its recent chats that you haven't opened here."))
        }
        if (failed) item(key = "failed") {
            SettingsNoticeBanner(message = tr("Couldn't save this choice. Try again."), isError = true)
        }
        val chats = chosen ?: return@SettingsSubpageScaffold
        // A bot gone from the dashboard can still have a choice kept here: show it so it can be turned off.
        val choiceRows = bots + chats.bots.keys.filter { profile -> bots.none { it.first == profile } }.map { it to it }
        item(key = "bots") {
            ConduitSectionHeader(title = tr("Keep more chats"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    choiceRows.forEachIndexed { index, (profile, name) ->
                        if (index > 0) ConduitHairlineDivider(insetStart = 14.dp)
                        BotRow(
                            name = name,
                            choice = chats.bots[profile],
                            amount = amounts[profile],
                            isFull = profile in full,
                            onChoose = { bot -> choose(chats.copy(bots = if (bot == null) chats.bots - profile else chats.bots + (profile to bot))) },
                        )
                    }
                }
            }
        }
        item(key = "saving") {
            ConduitSectionHeader(title = tr("Saving"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = tr("Only on Wi-Fi"),
                        subtitle = tr("When off, chats are also fetched over mobile data."),
                        checked = chats.wifiOnly,
                        onCheckedChange = { choose(chats.copy(wifiOnly = it)) },
                    )
                    ConduitHairlineDivider(insetStart = 14.dp)
                    SettingsInfoRow(tr("Space used"), Formatter.formatShortFileSize(context, amounts.values.sumOf { it.bytes }))
                    progress?.let {
                        ConduitHairlineDivider(insetStart = 14.dp)
                        SettingsInfoRow(tr("Saving now"), trf("%s of %s chats", it.saved, it.total))
                    }
                }
            }
        }
        item(key = "privacy") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Footnote(
                    trf(
                        "At most %s chats or %s are kept for each bot, and the oldest go first.",
                        ChatCache.MAX_TRANSCRIPTS,
                        Formatter.formatShortFileSize(context, ChatCache.MAX_SCOPE_BYTES),
                    ),
                )
                Footnote(tr("The copies are encrypted on this phone. They are deleted when you sign out, remove the dashboard, or use Delete Saved Chats in Help & privacy, which also turns every bot here off."))
            }
        }
    }
}

@Composable
private fun BotRow(name: String, choice: OfflineBot?, amount: SavedAmount?, isFull: Boolean, onChoose: (OfflineBot?) -> Unit) {
    val context = LocalContext.current
    val days = OfflineChatKeeper.DAYS
    fun label(count: Int) = trf("Last %s days", count)
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp)) {
            SettingsPickerRow(
                title = name,
                value = choice?.let { label(it.days) } ?: tr("Off"),
                choices = listOf(tr("Off")) + days.map(::label),
                onPick = { index -> onChoose(days.getOrNull(index - 1)?.let { (choice ?: OfflineBot(it)).copy(days = it) }) },
            )
            val saved = amount?.newest?.let {
                trf("Saved chats: %s, %s. Last saved: %s.", amount.chats, Formatter.formatShortFileSize(context, amount.bytes), ago(it))
            } ?: tr("No chats are saved on this phone yet.")
            Text(saved, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
            if (isFull && choice != null) {
                Text(tr("There is no room for all of these days, so the oldest chats are left out."), style = MaterialTheme.typography.bodySmall, color = ConduitColors.Attention)
            }
        }
        if (choice != null) {
            SettingsToggleRow(
                title = tr("Include group chats"),
                subtitle = tr("Also chats that other people or their bots are in."),
                checked = choice.groupChats,
                onCheckedChange = { onChoose(choice.copy(groupChats = it)) },
            )
        }
    }
}
