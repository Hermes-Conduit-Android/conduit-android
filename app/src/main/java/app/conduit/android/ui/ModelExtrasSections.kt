package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.BackgroundReview
import app.conduit.android.data.HelperModelSaveResult
import app.conduit.android.data.HelperModelSetting
import app.conduit.android.data.HelperModelSlot
import app.conduit.android.data.ProfileFallbackChain
import app.conduit.android.data.ProfileFallbackModel
import app.conduit.android.data.ProfileSettingValue
import app.conduit.android.data.ProviderInfo
import app.conduit.android.data.ReasoningLevel
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The provider catalog the pickers below draw on (the same read the Default model section makes). */
@Composable
private fun rememberProviders(connection: ConduitConnection): List<ProviderInfo>? {
    var providers by remember { mutableStateOf<List<ProviderInfo>?>(null) }
    LaunchedEffect(Unit) {
        providers = try {
            connection.modelDefaults()?.providers
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
    return providers
}

private fun modelChoices(providers: List<ProviderInfo>, provider: String, model: String): List<Pair<String, String>> {
    val row = providers.firstOrNull { it.matches(provider) }
    val listed = row?.models.orEmpty().map { it.id to (it.label ?: it.id) }
    // A saved model the catalog no longer lists stays a choice.
    return if (model.isNotEmpty() && listed.none { it.first == model }) listOf(model to model) + listed else listed
}

/**
 * Settings > Models & providers > Fallback models, after iOS
 * `ProfileFallbackModelsSection`: the models Hermes tries, in order, when the
 * default fails (`fallback_providers`), plus the subagents' own list
 * (`delegation.fallback_providers`, which follows the chat's while unset).
 * Hand-written routing on an entry (`base_url`, `key_env`) is kept on save.
 */
@Composable
fun FallbackModelsSection(connection: ConduitConnection) {
    val scope = rememberCoroutineScope()
    val providers = rememberProviders(connection)
    var chat by remember { mutableStateOf<List<ProfileFallbackModel>?>(null) }
    var delegate by remember { mutableStateOf<ProfileFallbackChain?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        failed = false
        try {
            chat = connection.fallbackModels()
            delegate = connection.delegateFallbackModels()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
        }
    }

    fun saveChat(entries: List<ProfileFallbackModel>) {
        val before = chat
        chat = entries
        status = null
        busy = true
        scope.launch {
            try {
                connection.setFallbackModels(entries)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat = before
                status = app.conduit.android.data.trf("Could not save fallback models: %s", dashboardErrorMessage(e))
            } finally {
                busy = false
            }
        }
    }

    fun saveDelegate(chain: ProfileFallbackChain) {
        val before = delegate
        delegate = chain
        status = null
        busy = true
        scope.launch {
            try {
                connection.setDelegateFallbackModels(chain)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delegate = before
                status = app.conduit.android.data.trf("Could not save fallback models: %s", dashboardErrorMessage(e))
            } finally {
                busy = false
            }
        }
    }

    InfoSection(tr("Fallback models")) {
        Footnote(tr("If the default model fails, Hermes tries these in order."))
        val list = chat
        when {
            list == null && failed -> {
                Footnote(tr("Couldn't load Hermes' model catalog."))
                ActionButton(tr("Try Again"), ConduitColors.Accent) { reload += 1 }
            }
            list == null || providers == null -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
            }
            else -> {
                FallbackList(list, providers, busy, ::saveChat)
                delegate?.let { chain ->
                    Footnote(tr("Subagents"))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Same as chats"), color = ConduitColors.TextPrimary, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Switch(
                            checked = chain.inherits,
                            enabled = !busy,
                            onCheckedChange = { saveDelegate(chain.copy(inherits = it)) },
                            colors = accentSwitchColors(),
                        )
                    }
                    if (!chain.inherits) {
                        FallbackList(chain.entries, providers, busy) { saveDelegate(chain.copy(entries = it)) }
                        if (chain.entries.isEmpty()) Footnote(tr("Subagents have no fallback."))
                    }
                }
                status?.let { Text(it, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp) }
            }
        }
    }
}

@Composable
private fun FallbackList(
    entries: List<ProfileFallbackModel>,
    providers: List<ProviderInfo>,
    busy: Boolean,
    onChange: (List<ProfileFallbackModel>) -> Unit,
) {
    // Edits stay on the page until Save, so a half-picked row is never sent.
    var draft by remember(entries) { mutableStateOf(entries) }
    val dirty = draft != entries
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        draft.forEachIndexed { index, entry ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ConduitColors.overlay(0.04f), RoundedCornerShape(14.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MenuRow(
                    label = tr("Provider"),
                    value = providers.firstOrNull { it.matches(entry.provider) }?.title ?: entry.provider.ifEmpty { tr("Not set") },
                    choices = providers.map { it.name to it.title },
                    onPick = { picked ->
                        if (picked != entry.provider) {
                            val first = providers.firstOrNull { it.name == picked }?.models?.firstOrNull()?.id.orEmpty()
                            draft = draft.toMutableList().also { it[index] = entry.copy(provider = picked, model = first) }
                        }
                    },
                )
                val choices = modelChoices(providers, entry.provider, entry.model)
                MenuRow(
                    label = tr("Model"),
                    value = choices.firstOrNull { it.first == entry.model }?.second ?: entry.model.ifEmpty { tr("Not set") },
                    choices = choices,
                    onPick = { picked -> draft = draft.toMutableList().also { it[index] = entry.copy(model = picked) } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallAction(tr("Move Earlier"), enabled = index > 0 && !busy) {
                        draft = draft.toMutableList().also { it.add(index - 1, it.removeAt(index)) }
                    }
                    SmallAction(tr("Move Later"), enabled = index < draft.lastIndex && !busy) {
                        draft = draft.toMutableList().also { it.add(index + 1, it.removeAt(index)) }
                    }
                    SmallAction(tr("Remove"), enabled = !busy, destructive = true) {
                        draft = draft.toMutableList().also { it.removeAt(index) }
                    }
                }
            }
        }
        if (draft.isEmpty()) Footnote(tr("No fallback models."))
        ActionButton(tr("Add Fallback Model"), ConduitColors.Accent, enabled = !busy && providers.isNotEmpty()) {
            val provider = providers.first()
            draft = draft + ProfileFallbackModel(provider.name, provider.models.firstOrNull()?.id.orEmpty())
        }
        if (dirty) {
            ActionButton(
                if (busy) tr("Saving…") else tr("Save Fallback Models"),
                ConduitColors.Accent,
                enabled = !busy,
            ) { onChange(draft) }
        }
    }
}

@Composable
private fun SmallAction(label: String, enabled: Boolean, destructive: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        color = when {
            !enabled -> ConduitColors.TextSecondary.copy(alpha = 0.5f)
            destructive -> ConduitColors.Attention
            else -> ConduitColors.Accent
        },
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .background(ConduitColors.overlay(0.06f), RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

private const val SAME_AS_CHATS = ""
private const val INHERIT_REASONING = "inherit"

/**
 * Settings > Models & providers > Helper models, after iOS `HelperModelViews`:
 * the side jobs Hermes runs on a model of their own (image reading, compaction,
 * titles, review, voice replies, plugin slots), each defaulting to the chat's
 * model. A pick saves the whole slot (`POST /api/model/set`, scope auxiliary).
 * Background review also says when it runs ([BackgroundReviewSettings]).
 */
@Composable
fun HelperModelsSection(connection: ConduitConnection) {
    val providers = rememberProviders(connection)
    var slots by remember { mutableStateOf<List<HelperModelSlot>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        failed = false
        try {
            slots = connection.helperModels()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
        }
    }

    InfoSection(tr("Helper models")) {
        Footnote(tr("Smaller jobs Hermes does beside the chat. Each follows the chat's model unless you pick another."))
        val list = slots
        when {
            list == null && failed -> {
                Footnote(tr("Couldn't load Hermes' model catalog."))
                ActionButton(tr("Try Again"), ConduitColors.Accent) { reload += 1 }
            }
            list == null || providers == null -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
            }
            list.isEmpty() -> Footnote(tr("This Hermes has no helper model slots."))
            else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                list.forEach { slot ->
                    HelperSlotCard(slot, providers, connection) { saved ->
                        slots = slots?.map { if (it.id == saved.id) saved else it }
                    }
                }
            }
        }
    }
}

/**
 * Standalone picker screen for a single profile-scoped helper model slot (e.g. `conduit_work_watch`
 * opened from Edit Bot > Work > Watch Model, matching iOS `HelperModelPage`).
 */
@Composable
fun HelperModelSlotScreen(
    connection: ConduitConnection,
    profile: String,
    taskId: String,
    title: String,
    onBack: () -> Unit,
) {
    val providers = rememberProviders(connection)
    var slot by remember(profile, taskId) { mutableStateOf<HelperModelSlot?>(null) }
    var loaded by remember(profile, taskId) { mutableStateOf(false) }
    var failed by remember(profile, taskId) { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(profile, taskId, reload) {
        failed = false
        loaded = false
        try {
            slot = connection.helperModelsForProfile(profile).firstOrNull { it.id == taskId }
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            loaded = true
        }
    }

    ConduitBackdrop {
        Column(modifier = Modifier.fillMaxSize()) {
            ConduitTopBar(title = title, onBack = onBack)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val activeSlot = slot
                when {
                    failed && activeSlot == null -> {
                        Footnote(tr("Could not load models."))
                        ActionButton(tr("Try Again"), ConduitColors.Accent) { reload += 1 }
                    }
                    !loaded || providers == null -> Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                    activeSlot == null -> Footnote(tr("This Hermes has no helper models to set."))
                    else -> HelperSlotCard(
                        slot = activeSlot,
                        providers = providers,
                        connection = connection,
                        profile = profile,
                        initialExpanded = true,
                    ) { saved -> slot = saved }
                }
            }
        }
    }
}

@Composable
private fun HelperSlotCard(
    slot: HelperModelSlot,
    providers: List<ProviderInfo>,
    connection: ConduitConnection,
    profile: String? = null,
    initialExpanded: Boolean = false,
    onSaved: (HelperModelSlot) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val setting = slot.setting
    var expanded by remember { mutableStateOf(initialExpanded) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var needsConfirmation by remember { mutableStateOf<Pair<HelperModelSetting, String>?>(null) }

    fun save(next: HelperModelSetting, confirmed: Boolean = false) {
        busy = true
        message = null
        scope.launch {
            try {
                val result = if (profile != null) {
                    connection.setHelperModelForProfile(profile, next, confirmed)
                } else {
                    connection.setHelperModel(next, confirmed)
                }
                when (result) {
                    HelperModelSaveResult.Saved -> {
                        needsConfirmation = null
                        onSaved(slot.copy(setting = next))
                    }
                    is HelperModelSaveResult.NeedsConfirmation -> needsConfirmation = next to result.message
                    is HelperModelSaveResult.Refused -> message = result.message
                }
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ConduitColors.overlay(0.04f), RoundedCornerShape(14.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(slot.title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text(slot.value, color = ConduitColors.TextSecondary, fontSize = 13.sp)
            }
            Text(if (expanded) "⌃" else "⌄", color = ConduitColors.TextSecondary, fontSize = 15.sp)
        }
        if (expanded) {
            if (slot.caption.isNotEmpty()) Footnote(slot.caption)
            val followTitle = slot.followsTitle?.let { trf("Same as %s", it) } ?: tr("Same as chats")
            val selection = if (setting.followsChats) SAME_AS_CHATS else setting.provider
            MenuRow(
                label = tr("Provider"),
                value = if (setting.followsChats) followTitle
                else providers.firstOrNull { it.matches(setting.provider) }?.title ?: setting.provider,
                choices = listOf(SAME_AS_CHATS to followTitle) + providers.map { it.name to it.title },
                onPick = { picked ->
                    if (picked == selection) return@MenuRow
                    if (picked == SAME_AS_CHATS) {
                        save(setting.withModel("auto", ""))
                    } else {
                        val first = providers.firstOrNull { it.name == picked }?.models?.firstOrNull()?.id.orEmpty()
                        save(setting.withModel(picked, first))
                    }
                },
            )
            if (!setting.followsChats) {
                val choices = modelChoices(providers, setting.provider, setting.model)
                MenuRow(
                    label = tr("Model"),
                    value = choices.firstOrNull { it.first == setting.model }?.second ?: setting.model.ifEmpty { tr("Not set") },
                    choices = choices,
                    onPick = { picked -> if (picked != setting.model) save(setting.copy(model = picked)) },
                )
                MenuRow(
                    label = tr("Reasoning"),
                    value = setting.reasoningEffort?.let { ReasoningLevel.displayTitle(it) } ?: tr("Same as chats"),
                    choices = listOf(INHERIT_REASONING to tr("Same as chats")) + ReasoningLevel.entries.map { it.word to it.title },
                    onPick = { picked ->
                        save(setting.copy(reasoningEffort = if (picked == INHERIT_REASONING) null else picked))
                    },
                )
            }
            if (busy) CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp, modifier = Modifier.padding(4.dp))
            needsConfirmation?.let { (pending, text) ->
                Text(text, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp)
                ActionButton(tr("Use It Anyway"), ConduitColors.Accent, enabled = !busy) { save(pending, confirmed = true) }
            }
            message?.let { Text(it, color = ConduitColors.Attention, fontSize = 13.sp, lineHeight = 17.sp) }
            setting.endpointHost?.let {
                Footnote(trf("Runs on your endpoint at %s. A model from another provider moves it off.", it))
            }
            if (slot.id == BackgroundReview.TASK) BackgroundReviewSettings(connection)
        }
    }
}

/**
 * Background review's on/off switch and how often it runs (iOS
 * `HelperModelSwitchSection`). One save at a time, and nothing can be edited
 * while one runs, so no answer lands over a newer change.
 */
@Composable
private fun BackgroundReviewSettings(connection: ConduitConnection) {
    val scope = rememberCoroutineScope()
    var values by remember { mutableStateOf<Map<String, ProfileSettingValue>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        failed = false
        try {
            values = connection.profileSettings(BackgroundReview.keys)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }

    Text(tr("Automatic review"), color = ConduitColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val current = values
    if (current == null) {
        if (failed) {
            Footnote(tr("Couldn't read this profile's settings."))
            ActionButton(tr("Try Again"), ConduitColors.Accent) { reload += 1 }
        } else {
            CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp, modifier = Modifier.padding(4.dp))
        }
        return
    }

    fun save(key: String, value: ProfileSettingValue) {
        saving = true
        saveFailed = false
        scope.launch {
            try {
                if (connection.setProfileSetting(key, value)) values = current + (key to value) else saveFailed = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    val on = BackgroundReview.isOn(current)
    SettingsToggleRow(
        title = tr("On"),
        subtitle = tr("Runs when the memory or skill interval below is reached. Off, Hermes reviews a chat only when you ask with /refine."),
        checked = on,
        enabled = !saving,
        onCheckedChange = { save(BackgroundReview.ENABLED, ProfileSettingValue.Bool(it)) },
    )
    if (saveFailed) Text(tr("Couldn’t save that change. Try again."), color = ConduitColors.Attention, fontSize = 13.sp)
    listOf(
        Triple(
            BackgroundReview.MEMORY_INTERVAL,
            tr("Messages between memory reviews"),
            tr("How many of your messages before Hermes looks for what to remember about you. 0 turns memory review off."),
        ),
        Triple(
            BackgroundReview.SKILL_INTERVAL,
            tr("Tool steps between skill reviews"),
            tr("How many tool-using steps before Hermes looks for a skill to create or improve. 0 turns skill review off."),
        ),
    ).forEach { (key, title, caption) ->
        ReviewInterval(title, caption, BackgroundReview.interval(current, key), on, saving) {
            save(key, ProfileSettingValue.Number(it.toDouble()))
        }
    }
}

/** One interval and its Save. What was typed stays after a failed save. */
@Composable
private fun ReviewInterval(title: String, caption: String, saved: Int, on: Boolean, saving: Boolean, onSave: (Int) -> Unit) {
    var draft by rememberSaveable(saved) { mutableStateOf(saved.toString()) }
    val number = BackgroundReview.parseInterval(draft)
    Column(modifier = Modifier.alpha(if (on) 1f else 0.5f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text(title) },
            enabled = on && !saving,
            isError = number == null,
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        if (number == null) Text(tr("Enter a whole number, 0 or more."), color = ConduitColors.Destructive, fontSize = 13.sp)
        Footnote(caption)
        ActionButton(tr("Save"), ConduitColors.Accent, enabled = on && !saving && number != null && number != saved) {
            number?.let(onSave)
        }
    }
}
