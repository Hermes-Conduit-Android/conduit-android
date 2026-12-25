package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.CronApi
import app.conduit.android.data.CronBlueprint
import app.conduit.android.data.CronDeliveryTarget
import app.conduit.android.data.CronJob
import app.conduit.android.data.CronJobAction
import app.conduit.android.data.CronJobDraft
import app.conduit.android.data.CronPinLogic
import app.conduit.android.data.CronPins
import app.conduit.android.data.CronPushOutcome
import app.conduit.android.data.CronRun
import app.conduit.android.data.CronScheduleDraft
import app.conduit.android.data.CronScheduleText
import app.conduit.android.data.HermesInboxAvailability
import app.conduit.android.data.HermesInboxStore
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitCircleButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.LocalShellBottomChrome
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** The scheduled jobs' reads and writes, one write at a time (iOS `AppState+ScheduledJobs`). */
internal class ScheduledController(
    private val api: CronApi?,
    private val profile: String,
    private val context: android.content.Context,
    val hermesInboxStore: HermesInboxStore? = null,
    private val servesPushOutcomes: () -> Boolean = { false },
) {
    var jobs by mutableStateOf<List<CronJob>>(emptyList())
    var loaded by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    private var latestRead = 0

    /** The job a write is in flight for; while set, other writes are refused (iOS `cronJobActionID`). */
    var actingId by mutableStateOf<String?>(null)

    var runs by mutableStateOf<List<CronRun>>(emptyList())
    var runsJobId by mutableStateOf<String?>(null)
    var runsLoaded by mutableStateOf(false)
    var runsFailure by mutableStateOf<String?>(null)
    private var latestRunsRead = 0

    var targets by mutableStateOf<List<CronDeliveryTarget>>(emptyList())

    suspend fun load() {
        val api = api ?: run { error = tr("Connect to Hermes to check."); loaded = true; return }
        // Only the newest read may answer: a slower one can fail after a refresh has loaded.
        val read = ++latestRead
        loading = true
        try {
            val answer = api.jobs(profile)
            if (read != latestRead) return
            jobs = answer
            loaded = true
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (read == latestRead) error = trf("Could not load scheduled jobs: %s", describe(e))
        } finally {
            if (read == latestRead) loading = false
        }
    }

    suspend fun perform(action: CronJobAction, job: CronJob): Boolean {
        val api = api ?: return false
        if (actingId != null) return false
        actingId = job.id
        return try {
            val updated = api.perform(action, job.id, profile)
            if (updated != null) replace(updated) else load()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = describe(e)
            error = when (action) {
                CronJobAction.PAUSE -> trf("Could not pause scheduled job: %s", reason)
                CronJobAction.RESUME -> trf("Could not resume scheduled job: %s", reason)
                CronJobAction.TRIGGER -> trf("Could not run scheduled job: %s", reason)
            }
            false
        } finally {
            actingId = null
        }
    }

    suspend fun delete(job: CronJob): Boolean {
        val api = api ?: return false
        if (actingId != null) return false
        actingId = job.id
        return try {
            api.delete(job.id, profile)
            jobs = jobs.filterNot { it.id == job.id }
            CronPins.forget(context, profile, job.id)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = trf("Could not delete scheduled job: %s", describe(e))
            false
        } finally {
            actingId = null
        }
    }

    /** Throws Hermes' reason for the editor to show (a schedule it can't read, a missing prompt). */
    suspend fun create(draft: CronJobDraft) {
        val api = api ?: throw IOException(tr("Connect to Hermes to check."))
        val body = draft.createBody() ?: return
        val followUp = draft.createFollowUpUpdates()
        val created = api.create(body, profile)
        if (created == null) {
            load()
            return
        }
        jobs = (jobs.filterNot { it.id == created.id } + created).sortedBy { it.displayName.lowercase() }
        if (followUp != null) {
            try {
                api.update(created.id, followUp, profile)?.let { replace(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = trf("The job is saved, but not its advanced settings: %s", describe(e))
            }
        }
    }

    /** Hermes' blueprint catalog, for the gallery; throws so the sheet can say why. */
    suspend fun loadBlueprints(): List<CronBlueprint> {
        val api = api ?: throw IOException(tr("Connect to Hermes to check."))
        return api.blueprints(profile)
    }

    /** Fills a blueprint's blanks and creates its job (iOS `instantiateCronBlueprint`). */
    suspend fun createFromBlueprint(blueprint: CronBlueprint, values: Map<String, String>): CronJob? {
        val api = api ?: throw IOException(tr("Connect to Hermes to check."))
        val created = api.instantiateBlueprint(
            blueprint.key,
            CronBlueprint.instantiateValues(values, blueprint.fields),
            profile,
        )
        if (created != null) {
            jobs = (jobs.filterNot { it.id == created.id } + created).sortedBy { it.displayName.lowercase() }
        } else {
            load()
        }
        return created
    }

    /** Whether this Hermes keeps change monitors and continuity (0.21.6+). */
    suspend fun supportsAdvancedRun(): Boolean = try {
        api?.supportsAdvancedRun() ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    suspend fun update(job: CronJob, draft: CronJobDraft) {
        val api = api ?: throw IOException(tr("Connect to Hermes to check."))
        val updates = draft.updates(CronJobDraft.from(job))
        if (updates.isEmpty()) return
        val updated = api.update(job.id, updates, profile)
        if (updated != null) replace(updated) else load()
    }

    suspend fun loadTargets() {
        val api = api ?: return
        if (hermesInboxStore?.state?.value?.availability == HermesInboxAvailability.UNKNOWN) hermesInboxStore.refresh()
        val raw = try {
            api.deliveryTargets(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val availability = hermesInboxStore?.state?.value?.availability ?: HermesInboxAvailability.UNKNOWN
        targets = if (raw == null) {
            CronDeliveryTarget.whenInboxAnswers(emptyList(), availability)
        } else {
            CronDeliveryTarget.withInbox(raw, available = availability == HermesInboxAvailability.AVAILABLE)
        }
    }

    suspend fun observeInboxAvailability() {
        hermesInboxStore?.state?.collect { state ->
            val updated = CronDeliveryTarget.whenInboxAnswers(targets, state.availability)
            if (updated != targets) targets = updated
        }
    }

    suspend fun loadRuns(job: CronJob) {
        val api = api ?: run { runsFailure = tr("Connect to Hermes to check."); return }
        // Only the newest read may answer: a late one belongs to an earlier refresh or job.
        val read = ++latestRunsRead
        if (runsJobId != job.id) {
            runs = emptyList()
            runsLoaded = false
            runsJobId = job.id
        }
        runsFailure = null
        val answer = try {
            api.runs(job.id, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (read == latestRunsRead) runsFailure = trf("Could not load scheduled-job runs: %s", describe(e))
            return
        }
        if (read != latestRunsRead) return
        runs = answer
        runsLoaded = true
        // What each run's notification came to is laid over the runs once the
        // notifier answers; without it, or when that read fails, they show as they are.
        if (answer.isEmpty() || !servesPushOutcomes()) return
        val outcomes = try {
            api.pushOutcomes(job.id, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (read == latestRunsRead) runs = CronPushOutcome.merged(answer, outcomes)
    }

    private fun replace(updated: CronJob) {
        jobs = jobs.map { if (it.id == updated.id) updated else it }
    }

    private fun describe(e: Throwable): String = dashboardErrorMessage(e)
}

/**
 * The Tasks tab's Scheduled Jobs page, using `ConduitSettingsCard`,
 * `ConduitSectionHeader`, `ConduitAccentButton`, `ConduitEmptyState`, and `Icons.Rounded.*`
 * while preserving `CronAdvancedCard`, `CronBlueprintSheet`, `JobDetailSheet`, and inline Switch.
 */
@Composable
fun ScheduledJobsScreen(
    connection: ConduitConnection,
    createTrigger: Int = 0,
    blueprintTrigger: Int = 0,
    refreshTrigger: Int = 0,
    onActiveCountChanged: ((Int) -> Unit)? = null,
    hermesInboxStore: HermesInboxStore? = null,
) {
    val context = LocalContext.current
    val far = LocalFarDashboard.current
    val effectiveInboxStore = remember(hermesInboxStore, context, far) {
        hermesInboxStore ?: (context.applicationContext as? ConduitApp)?.takeIf { far == null }?.hermesInboxStore
    }
    val api = remember(connection) { connection.cronApi() }
    val profile = remember(connection) { connection.savedCredentials()?.profile ?: "default" }
    val controller = remember(api, profile, context, effectiveInboxStore) {
        ScheduledController(api, profile, context, effectiveInboxStore) {
            connection.pluginCapabilities.value.reports(NotifierPluginCapabilities.CAPABILITY_CRON_PUSH_OUTCOMES)
        }
    }
    val scope = rememberCoroutineScope()
    val pinKeys by CronPins.keys.collectAsStateWithLifecycle()
    val bottomChrome = LocalShellBottomChrome.current

    var openJob by remember { mutableStateOf<CronJob?>(null) }
    var deleteTarget by remember { mutableStateOf<CronJob?>(null) }
    var editor by remember { mutableStateOf<EditorTarget?>(null) }
    var blueprintsOpen by remember { mutableStateOf(false) }

    LaunchedEffect(controller) { controller.load() }
    LaunchedEffect(controller.jobs) {
        onActiveCountChanged?.invoke(controller.jobs.count { it.isActive })
    }
    LaunchedEffect(createTrigger) {
        if (createTrigger > 0 && api != null) editor = EditorTarget.Create
    }
    LaunchedEffect(blueprintTrigger) {
        if (blueprintTrigger > 0 && api != null) blueprintsOpen = true
    }
    LaunchedEffect(refreshTrigger) {
        if (refreshTrigger > 0) controller.load()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        controller.error?.let { err ->
            SettingsNoticeBanner(
                message = err,
                isError = true,
                modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                trailing = {
                    TextButton(onClick = { scope.launch { controller.load() } }) {
                        Text(tr("Try Again"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        }
        when {
            !controller.loaded && controller.loading -> {
                Box(Modifier.fillMaxWidth().height(140.dp), Alignment.Center) {
                    CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                }
            }
            controller.loaded && controller.jobs.isEmpty() -> {
                EmptyScheduledJobs(
                    enabled = api != null,
                    onCreate = { editor = EditorTarget.Create },
                    onBlueprint = { blueprintsOpen = true },
                )
            }
            else -> {
                val (pinned, others) = CronPinLogic.split(controller.jobs, pinKeys, profile)
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = ConduitSpacing.ScreenHorizontal,
                        end = ConduitSpacing.ScreenHorizontal,
                        top = 8.dp,
                        bottom = if (bottomChrome > 0.dp) bottomChrome + 24.dp else 28.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "create_buttons") {
                        CreateButtons(
                            enabled = api != null,
                            onCreate = { editor = EditorTarget.Create },
                            onBlueprint = { blueprintsOpen = true },
                        )
                    }
                    if (pinned.isNotEmpty()) {
                        item(key = "header_pinned") {
                            ConduitSectionHeader(
                                title = tr("Pinned"),
                                count = pinned.size,
                                horizontalPadding = 2.dp,
                            )
                        }
                        item(key = "cards_pinned") {
                            JobCards(
                                jobs = pinned,
                                pinnedIds = pinned.mapTo(HashSet()) { it.id },
                                busy = controller.actingId != null,
                                onOpen = { openJob = it },
                                onTogglePin = { job -> CronPins.toggle(context, profile, job.id) },
                                onRunNow = { job ->
                                    scope.launch { controller.perform(CronJobAction.TRIGGER, job) }
                                },
                                onToggle = { job, on ->
                                    scope.launch {
                                        controller.perform(if (on) CronJobAction.RESUME else CronJobAction.PAUSE, job)
                                    }
                                },
                            )
                        }
                    }
                    if (others.isNotEmpty()) {
                        if (pinned.isNotEmpty()) {
                            item(key = "header_jobs") {
                                ConduitSectionHeader(
                                    title = tr("Jobs"),
                                    count = others.size,
                                    horizontalPadding = 2.dp,
                                )
                            }
                        }
                        item(key = "cards_others") {
                            JobCards(
                                jobs = others,
                                pinnedIds = emptySet(),
                                busy = controller.actingId != null,
                                onOpen = { openJob = it },
                                onTogglePin = { job -> CronPins.toggle(context, profile, job.id) },
                                onRunNow = { job ->
                                    scope.launch { controller.perform(CronJobAction.TRIGGER, job) }
                                },
                                onToggle = { job, on ->
                                    scope.launch {
                                        controller.perform(if (on) CronJobAction.RESUME else CronJobAction.PAUSE, job)
                                    }
                                },
                            )
                        }
                    }
                    item(key = "footer") {
                        Text(
                            text = tr("Each run is saved as its own conversation. Chats lists them under the Scheduled filter. Ask Hermes to add or change a schedule."),
                            color = ConduitColors.TextSecondary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp, start = 2.dp, end = 2.dp),
                        )
                    }
                }
            }
        }
    }

    openJob?.let { shown ->
        val job = controller.jobs.firstOrNull { it.id == shown.id } ?: shown
        JobDetailSheet(
            controller = controller,
            job = job,
            onEdit = { openJob = null; editor = EditorTarget.Edit(job) },
            onDelete = { deleteTarget = job },
            onDismiss = { openJob = null },
        )
    }
    deleteTarget?.let { job ->
        ConfirmationDialog(
            title = tr("Delete scheduled job?"),
            message = trf("This removes %s from Hermes, so it won't run again. Chats from its past runs are kept.", job.displayName),
            confirmLabel = tr("Delete"),
            isDestructive = true,
            onConfirm = {
                deleteTarget = null
                scope.launch { if (controller.delete(job)) openJob = null }
            },
            onDismiss = { deleteTarget = null },
        )
    }
    editor?.let { target ->
        JobEditorSheet(
            controller = controller,
            target = target,
            connection = connection,
            onDismiss = { editor = null },
        )
    }
    if (blueprintsOpen) {
        CronBlueprintSheet(
            controller = controller,
            onCreated = { created -> if (created != null) openJob = created },
            onDismiss = { blueprintsOpen = false },
        )
    }
}

private sealed interface EditorTarget {
    object Create : EditorTarget
    data class Edit(val job: CronJob) : EditorTarget
}

private fun nextRunLine(job: CronJob): String {
    if (!job.isActive) return job.statusLabel
    val raw = job.nextRunAt?.takeIf { it.isNotEmpty() } ?: return job.statusLabel
    val date = CronScheduleText.parseDate(raw) ?: return trf("Next run %s", raw)
    return trf("Next run %s", CronScheduleText.runTimeText(date))
}

/**
 * A Settings card backed by [ConduitSettingsCard], shared with [CronBlueprintSheet] and
 * [CronAdvancedCard].
 */
@Composable
internal fun ScheduledSection(
    title: String,
    icon: ImageVector,
    tint: Color,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = tr(title),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(8.dp))
        ConduitSettingsCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = ConduitRadius.SettingsCard,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun MetricLine(label: String, value: String, valueColor: Color = ConduitColors.TextPrimary) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr(label), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(16.dp))
        Text(
            text = value,
            color = valueColor,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateButtons(enabled: Boolean, onCreate: () -> Unit, onBlueprint: () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ConduitAccentButton(
            label = tr("New job"),
            icon = Icons.Rounded.Add,
            style = AccentButtonStyle.PRIMARY,
            enabled = enabled,
            onClick = onCreate,
        )
        ConduitAccentButton(
            label = tr("From a blueprint"),
            icon = Icons.Rounded.AutoAwesome,
            style = AccentButtonStyle.TONAL,
            enabled = enabled,
            onClick = onBlueprint,
        )
    }
}

@Composable
private fun EmptyScheduledJobs(enabled: Boolean, onCreate: () -> Unit, onBlueprint: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ConduitEmptyState(
            icon = Icons.Rounded.Schedule,
            title = tr("No Scheduled Jobs"),
            description = tr("Scheduled jobs from Hermes appear here."),
            actionLabel = if (enabled) tr("New job") else null,
            actionIcon = Icons.Rounded.Add,
            onAction = if (enabled) onCreate else null,
        )
        if (enabled) {
            ConduitAccentButton(
                label = tr("From a blueprint"),
                icon = Icons.Rounded.AutoAwesome,
                style = AccentButtonStyle.TONAL,
                onClick = onBlueprint,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun JobCards(
    jobs: List<CronJob>,
    pinnedIds: Set<String>,
    busy: Boolean,
    onOpen: (CronJob) -> Unit,
    onTogglePin: (CronJob) -> Unit,
    onRunNow: (CronJob) -> Unit,
    onToggle: (CronJob, Boolean) -> Unit,
) {
    ConduitSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = ConduitRadius.SettingsCard,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            jobs.forEachIndexed { index, job ->
                if (index > 0) {
                    ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                }
                JobRow(
                    job = job,
                    pinned = job.id in pinnedIds,
                    busy = busy,
                    onOpen = { onOpen(job) },
                    onTogglePin = { onTogglePin(job) },
                    onRunNow = { onRunNow(job) },
                    onToggle = { on -> onToggle(job, on) },
                )
            }
        }
    }
}

@Composable
private fun JobRow(
    job: CronJob,
    pinned: Boolean,
    busy: Boolean,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit,
    onRunNow: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (pinned) {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = tr("Pinned"),
                        tint = ConduitColors.Accent,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = job.displayName,
                    color = ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (job.isFinished || !job.enabled) {
                    SettingsStatusPill(
                        label = job.statusLabel,
                        color = if (job.isFinished) ConduitColors.TextSecondary else ConduitColors.Attention,
                    )
                }
            }
            Text(
                text = CronScheduleText.describe(job) ?: tr("No schedule"),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val nextColor = if (job.isActive) ConduitColors.Scheduled else ConduitColors.TextTertiary
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Schedule,
                    contentDescription = null,
                    tint = nextColor,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = nextRunLine(job),
                    color = nextColor,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            job.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = ConduitColors.Destructive,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!job.isFinished) {
            Switch(
                checked = job.enabled,
                enabled = !busy,
                onCheckedChange = {
                    Haptics.tap(view)
                    onToggle(it)
                },
                colors = accentSwitchColors(),
            )
        }
        JobRowMenu(
            pinned = pinned,
            enabled = !busy,
            onTogglePin = onTogglePin,
            onRunNow = onRunNow,
        )
    }
}

@Composable
private fun JobRowMenu(
    pinned: Boolean,
    enabled: Boolean,
    onTogglePin: () -> Unit,
    onRunNow: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button) { open = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.MoreHoriz,
                contentDescription = tr("More"),
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
        ConduitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(tr("Run now"), color = ConduitColors.TextPrimary) },
                enabled = enabled,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = ConduitColors.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = {
                    open = false
                    onRunNow()
                },
            )
            DropdownMenuItem(
                text = { Text(if (pinned) tr("Unpin") else tr("Pin"), color = ConduitColors.TextPrimary) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = null,
                        tint = ConduitColors.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = {
                    open = false
                    onTogglePin()
                },
            )
        }
    }
}

/** Sheet title bar shared with [CronBlueprintSheet] and [CronAdvancedCard]. */
@Composable
internal fun SheetHeader(title: String, onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp),
    ) {
        Text(
            text = tr(title),
            color = ConduitColors.TextPrimary,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 52.dp),
        )
        ConduitCircleButton(
            icon = Icons.Rounded.Close,
            contentDescription = trf("Close %s", title),
            onClick = onClose,
            size = 40.dp,
            iconSize = 18.dp,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

@Composable
internal fun SectionFootnote(text: String) {
    Text(text, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
}

private fun runTime(raw: String?): String {
    if (raw.isNullOrEmpty()) return "—"
    val date = CronScheduleText.parseDate(raw) ?: return raw
    return CronScheduleText.absoluteDateText(date)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JobDetailSheet(
    controller: ScheduledController,
    job: CronJob,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(job.id) { controller.loadRuns(job) }
    val acting = controller.actingId != null
    val working = controller.actingId == job.id

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            SheetHeader(tr("Scheduled job"), onClose = onDismiss)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ScheduledSection(job.displayName, Icons.Rounded.Schedule, ConduitColors.Accent) {
                    MetricLine(tr("Status"), job.statusLabel)
                    MetricLine(tr("Schedule"), CronScheduleText.describe(job) ?: "—")
                    MetricLine(tr("Next run"), if (job.isFinished) "—" else runTime(job.nextRunAt))
                    MetricLine(tr("Last run"), runTime(job.lastRunAt))
                    MetricLine(tr("Delivery"), CronDeliveryTarget.titleForDeliver(job.deliver))
                    job.model?.takeIf { it.isNotBlank() }?.let { model ->
                        val provider = job.provider?.takeIf { it.isNotBlank() }
                        MetricLine(tr("Model"), listOfNotNull(model, provider).joinToString(" · "))
                    }
                }
                job.lastError?.takeIf { it.isNotBlank() }?.let {
                    SettingsNoticeBanner(message = it, isError = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!job.isFinished) {
                        ConduitAccentButton(
                            label = if (job.enabled) tr("Pause") else tr("Resume"),
                            icon = if (job.enabled) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            style = AccentButtonStyle.TONAL,
                            enabled = !acting,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    controller.perform(
                                        if (job.enabled) CronJobAction.PAUSE else CronJobAction.RESUME,
                                        job,
                                    )
                                }
                            },
                        )
                    }
                    ConduitAccentButton(
                        label = if (working) tr("Working…") else tr("Run now"),
                        icon = Icons.Rounded.PlayArrow,
                        style = AccentButtonStyle.PRIMARY,
                        enabled = !acting,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                if (controller.perform(CronJobAction.TRIGGER, job)) controller.loadRuns(job)
                            }
                        },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ConduitAccentButton(
                        label = tr("Edit job"),
                        icon = Icons.Rounded.Edit,
                        style = AccentButtonStyle.TONAL,
                        modifier = Modifier.weight(1f),
                        onClick = onEdit,
                    )
                    ConduitAccentButton(
                        label = tr("Delete job"),
                        icon = Icons.Rounded.DeleteOutline,
                        style = AccentButtonStyle.DESTRUCTIVE,
                        enabled = !acting,
                        modifier = Modifier.weight(1f),
                        onClick = onDelete,
                    )
                }
                job.prompt?.takeIf { it.isNotBlank() }?.let { prompt ->
                    ScheduledSection(tr("Prompt"), Icons.Rounded.FormatQuote, ConduitColors.Aura) {
                        SelectionContainer {
                            Text(
                                text = prompt,
                                color = ConduitColors.TextPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
                ScheduledSection(tr("Run history"), Icons.Rounded.History, ConduitColors.Aura) {
                    when {
                        controller.runsFailure != null && !controller.runsLoaded -> {
                            SectionFootnote(controller.runsFailure.orEmpty())
                            TextButton(onClick = { scope.launch { controller.loadRuns(job) } }) {
                                Text(tr("Try Again"), color = ConduitColors.Accent)
                            }
                        }
                        !controller.runsLoaded -> {
                            CircularProgressIndicator(
                                color = ConduitColors.TextSecondary,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        controller.runs.isEmpty() -> SectionFootnote(tr("This job has not run yet."))
                        else -> controller.runs.forEachIndexed { idx, run ->
                            if (idx > 0) ConduitHairlineDivider(insetStart = 0.dp, insetEnd = 0.dp)
                            // Read as one item, so the outcome is heard with its run.
                            Column(
                                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = run.displayName,
                                            color = ConduitColors.TextPrimary,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = run.model ?: "Hermes",
                                            color = ConduitColors.TextSecondary,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = run.timeLabel(),
                                        color = ConduitColors.TextTertiary,
                                        style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                                        maxLines = 1,
                                    )
                                }
                                run.pushOutcome?.let { PushOutcomeLine(it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The notification's outcome as an icon and words; the words wrap rather than cut off. */
@Composable
private fun PushOutcomeLine(outcome: CronPushOutcome) {
    // A failure is amber on the icon only: amber words are too faint on the light canvas.
    val failed = outcome.kind == CronPushOutcome.Kind.FAILED
    val icon = when (outcome.kind) {
        CronPushOutcome.Kind.DELIVERED -> Icons.Rounded.NotificationsNone
        CronPushOutcome.Kind.MUTED -> Icons.Rounded.NotificationsOff
        CronPushOutcome.Kind.FAILED -> Icons.Rounded.WarningAmber
        CronPushOutcome.Kind.UNCERTAIN -> Icons.AutoMirrored.Rounded.HelpOutline
        CronPushOutcome.Kind.PENDING -> Icons.Rounded.MoreHoriz
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (failed) ConduitColors.Attention else ConduitColors.TextSecondary,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = outcome.label,
            color = if (failed) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

private val DAY_LABELS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
private val ONCE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JobEditorSheet(
    controller: ScheduledController,
    target: EditorTarget,
    connection: ConduitConnection,
    onDismiss: () -> Unit,
) {
    val edited = (target as? EditorTarget.Edit)?.job
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(edited?.let(CronJobDraft::from) ?: CronJobDraft()) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var onceText by remember {
        mutableStateOf(ONCE_FORMAT.format(draft.schedule.runAt.atZone(draft.schedule.zone)))
    }
    var hourText by remember { mutableStateOf(draft.schedule.hour.toString()) }
    var minuteText by remember { mutableStateOf(draft.schedule.minute.toString().padStart(2, '0')) }
    var deliveryOpen by remember { mutableStateOf(false) }
    var supportsAdvancedRun by remember { mutableStateOf(false) }
    var installedSkills by remember { mutableStateOf<List<String>?>(null) }
    var skillsFailed by remember { mutableStateOf(false) }

    val loadSkills: () -> Unit = {
        scope.launch {
            try {
                installedSkills = connection.skills().map { it.name }
                skillsFailed = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                skillsFailed = true
            }
        }
    }

    LaunchedEffect(controller) {
        controller.loadTargets()
        supportsAdvancedRun = controller.supportsAdvancedRun()
        loadSkills()
    }
    LaunchedEffect(controller) { controller.observeInboxAvailability() }

    fun setSchedule(change: (CronScheduleDraft) -> CronScheduleDraft) {
        draft = draft.copy(schedule = change(draft.schedule))
    }

    val schedule = draft.schedule
    val preview = schedule.scheduleString?.let {
        schedule.previewSchedule?.let { p -> CronScheduleText.describe(p) } ?: it
    } ?: if (schedule.mode == CronScheduleDraft.Mode.TIME) tr("Pick at least one day.") else tr("Not a schedule yet.")
    val canCreate = draft.canSave && !saving

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            SheetHeader(
                title = if (edited == null) tr("New scheduled job") else tr("Edit scheduled job"),
                onClose = { if (!saving) onDismiss() },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                failure?.let {
                    SettingsNoticeBanner(message = it, isError = true)
                }
                ScheduledSection(tr("Name"), Icons.Rounded.TextFields, ConduitColors.Accent) {
                    OutlinedTextField(
                        value = draft.name,
                        onValueChange = { draft = draft.copy(name = it) },
                        placeholder = { Text(tr("Name, like Morning brief")) },
                        singleLine = true,
                        enabled = !saving,
                        colors = editorFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                ScheduledSection(tr("Prompt"), Icons.Rounded.ChatBubbleOutline, ConduitColors.Aura) {
                    OutlinedTextField(
                        value = draft.prompt,
                        onValueChange = { draft = draft.copy(prompt = it) },
                        placeholder = { Text(tr("What Hermes should do each time")) },
                        minLines = 3,
                        maxLines = 10,
                        enabled = !saving,
                        colors = editorFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                ScheduledSection(tr("Schedule"), Icons.Rounded.CalendarMonth, ConduitColors.Attention) {
                    SettingsSegmentedBar(
                        options = listOf(
                            CronScheduleDraft.Mode.TIME,
                            CronScheduleDraft.Mode.INTERVAL,
                            CronScheduleDraft.Mode.ONCE,
                            CronScheduleDraft.Mode.CUSTOM,
                        ),
                        selectedOption = schedule.mode,
                        labelOf = { mode ->
                            when (mode) {
                                CronScheduleDraft.Mode.TIME -> tr("At a time")
                                CronScheduleDraft.Mode.INTERVAL -> tr("Every…")
                                CronScheduleDraft.Mode.ONCE -> tr("Once")
                                CronScheduleDraft.Mode.CUSTOM -> tr("Custom")
                            }
                        },
                        onSelect = { mode -> if (!saving) setSchedule { it.copy(mode = mode) } },
                    )
                    when (schedule.mode) {
                        CronScheduleDraft.Mode.TIME -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = hourText,
                                    onValueChange = { v ->
                                        hourText = v.filter(Char::isDigit).take(2)
                                        hourText.toIntOrNull()?.takeIf { it in 0..23 }?.let { h ->
                                            setSchedule { it.copy(hour = h) }
                                        }
                                    },
                                    label = { Text(tr("Hour")) },
                                    singleLine = true,
                                    enabled = !saving,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    colors = editorFieldColors(),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = minuteText,
                                    onValueChange = { v ->
                                        minuteText = v.filter(Char::isDigit).take(2)
                                        minuteText.toIntOrNull()?.takeIf { it in 0..59 }?.let { m ->
                                            setSchedule { it.copy(minute = m) }
                                        }
                                    },
                                    label = { Text(tr("Minute")) },
                                    singleLine = true,
                                    enabled = !saving,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    colors = editorFieldColors(),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(
                                    "Every day" to CronScheduleDraft.EVERY_DAY,
                                    "Weekdays" to CronScheduleDraft.WEEKDAYS,
                                    "Weekends" to CronScheduleDraft.WEEKENDS,
                                ).forEach { (label, days) ->
                                    TextButton(
                                        enabled = !saving,
                                        onClick = { setSchedule { it.copy(days = days) } },
                                    ) { Text(tr(label), style = MaterialTheme.typography.labelMedium, color = ConduitColors.Accent) }
                                }
                            }
                            WeekdayCircles(
                                days = schedule.days,
                                enabled = !saving,
                                onToggle = { day ->
                                    setSchedule { it.copy(days = if (day in it.days) it.days - day else it.days + day) }
                                },
                            )
                        }
                        CronScheduleDraft.Mode.INTERVAL -> {
                            OutlinedTextField(
                                value = schedule.intervalValue.toString(),
                                onValueChange = { v ->
                                    CronScheduleDraft.typedInterval(v)?.let { n -> setSchedule { it.copy(intervalValue = n) } }
                                },
                                label = { Text(tr("Every…")) },
                                singleLine = true,
                                enabled = !saving,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            SettingsSegmentedBar(
                                options = listOf(
                                    CronScheduleDraft.IntervalUnit.MINUTES,
                                    CronScheduleDraft.IntervalUnit.HOURS,
                                    CronScheduleDraft.IntervalUnit.DAYS,
                                ),
                                selectedOption = schedule.intervalUnit,
                                labelOf = { unit ->
                                    when (unit) {
                                        CronScheduleDraft.IntervalUnit.MINUTES -> tr("Minutes")
                                        CronScheduleDraft.IntervalUnit.HOURS -> tr("Hours")
                                        CronScheduleDraft.IntervalUnit.DAYS -> tr("Days")
                                    }
                                },
                                onSelect = { unit -> if (!saving) setSchedule { it.copy(intervalUnit = unit) } },
                            )
                        }
                        CronScheduleDraft.Mode.ONCE -> OutlinedTextField(
                            value = onceText,
                            onValueChange = { text ->
                                onceText = text
                                try {
                                    val at = LocalDateTime.parse(text.trim(), ONCE_FORMAT).atZone(schedule.zone).toInstant()
                                    setSchedule { it.copy(runAt = at) }
                                } catch (e: DateTimeParseException) {
                                    // Kept as typed until it reads as a date and time.
                                }
                            },
                            label = { Text(tr("Runs at")) },
                            placeholder = { Text("2026-12-31 09:00") },
                            singleLine = true,
                            enabled = !saving,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CronScheduleDraft.Mode.CUSTOM -> OutlinedTextField(
                            value = schedule.custom,
                            onValueChange = { v -> setSchedule { it.copy(custom = v) } },
                            placeholder = { Text(tr("0 9 * * 1 or every monday 9am"), fontFamily = FontFamily.Monospace) },
                            textStyle = androidx.compose.ui.text.TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 15.sp,
                                color = ConduitColors.TextPrimary,
                            ),
                            singleLine = true,
                            enabled = !saving,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = preview,
                            color = if (schedule.scheduleString == null) ConduitColors.Destructive else ConduitColors.Scheduled,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (schedule.mode == CronScheduleDraft.Mode.CUSTOM) {
                            SectionFootnote(tr("A cron expression, or a phrase Hermes reads, like every 2h or weekdays at 9am."))
                        }
                    }
                }
                ScheduledSection(tr("Delivery"), Icons.AutoMirrored.Rounded.Send, ConduitColors.Success) {
                    val choices = CronDeliveryTarget.choices(controller.targets, draft.deliver, runsAgent = draft.runsAgent)
                    val current = choices.firstOrNull { it.id == draft.deliver }
                    DeliveryPicker(
                        choices = choices,
                        current = draft.deliver,
                        enabled = !saving,
                        open = deliveryOpen,
                        onOpenChange = { deliveryOpen = it },
                        onSelect = { draft = draft.copy(deliver = it) },
                    )
                    if (current != null && !current.homeTargetSet) {
                        SectionFootnote(tr("This platform has no home channel yet. Set one in Hermes, or the run is only saved."))
                    } else {
                        SectionFootnote(tr("Each run is also saved as its own conversation."))
                    }
                }
                CronAdvancedCard(
                    draft = draft,
                    enabled = !saving,
                    supportsAdvancedRun = supportsAdvancedRun,
                    installedSkills = installedSkills,
                    skillsFailed = skillsFailed,
                    onChange = { draft = it },
                    onLoadSkills = loadSkills,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConduitAccentButton(
                        label = tr("Cancel"),
                        style = AccentButtonStyle.TONAL,
                        enabled = !saving,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    if (saving) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                color = ConduitColors.Accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        ConduitAccentButton(
                            label = if (edited == null) tr("Create") else tr("Save"),
                            style = AccentButtonStyle.PRIMARY,
                            enabled = canCreate,
                            onClick = {
                                saving = true
                                failure = null
                                scope.launch {
                                    try {
                                        if (edited == null) controller.create(draft) else controller.update(edited, draft)
                                        onDismiss()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        failure = dashboardErrorMessage(e)
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WeekdayCircles(days: Set<Int>, enabled: Boolean, onToggle: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DAY_LABELS.forEachIndexed { index, label ->
            val on = index in days
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(CircleShape)
                    .background(if (on) ConduitColors.Accent else ConduitColors.CardFill)
                    .border(
                        width = 0.5.dp,
                        color = if (on) ConduitColors.Accent else ConduitColors.CardStroke,
                        shape = CircleShape,
                    )
                    .clickable(enabled = enabled) { onToggle(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label.take(1),
                    color = if (on) ConduitColors.OnAccent else ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun DeliveryPicker(
    choices: List<CronDeliveryTarget>,
    current: String,
    enabled: Boolean,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
) {
    val selected = choices.firstOrNull { it.id == current }
    val shape = RoundedCornerShape(14.dp)
    Box {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(ConduitColors.CardFill)
                .border(0.5.dp, ConduitColors.CardStroke, shape)
                .clickable(enabled = enabled && choices.isNotEmpty()) { onOpenChange(true) }
                .padding(horizontal = 12.dp, vertical = 12.dp),
        ) {
            Text(tr("Deliver to"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.width(12.dp))
            Text(
                text = CronDeliveryTarget.title(current, selected?.name),
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        ConduitDropdownMenu(expanded = open, onDismissRequest = { onOpenChange(false) }) {
            choices.forEach { target ->
                DropdownMenuItem(
                    text = { Text(CronDeliveryTarget.title(target.id, target.name), color = ConduitColors.TextPrimary) },
                    onClick = {
                        onOpenChange(false)
                        onSelect(target.id)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun editorFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
    focusedTextColor = ConduitColors.TextPrimary,
    unfocusedTextColor = ConduitColors.TextPrimary,
    disabledTextColor = ConduitColors.TextSecondary,
    focusedIndicatorColor = ConduitColors.Accent,
    unfocusedIndicatorColor = ConduitColors.overlay(0.18f),
    disabledIndicatorColor = ConduitColors.overlay(0.10f),
    focusedPlaceholderColor = ConduitColors.TextSecondary,
    unfocusedPlaceholderColor = ConduitColors.TextSecondary,
    focusedLabelColor = ConduitColors.TextSecondary,
    unfocusedLabelColor = ConduitColors.TextSecondary,
    cursorColor = ConduitColors.Accent,
)
