package app.conduit.android.ui.work

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.BotWorkModelSpec
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkSettings
import app.conduit.android.data.HelperModelSlot
import app.conduit.android.data.ProviderInfo
import app.conduit.android.data.ReasoningLevel
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.tabularNumbers
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * UI state for Edit Bot > Work (iOS `BotWorkSettingsView`, `BotWorkSettingsView.swift`).
 *
 * Exposes pure section-visibility properties so both Compose UI and unit tests share one
 * source of truth for which sections and controls are shown.
 */
data class BotWorkSettingsUiState(
    val settings: BotWorkSettings? = null,
    val isLoading: Boolean = true,
    val loadFailed: Boolean = false,
    val isSaving: Boolean = false,
    val saveFailed: Boolean = false,
    val watchSlot: HelperModelSlot? = null,
) {
    /** Red error banner text shown when the most recent save failed (iOS `BotWorkSettingsView`). */
    val saveErrorMessage: String?
        get() = if (saveFailed) tr("Couldn’t save that change. Try again.") else null

    /** Controls inside the Work section below Coordinate Work (policy, quick steps, max running). */
    val showWorkDetails: Boolean get() = settings?.isOn == true

    /** "Steps in One Turn" is shown only when policy is Quick Things Here and >1 choice exists. */
    val showQuickSteps: Boolean
        get() = settings != null &&
            settings.isOn &&
            settings.policy == BotWorkPolicy.LOOKUPS &&
            settings.quickSteps != null &&
            settings.effectiveQuickStepsChoices.size > 1

    /** Coordination section is shown when work is on and the plugin supports coordination. */
    val showCoordinationSection: Boolean
        get() = settings != null && settings.isOn && settings.coordination != null

    /** Safety note under Between Workstreams when coordination is not Off. */
    val showCoordinationSafetyNote: Boolean
        get() = showCoordinationSection && settings?.coordination != BotWorkSettings.Coordination.OFF

    /** Workstream Model section is shown whenever Coordinate Work is on. */
    val showWorkstreamModelSection: Boolean get() = settings?.isOn == true

    /** Safety section is shown whenever Coordinate Work is on. */
    val showSafetySection: Boolean get() = settings?.isOn == true
}

/**
 * Pure-Kotlin state holder for Edit Bot > Work (iOS `BotWorkSettingsView`).
 *
 * - Retries initial load up to [LOAD_ATTEMPTS] times (0s, 1s, 2s delays).
 * - Re-loads on reconnect whenever settings have not loaded yet, and refreshes the optional
 *   `conduit_work_watch` helper slot with latest-wins fencing.
 * - Saves each control change immediately using `newSettings.change(from = oldSettings)` with
 *   optimistic update, rollback + red error line on failure, and an [BotWorkSettingsUiState.isSaving]
 *   lock preventing concurrent writes.
 */
class BotWorkSettingsController(
    private val scope: CoroutineScope,
    private val fetchSettings: suspend () -> BotWorkSettings,
    private val saveSettings: suspend (JsonObject) -> BotWorkSettings,
    private val isConnected: StateFlow<Boolean> = MutableStateFlow(true),
    private val fetchWatchSlot: (suspend () -> HelperModelSlot?)? = null,
    initialWatchSlot: HelperModelSlot? = null,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val _state = MutableStateFlow(
        BotWorkSettingsUiState(
            settings = null,
            isLoading = true,
            loadFailed = false,
            isSaving = false,
            saveFailed = false,
            watchSlot = initialWatchSlot,
        ),
    )
    val state: StateFlow<BotWorkSettingsUiState> = _state.asStateFlow()

    private var observeJob: Job? = null
    private var retryJob: Job? = null
    private var watchJob: Job? = null
    private var watchReadGeneration = 0

    /**
     * Begins observing [isConnected]: triggers initial load + watch-slot read and re-loads on
     * reconnect whenever [BotWorkSettingsUiState.settings] is still null. Idempotent.
     */
    fun start() {
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            var loadJob: Job? = null
            var watchSlotJob: Job? = null
            isConnected.collect {
                if (_state.value.settings == null) {
                    loadJob?.cancel()
                    loadJob = launch { loadInternal() }
                }
                if (fetchWatchSlot != null) {
                    watchSlotJob?.cancel()
                    watchSlotJob = launch { readWatchSlotInternal() }
                }
            }
        }
    }

    /** Stops observing [isConnected] and cancels any in-flight reads. */
    fun stop() {
        observeJob?.cancel()
        observeJob = null
        retryJob?.cancel()
        retryJob = null
        watchJob?.cancel()
        watchJob = null
    }

    /** Retries loading settings after a load failure (e.g. "Try Again" button). */
    fun retryLoad() {
        retryJob?.cancel()
        retryJob = scope.launch { loadInternal() }
    }

    /** Re-reads the `conduit_work_watch` helper slot (e.g. when returning from Helper models). */
    fun refreshWatchSlot() {
        if (fetchWatchSlot == null) return
        watchJob?.cancel()
        watchJob = scope.launch { readWatchSlotInternal() }
    }

    /** Coordinate Work toggle (`off` <-> `lookups`, preserving existing non-off policy). */
    fun setCoordinateWorkEnabled(enabled: Boolean) {
        applyChange { it.withCoordinateWorkEnabled(enabled) }
    }

    /** What It Does Itself picker (`lookups`, optional `open`, `strict`). */
    fun setPolicy(policy: BotWorkPolicy) {
        applyChange { it.copy(policy = policy) }
    }

    /** Steps in One Turn picker (`quick_steps`). */
    fun setQuickSteps(steps: Int) {
        applyChange { it.copy(quickSteps = steps) }
    }

    /** Running at Once stepper (`1..maxRunningLimit`). */
    fun setMaxRunning(count: Int) {
        applyChange { it.copy(maxRunning = count.coerceIn(1, it.maxRunningLimit)) }
    }

    /** Between Workstreams coordination mode (`ask`, `auto`, `off`). */
    fun setCoordination(coordination: BotWorkSettings.Coordination) {
        applyChange { it.copy(coordination = coordination) }
    }

    /**
     * Workstream Model pick (`""` for Same as Bot Chat, else provider + model).
     * Preserves any reasoning effort already chosen (iOS `BotWorkSettingsView.modelBinding`).
     */
    fun setWorkstreamModel(provider: String, model: String) {
        applyChange { old ->
            val effort = old.workstreamModel?.reasoningEffort.orEmpty()
            val cleanModel = model.trim()
            val picked = if (cleanModel.isEmpty() && effort.isEmpty()) {
                null
            } else {
                BotWorkModelSpec(
                    model = cleanModel,
                    provider = if (cleanModel.isEmpty()) "" else provider.trim(),
                    reasoningEffort = effort,
                )
            }
            old.copy(workstreamModel = picked)
        }
    }

    /**
     * Workstream Model reasoning effort (`null` or empty for model default).
     * Standalone reasoning effort on "Same as Bot Chat" is preserved with empty model/provider
     * (iOS `BotWorkSettingsView.effortBinding`).
     */
    fun setWorkstreamReasoningEffort(effort: String?) {
        applyChange { old ->
            val cleanEffort = effort?.trim().orEmpty()
            val current = old.workstreamModel ?: BotWorkModelSpec(model = "")
            val updated = current.copy(reasoningEffort = cleanEffort)
            val nextModel = if (updated.followsBotChat && updated.reasoningEffort.isEmpty()) null else updated
            old.copy(workstreamModel = nextModel)
        }
    }

    /** After a Restart policy (`continue`, `ask`). */
    fun setAfterRestart(afterRestart: BotWorkSettings.AfterRestart) {
        applyChange { it.copy(afterRestart = afterRestart) }
    }

    /** Approvals in Workstreams (`chats`, `ask`, `off`). */
    fun setApprovals(approvals: BotWorkSettings.Approvals) {
        applyChange { it.copy(approvals = approvals) }
    }

    /**
     * Runs up to [LOAD_ATTEMPTS] attempts with delays `0ms`, `1000ms`, `2000ms` (matching iOS
     * `BotWorkSettingsView.load`).
     */
    suspend fun loadInternal() {
        _state.update { it.copy(loadFailed = false, isLoading = it.settings == null) }
        for (attempt in 0 until LOAD_ATTEMPTS) {
            if (attempt > 0) {
                delayFn(attempt * RETRY_STEP_MS)
            }
            val loaded = try {
                fetchSettings()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (loaded != null) {
                _state.update { it.copy(settings = loaded, isLoading = false, loadFailed = false) }
                return
            }
        }
        _state.update { current ->
            if (current.settings == null) {
                current.copy(isLoading = false, loadFailed = true)
            } else {
                current.copy(isLoading = false)
            }
        }
    }

    private suspend fun readWatchSlotInternal() {
        val reader = fetchWatchSlot ?: return
        val generation = ++watchReadGeneration
        for (attempt in 0 until LOAD_ATTEMPTS) {
            if (attempt > 0) {
                delayFn(attempt * RETRY_STEP_MS)
            }
            val loaded = try {
                reader()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (generation != watchReadGeneration) return
            if (loaded != null) {
                _state.update { it.copy(watchSlot = loaded) }
                return
            }
        }
    }

    private fun applyChange(transform: (BotWorkSettings) -> BotWorkSettings) {
        val snapshot = _state.value
        val old = snapshot.settings ?: return
        if (snapshot.isSaving) return
        val next = transform(old)
        if (next == old) return
        val diff = next.change(from = old)
        if (diff.isEmpty()) return

        _state.update { it.copy(settings = next, isSaving = true) }
        scope.launch {
            try {
                val saved = saveSettings(diff)
                _state.update { it.copy(settings = saved, isSaving = false, saveFailed = false) }
            } catch (e: CancellationException) {
                _state.update { it.copy(settings = old, isSaving = false) }
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(settings = old, isSaving = false, saveFailed = true) }
            }
        }
    }

    companion object {
        /** Helper model slot ID for workstream coordination watch (iOS `HelperModelSlot.workWatch`). */
        const val WORK_WATCH_TASK: String = "conduit_work_watch"

        /** Number of read attempts before showing a load error (0s, 1s, 2s delays). */
        const val LOAD_ATTEMPTS: Int = 3

        /** Delay step per retry attempt in milliseconds (attempt * 1000ms). */
        const val RETRY_STEP_MS: Long = 1_000L

        /** Policy picker title for each [BotWorkPolicy] (iOS `BotWorkSettingsView.policyChoices`). */
        fun policyTitle(policy: BotWorkPolicy): String = when (policy) {
            BotWorkPolicy.LOOKUPS, BotWorkPolicy.OFF -> tr("Quick Things Here")
            BotWorkPolicy.OPEN -> tr("Everything Here")
            BotWorkPolicy.STRICT -> tr("Only Coordinates")
        }

        /** Coordination picker title for each [BotWorkSettings.Coordination]. */
        fun coordinationTitle(coordination: BotWorkSettings.Coordination): String = when (coordination) {
            BotWorkSettings.Coordination.ASK -> tr("Ask Me First")
            BotWorkSettings.Coordination.AUTO -> tr("Automatic")
            BotWorkSettings.Coordination.OFF -> tr("Off")
        }

        /** After a Restart picker title for each [BotWorkSettings.AfterRestart]. */
        fun afterRestartTitle(afterRestart: BotWorkSettings.AfterRestart): String = when (afterRestart) {
            BotWorkSettings.AfterRestart.CONTINUE -> tr("Continue Safe Work")
            BotWorkSettings.AfterRestart.ASK -> tr("Ask Me First")
        }

        /** Approvals in Workstreams picker title for each [BotWorkSettings.Approvals]. */
        fun approvalsTitle(approvals: BotWorkSettings.Approvals): String = when (approvals) {
            BotWorkSettings.Approvals.CHATS -> tr("Same as Chats")
            BotWorkSettings.Approvals.ASK -> tr("Ask Me First")
            BotWorkSettings.Approvals.OFF -> tr("Don’t Ask")
        }

        /**
         * Display value + optional detail line for [workstreamModel] matching iOS
         * `ModelChooserLinkRow.lines`.
         */
        fun workstreamModelLines(
            workstreamModel: BotWorkModelSpec?,
            providers: List<ProviderInfo>,
        ): Pair<String, String?> {
            val defaultTitle = tr("Same as Bot Chat")
            val reasoning = workstreamModel?.reasoningEffort
                ?.takeIf { it.isNotEmpty() }
                ?.let { ReasoningLevel.displayTitle(it) }
            if (workstreamModel == null || workstreamModel.followsBotChat) {
                return defaultTitle to reasoning
            }
            val matchingByModel = providers.filter { row -> row.models.any { it.id == workstreamModel.model } }
            val row = matchingByModel.rowNamed(workstreamModel.provider)
                ?: providers.rowNamed(workstreamModel.provider)
                ?: matchingByModel.singleOrNull()
            val modelLabel = row?.models?.firstOrNull { it.id == workstreamModel.model }?.label
                ?: workstreamModel.model
            val providerTitle = row?.title ?: workstreamModel.provider.takeIf { it.isNotEmpty() }
            val detail = listOfNotNull(providerTitle, reasoning).joinToString(" · ").ifEmpty { null }
            return modelLabel to detail
        }

        internal fun List<ProviderInfo>.rowNamed(provider: String): ProviderInfo? =
            firstOrNull { it.name == provider } ?: firstOrNull { it.matches(provider) }
    }
}

/**
 * Edit Bot > Work screen (iOS `BotWorkSettingsView`, `BotWorkSettingsView.swift`).
 *
 * Manages how a bot's Bot Chat coordinates its workstreams, coordination between workstreams,
 * default workstream model/reasoning, and restart/approval safety settings.
 */
@Composable
fun BotWorkSettingsScreen(
    botName: String,
    fetchSettings: suspend () -> BotWorkSettings,
    saveSettings: suspend (JsonObject) -> BotWorkSettings,
    isConnected: StateFlow<Boolean>,
    onBack: () -> Unit,
    availableModels: List<ProviderInfo> = emptyList(),
    fetchAvailableModels: (suspend () -> List<ProviderInfo>)? = null,
    fetchWatchSlot: (suspend () -> HelperModelSlot?)? = null,
    initialWatchSlot: HelperModelSlot? = null,
    onOpenWatchModel: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val controller = remember(fetchSettings, saveSettings, isConnected, fetchWatchSlot) {
        BotWorkSettingsController(
            scope = scope,
            fetchSettings = fetchSettings,
            saveSettings = saveSettings,
            isConnected = isConnected,
            fetchWatchSlot = fetchWatchSlot,
            initialWatchSlot = initialWatchSlot,
        )
    }
    LaunchedEffect(controller) {
        controller.start()
    }
    DisposableEffect(controller) {
        onDispose { controller.stop() }
    }

    var loadedModels by remember(availableModels) { mutableStateOf(availableModels) }
    val connected by isConnected.collectAsStateWithLifecycle()
    LaunchedEffect(fetchAvailableModels, connected) {
        if (fetchAvailableModels != null && loadedModels.isEmpty()) {
            val fetched = try {
                fetchAvailableModels()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (fetched.isNotEmpty()) {
                loadedModels = fetched
            }
        }
    }

    BotWorkSettingsScreen(
        botName = botName,
        controller = controller,
        onBack = onBack,
        availableModels = loadedModels,
        hasWatchSlotLoader = fetchWatchSlot != null,
        onOpenWatchModel = onOpenWatchModel,
    )
}

/** Controller-backed overload of [BotWorkSettingsScreen]. */
@Composable
fun BotWorkSettingsScreen(
    botName: String,
    controller: BotWorkSettingsController,
    onBack: () -> Unit,
    availableModels: List<ProviderInfo> = emptyList(),
    hasWatchSlotLoader: Boolean = false,
    onOpenWatchModel: (() -> Unit)? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val view = LocalView.current

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Work (workstreams)", fallback = "Work"),
        onBack = onBack,
    ) {
        val settings = state.settings
        when {
            settings == null && state.loadFailed -> {
                item(key = "work-load-failed") {
                    WorkSettingsSection(
                        title = tr("Work (workstreams)", fallback = "Work"),
                        icon = Icons.Rounded.WarningAmber,
                        iconTint = ConduitColors.Attention,
                    ) {
                        Text(
                            text = tr("Couldn’t load the work settings."),
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConduitColors.TextSecondary,
                        )
                        ConduitAccentButton(
                            label = tr("Try Again"),
                            style = AccentButtonStyle.TONAL,
                            onClick = {
                                Haptics.tap(view)
                                controller.retryLoad()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            settings == null -> {
                item(key = "work-loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 40.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = ConduitColors.Accent,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
            else -> {
                state.saveErrorMessage?.let { errorText ->
                    item(key = "work-save-failed") {
                        Text(
                            text = errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.Destructive,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }

                // --- 1. Work ---
                item(key = "work-section") {
                    val enabled = !state.isSaving
                    WorkSettingsSection(
                        title = tr("Work (workstreams)", fallback = "Work"),
                        icon = Icons.Rounded.AccountTree,
                        iconTint = ConduitColors.Accent,
                        enabled = enabled,
                    ) {
                        if (settings.unavailable != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = tr("Workstreams can’t run on this Hermes."),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = ConduitColors.TextPrimary,
                                )
                                WorkCaption(settings.unavailable)
                            }
                        }

                        WorkToggleRow(
                            title = tr("Coordinate Work"),
                            checked = settings.isOn,
                            enabled = enabled,
                            onCheckedChange = { checked ->
                                Haptics.tap(view)
                                controller.setCoordinateWorkEnabled(checked)
                            },
                        )
                        WorkCaption(
                            if (settings.isOn) {
                                trf(
                                    "%s starts a chat of its own for longer tasks, works on them in the background, and tells you in its Bot Chat when they’re done.",
                                    botName,
                                )
                            } else {
                                trf(
                                    "%s does everything in its Bot Chat itself. Work that’s already running carries on.",
                                    botName,
                                )
                            },
                        )

                        if (state.showWorkDetails) {
                            val policyChoices = settings.availablePolicyChoices.map { policy ->
                                policy to BotWorkSettingsController.policyTitle(policy)
                            }
                            WorkMenuRow(
                                label = tr("What It Does Itself"),
                                value = BotWorkSettingsController.policyTitle(settings.policy),
                                choices = policyChoices,
                                enabled = enabled,
                                onPick = { picked ->
                                    Haptics.tap(view)
                                    controller.setPolicy(picked)
                                },
                            )
                            WorkCaption(BotWorkSettings.policyCaption(settings.policy, botName))

                            if (state.showQuickSteps) {
                                val steps = settings.quickSteps!!
                                val stepChoices = settings.effectiveQuickStepsChoices.map { it to it.toString() }
                                WorkMenuRow(
                                    label = tr("Steps in One Turn"),
                                    value = steps.toString(),
                                    choices = stepChoices,
                                    enabled = enabled,
                                    onPick = { picked ->
                                        Haptics.tap(view)
                                        controller.setQuickSteps(picked)
                                    },
                                )
                                WorkCaption(
                                    trf(
                                        "%s does up to %s steps of a task in its Bot Chat. A task that needs more carries on in the background.",
                                        botName,
                                        steps.toString(),
                                    ),
                                )
                            }

                            WorkStepperRow(
                                label = tr("Running at Once"),
                                value = settings.maxRunning,
                                minValue = 1,
                                maxValue = settings.maxRunningLimit,
                                enabled = enabled,
                                onValueChange = { nextCount ->
                                    Haptics.tap(view)
                                    controller.setMaxRunning(nextCount)
                                },
                            )
                            WorkCaption(
                                trf(
                                    "When this many are running, %s waits for one to finish or sends new work to one that’s already on it.",
                                    botName,
                                ),
                            )
                        }
                    }
                }

                // --- 2. Coordination ---
                if (state.showCoordinationSection) {
                    val coordination = settings.coordination!!
                    item(key = "work-coordination-section") {
                        val enabled = !state.isSaving
                        WorkSettingsSection(
                            title = tr("Coordination"),
                            icon = Icons.Rounded.Hub,
                            iconTint = ConduitColors.Aura,
                            enabled = enabled,
                        ) {
                            WorkMenuRow(
                                label = tr("Between Workstreams"),
                                value = BotWorkSettingsController.coordinationTitle(coordination),
                                choices = listOf(
                                    BotWorkSettings.Coordination.ASK to BotWorkSettingsController.coordinationTitle(BotWorkSettings.Coordination.ASK),
                                    BotWorkSettings.Coordination.AUTO to BotWorkSettingsController.coordinationTitle(BotWorkSettings.Coordination.AUTO),
                                    BotWorkSettings.Coordination.OFF to BotWorkSettingsController.coordinationTitle(BotWorkSettings.Coordination.OFF),
                                ),
                                enabled = enabled,
                                onPick = { picked ->
                                    Haptics.tap(view)
                                    controller.setCoordination(picked)
                                },
                            )
                            WorkCaption(BotWorkSettings.coordinationCaption(coordination, botName))

                            if (state.showCoordinationSafetyNote) {
                                WorkCaption(
                                    tr("This doesn’t change what workstreams may do: their approvals stay as set under Safety."),
                                )
                                val showWatchModel = onOpenWatchModel != null &&
                                    (state.watchSlot != null || !hasWatchSlotLoader)
                                if (showWatchModel) {
                                    WorkLinkRow(
                                        title = tr("Watch Model"),
                                        value = state.watchSlot?.value.orEmpty(),
                                        enabled = enabled,
                                        onClick = {
                                            Haptics.tap(view)
                                            onOpenWatchModel.invoke()
                                        },
                                    )
                                    WorkCaption(
                                        trf(
                                            "A helper model reads what workstreams report while they work and tells %s when one may affect another. A small, fast model is enough.",
                                            botName,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                // --- 3. Workstream Model ---
                if (state.showWorkstreamModelSection) {
                    item(key = "work-model-section") {
                        val enabled = !state.isSaving
                        val spec = settings.workstreamModel
                        val customSpec = spec?.takeUnless { it.followsBotChat }
                        val (summaryValue, summaryDetail) = BotWorkSettingsController.workstreamModelLines(
                            workstreamModel = spec,
                            providers = availableModels,
                        )
                        val matchedProvider = if (customSpec == null) {
                            null
                        } else {
                            with(BotWorkSettingsController) {
                                availableModels.rowNamed(customSpec.provider)
                                    ?: availableModels.firstOrNull { row -> row.models.any { it.id == customSpec.model } }
                            }
                        }
                        val currentProviderKey = matchedProvider?.name ?: customSpec?.provider.orEmpty()

                        WorkSettingsSection(
                            title = tr("Workstream Model"),
                            icon = Icons.Rounded.Memory,
                            iconTint = ConduitColors.Voice,
                            enabled = enabled,
                        ) {
                            if (availableModels.isNotEmpty()) {
                                val providerChoices = listOf("" to tr("Same as Bot Chat")) +
                                    availableModels.map { it.name to it.title }
                                WorkMenuRow(
                                    label = tr("Provider"),
                                    value = if (customSpec == null) {
                                        tr("Same as Bot Chat")
                                    } else {
                                        matchedProvider?.title ?: customSpec.provider.ifEmpty { tr("Not set") }
                                    },
                                    choices = providerChoices,
                                    enabled = enabled,
                                    onPick = { pickedProvider ->
                                        Haptics.tap(view)
                                        if (pickedProvider.isEmpty()) {
                                            controller.setWorkstreamModel(provider = "", model = "")
                                        } else {
                                            val firstModel = availableModels
                                                .firstOrNull { it.name == pickedProvider }
                                                ?.models
                                                ?.firstOrNull()
                                                ?.id
                                                .orEmpty()
                                            controller.setWorkstreamModel(provider = pickedProvider, model = firstModel)
                                        }
                                    },
                                )

                                if (customSpec != null) {
                                    val savedModel = customSpec.model
                                    val listedModels = matchedProvider?.models.orEmpty().map { it.id to (it.label ?: it.id) }
                                    val modelChoices = if (savedModel.isNotEmpty() && listedModels.none { it.first == savedModel }) {
                                        listOf(savedModel to savedModel) + listedModels
                                    } else {
                                        listedModels
                                    }
                                    WorkMenuRow(
                                        label = tr("Model"),
                                        value = modelChoices.firstOrNull { it.first == savedModel }?.second
                                            ?: savedModel.ifEmpty { tr("Not set") },
                                        choices = modelChoices,
                                        enabled = enabled,
                                        onPick = { pickedModel ->
                                            Haptics.tap(view)
                                            controller.setWorkstreamModel(
                                                provider = currentProviderKey,
                                                model = pickedModel,
                                            )
                                        },
                                    )
                                }
                            } else {
                                // Catalog not yet available: show current pick and allow resetting to Same as Bot Chat.
                                WorkMenuRow(
                                    label = tr("Model"),
                                    value = summaryValue,
                                    detail = summaryDetail,
                                    choices = if (customSpec == null) {
                                        listOf("" to tr("Same as Bot Chat"))
                                    } else {
                                        listOf("" to tr("Same as Bot Chat"), customSpec.model to summaryValue)
                                    },
                                    enabled = enabled && customSpec != null,
                                    onPick = { picked ->
                                        Haptics.tap(view)
                                        if (picked.isEmpty()) {
                                            controller.setWorkstreamModel(provider = "", model = "")
                                        }
                                    },
                                )
                            }

                            // Reasoning is always available, including on "Same as Bot Chat".
                            val currentEffort = spec?.reasoningEffort.orEmpty()
                            WorkMenuRow(
                                label = tr("Reasoning"),
                                value = currentEffort.ifEmpty { null }
                                    ?.let { ReasoningLevel.displayTitle(it) }
                                    ?: tr("Default"),
                                choices = listOf("" to tr("Default")) +
                                    ReasoningLevel.entries.map { it.word to it.title },
                                enabled = enabled,
                                onPick = { pickedEffort ->
                                    Haptics.tap(view)
                                    controller.setWorkstreamReasoningEffort(pickedEffort.ifEmpty { null })
                                },
                            )

                            WorkCaption(
                                trf(
                                    "New workstreams start on this model. When your words to %s name another model for a task, that one workstream runs on it, and its card says so. Work that’s already running keeps its own.",
                                    botName,
                                ),
                            )
                        }
                    }
                }

                // --- 4. Safety ---
                if (state.showSafetySection) {
                    item(key = "work-safety-section") {
                        val enabled = !state.isSaving
                        WorkSettingsSection(
                            title = tr("Safety"),
                            icon = Icons.Rounded.VerifiedUser,
                            iconTint = ConduitColors.Success,
                            enabled = enabled,
                        ) {
                            WorkMenuRow(
                                label = tr("After a Restart"),
                                value = BotWorkSettingsController.afterRestartTitle(settings.afterRestart),
                                choices = listOf(
                                    BotWorkSettings.AfterRestart.CONTINUE to BotWorkSettingsController.afterRestartTitle(BotWorkSettings.AfterRestart.CONTINUE),
                                    BotWorkSettings.AfterRestart.ASK to BotWorkSettingsController.afterRestartTitle(BotWorkSettings.AfterRestart.ASK),
                                ),
                                enabled = enabled,
                                onPick = { picked ->
                                    Haptics.tap(view)
                                    controller.setAfterRestart(picked)
                                },
                            )
                            WorkCaption(
                                tr("Work cut off during a step that can change things always waits for you. This is for the rest."),
                            )

                            WorkMenuRow(
                                label = tr("Approvals in Workstreams"),
                                value = BotWorkSettingsController.approvalsTitle(settings.approvals),
                                choices = listOf(
                                    BotWorkSettings.Approvals.CHATS to BotWorkSettingsController.approvalsTitle(BotWorkSettings.Approvals.CHATS),
                                    BotWorkSettings.Approvals.ASK to BotWorkSettingsController.approvalsTitle(BotWorkSettings.Approvals.ASK),
                                    BotWorkSettings.Approvals.OFF to BotWorkSettingsController.approvalsTitle(BotWorkSettings.Approvals.OFF),
                                ),
                                enabled = enabled,
                                onPick = { picked ->
                                    Haptics.tap(view)
                                    controller.setApprovals(picked)
                                },
                            )
                            WorkCaption(BotWorkSettings.approvalsCaption(settings, botName))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkSettingsSection(
    title: String,
    icon: ImageVector,
    iconTint: Color,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.6f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = ConduitColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
        }
        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun WorkCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = ConduitColors.TextSecondary,
    )
}

@Composable
private fun WorkToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = ConduitColors.TextPrimary,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
private fun <T> WorkMenuRow(
    label: String,
    value: String,
    choices: List<Pair<T, String>>,
    enabled: Boolean,
    onPick: (T) -> Unit,
    detail: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(ConduitColors.overlay(0.05f), RoundedCornerShape(12.dp))
                .clickable(enabled = enabled && choices.isNotEmpty()) { open = true }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = ConduitColors.TextSecondary,
                fontSize = 15.sp,
            )
            Spacer(Modifier.width(12.dp))
            Spacer(Modifier.weight(1f))
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.weight(2f, fill = false),
            ) {
                Text(
                    text = value,
                    color = ConduitColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!detail.isNullOrEmpty()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = ConduitColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        ConduitDropdownMenu(
            expanded = open && enabled,
            onDismissRequest = { open = false },
        ) {
            choices.forEach { (id, title) ->
                DropdownMenuItem(
                    text = { Text(title) },
                    onClick = {
                        open = false
                        onPick(id)
                    },
                )
            }
        }
    }
}

@Composable
private fun WorkStepperRow(
    label: String,
    value: Int,
    minValue: Int,
    maxValue: Int,
    enabled: Boolean,
    onValueChange: (Int) -> Unit,
) {
    val canDecrement = enabled && value > minValue
    val canIncrement = enabled && value < maxValue
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .background(ConduitColors.overlay(0.05f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = ConduitColors.TextPrimary,
            fontSize = 15.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.titleSmall.tabularNumbers(),
            color = ConduitColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        StepperButton(
            icon = Icons.Rounded.Remove,
            contentDescription = tr("Decrease"),
            enabled = canDecrement,
            onClick = { onValueChange((value - 1).coerceAtLeast(minValue)) },
        )
        Spacer(Modifier.width(6.dp))
        StepperButton(
            icon = Icons.Rounded.Add,
            contentDescription = tr("Increase"),
            enabled = canIncrement,
            onClick = { onValueChange((value + 1).coerceAtMost(maxValue)) },
        )
    }
}

@Composable
private fun StepperButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(CircleShape)
            .background(ConduitColors.overlay(0.08f), CircleShape)
            .border(0.5.dp, ConduitColors.CardStroke, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = ConduitColors.TextPrimary,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun WorkLinkRow(
    title: String,
    value: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(ConduitColors.overlay(0.05f), RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = ConduitColors.TextPrimary,
            fontSize = 15.sp,
        )
        Spacer(Modifier.width(12.dp))
        Spacer(Modifier.weight(1f))
        if (value.isNotEmpty()) {
            Text(
                text = value,
                color = ConduitColors.TextSecondary,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(2f, fill = false),
            )
            Spacer(Modifier.width(4.dp))
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = ConduitColors.TextTertiary,
            modifier = Modifier.size(20.dp),
        )
    }
}
