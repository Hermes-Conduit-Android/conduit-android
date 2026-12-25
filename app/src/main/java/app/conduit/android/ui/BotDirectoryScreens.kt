package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.conduit.android.data.BotDirectoryApi
import app.conduit.android.data.BotDirectoryBot
import app.conduit.android.data.BotDirectoryCategories
import app.conduit.android.data.BotDirectoryCategory
import app.conduit.android.data.BotDirectoryLevel
import app.conduit.android.data.BotDirectoryPolicy
import app.conduit.android.data.BotDirectoryVisibility
import app.conduit.android.data.BotHold
import app.conduit.android.data.BotHolds
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.net.dashboardStatusCode
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.conduitMenuItemColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** A dashboard that's down says so in its own words; other failures keep the short line. */
private fun botDirectoryFailure(e: Throwable, generic: String): String =
    if (dashboardStatusCode(e) == 502) dashboardErrorMessage(e) else generic

private fun whenLabel(seconds: Long): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(app.conduit.android.data.formattingLocale())
        .format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

/**
 * Settings > Bot directory (iOS `BotDirectorySettingsPage`): who may find each category's
 * entries. Set once per category; a bot can narrow an entry of its own, only you widen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotDirectorySettingsScreen(connection: ConduitConnection, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val request = remember(connection) { connection.dashboardRequest() }
    val api = remember(request) { request?.let { BotDirectoryApi(it) } }
    val profile = remember(connection) { connection.savedCredentials()?.profile ?: "default" }
    val scope = rememberCoroutineScope()
    var policy by remember { mutableStateOf<BotDirectoryPolicy?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf<BotDirectoryCategory?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(api, reload) {
        if (api == null) { failure = tr("Couldn't read the bot directory."); return@LaunchedEffect }
        try {
            policy = api.policy(profile)
            failure = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure = botDirectoryFailure(e, tr("Couldn't read the bot directory."))
        }
    }

    fun save(category: BotDirectoryCategory, level: BotDirectoryLevel, bots: List<String>) {
        val api = api ?: return
        saving = category.category
        scope.launch {
            try {
                val saved = api.setPolicy(category.category, level, bots, profile)
                policy = policy?.replacing(saved)
                failure = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = botDirectoryFailure(e, tr("Couldn't save that. Try again."))
            } finally {
                saving = null
            }
        }
    }

    SettingsSubpageScaffold(
        title = tr("Bot directory"),
        onBack = onBack,
        anchorItemKeys = mapOf(tr("Who can find what") to "bot-directory-header"),
    ) {
        item(key = "bot-directory-header") { ConduitSectionHeader(title = tr("Who can find what"), horizontalPadding = ConduitSpacing.XS) }
        val read = policy
        if (read == null && failure == null) {
            item { CircularProgressIndicator(Modifier.padding(ConduitSpacing.ScreenHorizontal).size(24.dp)) }
        }
        failure?.let { msg ->
            item {
                Column {
                    Text(msg, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall)
                    if (read == null) TextButton(onClick = { reload++ }) { Text(tr("Try again")) }
                }
            }
        }
        if (read != null && read.categories.isNotEmpty()) {
            item {
                ConduitSettingsCard {
                    Column {
                        read.categories.forEachIndexed { index, category ->
                            if (index > 0) ConduitHairlineDivider(insetStart = ConduitSpacing.ScreenHorizontal, insetEnd = ConduitSpacing.ScreenHorizontal)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 54.dp)
                                    .clickable(enabled = saving == null) { menuFor = category.category }
                                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.MD),
                                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XXS),
                            ) {
                                Box {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(BotDirectoryCategories.title(category.category), color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
                                        if (category.sensitive) {
                                            Icon(
                                                Icons.Rounded.Lock,
                                                contentDescription = null,
                                                tint = ConduitColors.TextSecondary,
                                                modifier = Modifier.padding(end = ConduitSpacing.XS).size(15.dp),
                                            )
                                        }
                                        if (saving == category.category) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        else Text(category.level.title, color = ConduitColors.Accent, style = MaterialTheme.typography.labelLarge)
                                    }
                                    ConduitDropdownMenu(expanded = menuFor == category.category, onDismissRequest = { menuFor = null }) {
                                        BotDirectoryLevel.entries.forEach { level ->
                                            DropdownMenuItem(
                                                text = { Text(level.title) },
                                                leadingIcon = if (level == category.level) {
                                                    { Icon(Icons.Rounded.Check, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp)) }
                                                } else null,
                                                colors = conduitMenuItemColors(),
                                                onClick = {
                                                    menuFor = null
                                                    if (level == BotDirectoryLevel.Selected) picking = category
                                                    else if (level != category.level) save(category, level, emptyList())
                                                },
                                            )
                                        }
                                    }
                                }
                                Text(
                                    if (category.level == BotDirectoryLevel.Selected && category.bots.isNotEmpty()) {
                                        category.bots.joinToString(", ") { p -> read.bots.firstOrNull { it.profile == p }?.name ?: p }
                                    } else {
                                        category.level.caption
                                    },
                                    color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }
        item {
            Text(
                tr("Your bots register what they have, keep or can get, so the others know whom to ask. The directory holds titles, short descriptions and where things are, never their contents, and finding an entry gives a bot nothing: it still has to ask the bot that has it. A bot can make one of its entries more private; only you can open one up, here or in a bot's Holds."),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = ConduitSpacing.XS),
            )
        }
    }

    picking?.let { category ->
        BotsPickerSheet(
            title = BotDirectoryCategories.title(category.category),
            bots = policy?.bots.orEmpty(),
            initial = category.bots.toSet(),
            onDismiss = { picking = null },
            onSave = { picked -> picking = null; save(category, BotDirectoryLevel.Selected, picked) },
        )
    }
}

/** Picks the bots a Selected bots setting lets find an entry or a category (iOS `BotDirectoryBotsPicker`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BotsPickerSheet(
    title: String,
    bots: List<BotDirectoryBot>,
    initial: Set<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    var picked by remember { mutableStateOf(initial) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ConduitColors.Background,
        dragHandle = null,
    ) {
        ConduitSheetHeader(title = title, onDismiss = onDismiss)
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.SM),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
        ) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(bots, key = { it.profile }) { bot ->
                    val on = bot.profile in picked
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clickable { picked = if (on) picked - bot.profile else picked + bot.profile }
                            .padding(vertical = ConduitSpacing.SM),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(bot.name, color = ConduitColors.TextPrimary, modifier = Modifier.weight(1f))
                        if (on) Icon(Icons.Rounded.Check, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Text(
                tr("These bots can find it in the directory. Finding it doesn't give them what it is: they still have to ask."),
                color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth().padding(vertical = ConduitSpacing.XXS), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(tr("Cancel")) }
                TextButton(enabled = picked.isNotEmpty(), onClick = { onSave(picked.sorted()) }) { Text(tr("Save")) }
            }
        }
    }
}

/**
 * A bot's Holds (iOS `BotHoldsList`): what it registered in the bot directory, who can find
 * each entry and how current it is, with Remove and a pick of who can find it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotHoldsSheet(connection: ConduitConnection, profile: String, botName: String, onDismiss: () -> Unit) {
    val request = remember(connection) { connection.dashboardRequest() }
    val api = remember(request) { request?.let { BotDirectoryApi(it) } }
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var holds by remember { mutableStateOf<BotHolds?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<Set<String>>(emptySet()) }
    var changes by remember { mutableStateOf(0) }
    var removing by remember { mutableStateOf<BotHold?>(null) }
    var picking by remember { mutableStateOf<BotHold?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(api, profile, reload) {
        val started = changes
        try {
            val read = api?.holds(profile) ?: throw IllegalStateException()
            // A change made while this read was out wins over the list it brings back.
            if (changes == started) { holds = read; failure = null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (changes == started) {
                failure = botDirectoryFailure(e, tr("Couldn't read the bot directory."))
            }
        }
    }

    fun setVisibility(hold: BotHold, visibility: BotDirectoryVisibility) {
        val api = api ?: return
        busy = busy + hold.id
        scope.launch {
            try {
                val saved = api.setVisibility(hold.id, visibility, profile)
                changes++
                holds = holds?.replacing(saved)
                failure = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failure = botDirectoryFailure(e, tr("Couldn't change who can find it. Try again."))
            } finally {
                busy = busy - hold.id
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ConduitColors.Background,
        dragHandle = null,
    ) {
        ConduitSheetHeader(title = tr("Bot directory"), onDismiss = onDismiss)
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = ConduitSpacing.SM),
            verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
        ) {
            Text(
                trf("What %s told the bot directory it has, keeps or can get, so your other bots know to ask it. Only titles, short descriptions and where things are, never their contents.", botName),
                color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall,
            )
            failure?.let {
                Text(it, color = ConduitColors.Attention, style = MaterialTheme.typography.bodySmall)
                if (holds == null) TextButton(onClick = { reload++ }) { Text(tr("Try again")) }
            }
            val read = holds
            if (read == null && failure == null) CircularProgressIndicator(Modifier.padding(ConduitSpacing.LG).size(24.dp))
            if (read != null && read.entries.isEmpty()) {
                Text(trf("Nothing registered yet. %s adds what it holds when another bot may need it.", botName), color = ConduitColors.TextSecondary)
            }
            read?.entries?.forEach { hold ->
                ConduitSettingsCard {
                    Column(Modifier.fillMaxWidth().padding(ConduitSpacing.MD), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.XXS)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(hold.title, color = ConduitColors.TextPrimary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (hold.id in busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clickable { removing = hold }
                                    .padding(start = ConduitSpacing.MD),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(tr("Remove"), color = ConduitColors.Destructive, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        Text("${hold.relation.title} · ${BotDirectoryCategories.title(hold.category)}", color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelMedium)
                        if (hold.summary.isNotEmpty()) Text(hold.summary, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodySmall)
                        HoldStanding(hold, botName)
                        hold.fileCheck?.let { check ->
                            Text(
                                if (check.present) trf("File there %s", whenLabel(check.atSeconds)) else trf("File missing %s", whenLabel(check.atSeconds)),
                                color = if (check.present) ConduitColors.TextSecondary else ConduitColors.Attention,
                                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            )
                        }
                        Box {
                            Row(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clickable(enabled = hold.id !in busy) { menuFor = hold.id },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    trf("Found by: %s", BotHold.foundBy(hold, read.bots)),
                                    color = ConduitColors.Accent,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Icon(Icons.Rounded.ArrowDropDown, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
                            }
                            ConduitDropdownMenu(expanded = menuFor == hold.id, onDismissRequest = { menuFor = null }) {
                                @Composable
                                fun item(label: String, on: Boolean, action: () -> Unit) = DropdownMenuItem(
                                    text = { Text(label) },
                                    leadingIcon = if (on) {
                                        { Icon(Icons.Rounded.Check, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp)) }
                                    } else null,
                                    colors = conduitMenuItemColors(),
                                    onClick = { menuFor = null; action() },
                                )
                                item(tr("As its category"), hold.own.level == BotDirectoryVisibility.Level.Category) {
                                    setVisibility(hold, BotDirectoryVisibility(BotDirectoryVisibility.Level.Category))
                                }
                                item(BotDirectoryLevel.Private.title, hold.own.level == BotDirectoryVisibility.Level.Private) {
                                    setVisibility(hold, BotDirectoryVisibility(BotDirectoryVisibility.Level.Private))
                                }
                                item(tr("Selected bots…"), hold.own.level == BotDirectoryVisibility.Level.Selected) { picking = hold }
                                item(BotDirectoryLevel.MyBots.title, hold.own.level == BotDirectoryVisibility.Level.MyBots) {
                                    setVisibility(hold, BotDirectoryVisibility(BotDirectoryVisibility.Level.MyBots))
                                }
                            }
                        }
                    }
                }
            }
            if (read != null && read.entries.isNotEmpty()) {
                Text(
                    trf("%s of %s", read.entries.size.toString(), read.limit.toString()),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(ConduitSpacing.LG))
        }
    }

    removing?.let { hold ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr("Remove from the directory?")) },
            text = { Text(trf("Your other bots stop finding “%s”. %s keeps whatever it is; it can register it again.", hold.title, botName)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    val api = api ?: return@TextButton
                    busy = busy + hold.id
                    scope.launch {
                        try {
                            api.remove(hold.id, profile)
                            changes++
                            holds = holds?.without(hold.id)
                            failure = null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            failure = botDirectoryFailure(e, tr("Couldn't remove it. Try again."))
                        } finally {
                            busy = busy - hold.id
                        }
                    }
                }) { Text(tr("Remove"), color = ConduitColors.Destructive) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(tr("Cancel")) } },
        )
    }

    picking?.let { hold ->
        BotsPickerSheet(
            title = hold.title,
            bots = holds?.bots.orEmpty().filter { !it.profile.equals(profile, ignoreCase = true) },
            initial = if (hold.level == BotDirectoryLevel.Selected) hold.levelBots.toSet() else emptySet(),
            onDismiss = { picking = null },
            onSave = { picked -> picking = null; setVisibility(hold, BotDirectoryVisibility(BotDirectoryVisibility.Level.Selected, picked)) },
        )
    }
}

@Composable
private fun HoldStanding(hold: BotHold, botName: String) {
    val (text, ok) = when (val standing = hold.standing) {
        is BotHold.Standing.Confirmed -> trf("Confirmed %s", whenLabel(standing.atSeconds)) to true
        is BotHold.Standing.NeedsConfirmation -> trf("Needs confirmation, last confirmed %s", whenLabel(standing.sinceSeconds)) to false
        BotHold.Standing.NoLongerHeld -> trf("%s said it no longer has this", botName) to false
        is BotHold.Standing.Moved -> (standing.to?.let { trf("%s said it moved to %s", botName, it) } ?: trf("%s said it moved", botName)) to false
    }
    Text(text, color = if (ok) ConduitColors.Success else ConduitColors.Attention, style = MaterialTheme.typography.labelMedium.tabularNumbers())
}
