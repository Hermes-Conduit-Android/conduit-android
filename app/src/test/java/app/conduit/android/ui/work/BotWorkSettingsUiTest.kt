package app.conduit.android.ui.work

import app.conduit.android.data.BotWorkModelSpec
import app.conduit.android.data.BotWorkPolicy
import app.conduit.android.data.BotWorkSettings
import app.conduit.android.data.HelperModelSetting
import app.conduit.android.data.HelperModelSlot
import app.conduit.android.data.ModelInfo
import app.conduit.android.data.ProviderInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BotWorkSettingsUiTest {

    private fun sampleSettings(
        policy: BotWorkPolicy = BotWorkPolicy.LOOKUPS,
        policies: List<BotWorkPolicy> = listOf(
            BotWorkPolicy.OFF,
            BotWorkPolicy.STRICT,
            BotWorkPolicy.LOOKUPS,
            BotWorkPolicy.OPEN,
        ),
        maxRunning: Int = 3,
        maxRunningLimit: Int = 6,
        afterRestart: BotWorkSettings.AfterRestart = BotWorkSettings.AfterRestart.CONTINUE,
        approvals: BotWorkSettings.Approvals = BotWorkSettings.Approvals.CHATS,
        chatApprovals: String = "manual",
        workstreamModel: BotWorkModelSpec? = null,
        coordination: BotWorkSettings.Coordination? = BotWorkSettings.Coordination.ASK,
        quickSteps: Int? = 5,
        quickStepsChoices: List<Int> = listOf(5, 10, 20),
        unavailable: String? = null,
    ) = BotWorkSettings(
        policy = policy,
        policies = policies,
        maxRunning = maxRunning,
        maxRunningLimit = maxRunningLimit,
        afterRestart = afterRestart,
        approvals = approvals,
        chatApprovals = chatApprovals,
        workstreamModel = workstreamModel,
        coordination = coordination,
        quickSteps = quickSteps,
        quickStepsChoices = quickStepsChoices,
        unavailable = unavailable,
    )

    private fun sampleWatchSlot(model: String = "claude-haiku-4-5") = HelperModelSlot(
        setting = HelperModelSetting(
            task = BotWorkSettingsController.WORK_WATCH_TASK,
            provider = "anthropic",
            model = model,
            reasoningEffort = null,
        ),
        title = "Conduit work watch",
        caption = "Reads what a bot’s workstreams report while they work.",
        followsTitle = null,
    )

    @Test
    fun `initial load retries up to 3 times with 0s 1s 2s delays and succeeds on 3rd attempt`() = runTest {
        var attempts = 0
        val delays = mutableListOf<Long>()
        val expected = sampleSettings(maxRunning = 4)

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = {
                attempts += 1
                if (attempts < 3) throw IOException("bridge settling")
                expected
            },
            saveSettings = { error("unused") },
            delayFn = { ms -> delays += ms },
        )

        controller.start()
        advanceUntilIdle()
        controller.stop()

        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        assertEquals(expected, controller.state.value.settings)
        assertFalse(controller.state.value.isLoading)
        assertFalse(controller.state.value.loadFailed)
    }

    @Test
    fun `initial load marks loadFailed after 3 failures and retryLoad recovers`() = runTest {
        var attempts = 0
        var shouldFail = true
        val delays = mutableListOf<Long>()
        val expected = sampleSettings(policy = BotWorkPolicy.STRICT)

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = {
                attempts += 1
                if (shouldFail) throw IOException("timeout")
                expected
            },
            saveSettings = { error("unused") },
            delayFn = { ms -> delays += ms },
        )

        controller.start()
        advanceUntilIdle()

        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        assertNull(controller.state.value.settings)
        assertFalse(controller.state.value.isLoading)
        assertTrue(controller.state.value.loadFailed)

        shouldFail = false
        controller.retryLoad()
        advanceUntilIdle()
        controller.stop()

        assertEquals(4, attempts)
        assertEquals(expected, controller.state.value.settings)
        assertFalse(controller.state.value.loadFailed)
        assertFalse(controller.state.value.isLoading)
    }

    @Test
    fun `reconnect reloads settings when unloaded and refreshes watch slot without clobbering loaded settings`() = runTest {
        val connected = MutableStateFlow(false)
        var settingsFetches = 0
        var watchFetches = 0
        val loaded = sampleSettings(maxRunning = 2)

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = {
                settingsFetches += 1
                if (!connected.value) throw IOException("offline")
                loaded
            },
            saveSettings = { error("unused") },
            isConnected = connected,
            fetchWatchSlot = {
                watchFetches += 1
                if (!connected.value) null else sampleWatchSlot(model = "watch-v$watchFetches")
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        assertNull(controller.state.value.settings)
        assertTrue(controller.state.value.loadFailed)
        assertEquals(3, settingsFetches)

        // Connection comes back: settings load succeeds and watch slot populates.
        connected.value = true
        advanceUntilIdle()

        assertEquals(loaded, controller.state.value.settings)
        assertFalse(controller.state.value.loadFailed)
        assertEquals(4, settingsFetches)
        assertNotNull(controller.state.value.watchSlot)
        val firstWatchModel = controller.state.value.watchSlot!!.setting.model

        // Subsequent disconnect + reconnect keeps already-loaded settings intact while refreshing watch slot.
        connected.value = false
        advanceUntilIdle()
        connected.value = true
        advanceUntilIdle()
        controller.stop()

        assertEquals(loaded, controller.state.value.settings)
        assertEquals(4, settingsFetches)
        assertTrue(controller.state.value.watchSlot!!.setting.model != firstWatchModel)
    }

    @Test
    fun `save applies optimistic update then rolls back with red error message on failure`() = runTest {
        val initial = sampleSettings(maxRunning = 3)
        val saveGate = CompletableDeferred<BotWorkSettings>()
        val sentDiffs = mutableListOf<JsonObject>()

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { initial },
            saveSettings = { diff ->
                sentDiffs += diff
                saveGate.await()
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()
        assertEquals(3, controller.state.value.settings?.maxRunning)

        // Trigger change: optimistic update should be visible immediately while save is in flight.
        controller.setMaxRunning(5)
        assertEquals(5, controller.state.value.settings?.maxRunning)
        assertTrue(controller.state.value.isSaving)
        assertFalse(controller.state.value.saveFailed)
        assertNull(controller.state.value.saveErrorMessage)

        // Fail the save -> rollback to initial + red error message.
        saveGate.completeExceptionally(IOException("plugin rejected"))
        advanceUntilIdle()
        controller.stop()

        assertEquals(1, sentDiffs.size)
        assertEquals(5, sentDiffs.single()["max_running"]?.jsonPrimitive?.intOrNull)
        assertEquals(3, controller.state.value.settings?.maxRunning)
        assertFalse(controller.state.value.isSaving)
        assertTrue(controller.state.value.saveFailed)
        assertEquals(
            "Couldn’t save that change. Try again.",
            controller.state.value.saveErrorMessage,
        )
    }

    @Test
    fun `subsequent successful save clears previous saveFailed error state`() = runTest {
        val initial = sampleSettings(afterRestart = BotWorkSettings.AfterRestart.CONTINUE)
        var failNext = true

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { initial },
            saveSettings = {
                if (failNext) throw IOException("fail once")
                initial.copy(afterRestart = BotWorkSettings.AfterRestart.ASK)
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        controller.setAfterRestart(BotWorkSettings.AfterRestart.ASK)
        advanceUntilIdle()
        assertTrue(controller.state.value.saveFailed)
        assertEquals(BotWorkSettings.AfterRestart.CONTINUE, controller.state.value.settings?.afterRestart)

        failNext = false
        controller.setAfterRestart(BotWorkSettings.AfterRestart.ASK)
        advanceUntilIdle()
        controller.stop()
        assertFalse(controller.state.value.saveFailed)
        assertNull(controller.state.value.saveErrorMessage)
        assertEquals(BotWorkSettings.AfterRestart.ASK, controller.state.value.settings?.afterRestart)
    }

    @Test
    fun `isSaving lock prevents concurrent writes while a save is in flight`() = runTest {
        val initial = sampleSettings(maxRunning = 2, approvals = BotWorkSettings.Approvals.CHATS)
        val firstSaveGate = CompletableDeferred<BotWorkSettings>()
        val sentDiffs = mutableListOf<JsonObject>()

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { initial },
            saveSettings = { diff ->
                sentDiffs += diff
                firstSaveGate.await()
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        controller.setMaxRunning(4)
        assertTrue(controller.state.value.isSaving)
        assertEquals(4, controller.state.value.settings?.maxRunning)

        // Second mutation while first save is still in flight must be dropped.
        controller.setApprovals(BotWorkSettings.Approvals.OFF)
        controller.setPolicy(BotWorkPolicy.STRICT)

        assertEquals(BotWorkSettings.Approvals.CHATS, controller.state.value.settings?.approvals)
        assertEquals(BotWorkPolicy.LOOKUPS, controller.state.value.settings?.policy)

        firstSaveGate.complete(initial.copy(maxRunning = 4))
        advanceUntilIdle()
        controller.stop()

        assertEquals(1, sentDiffs.size)
        assertEquals(4, sentDiffs.single()["max_running"]?.jsonPrimitive?.intOrNull)
        assertFalse(controller.state.value.isSaving)
        assertEquals(4, controller.state.value.settings?.maxRunning)
    }

    @Test
    fun `coordinate work toggle switches off and lookups while preserving existing non-off policy`() = runTest {
        var current = sampleSettings(policy = BotWorkPolicy.STRICT)
        val sentDiffs = mutableListOf<JsonObject>()

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { current },
            saveSettings = { diff ->
                sentDiffs += diff
                val nextPolicy = BotWorkPolicy.fromWire(diff["policy"]?.jsonPrimitive?.content) ?: current.policy
                current = current.copy(policy = nextPolicy)
                current
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        // Calling enabled = true while already STRICT must preserve STRICT and send no write.
        controller.setCoordinateWorkEnabled(true)
        advanceUntilIdle()
        assertEquals(BotWorkPolicy.STRICT, controller.state.value.settings?.policy)
        assertTrue(sentDiffs.isEmpty())

        // Turning OFF sends {"policy": "off"}.
        controller.setCoordinateWorkEnabled(false)
        advanceUntilIdle()
        assertEquals(BotWorkPolicy.OFF, controller.state.value.settings?.policy)
        assertEquals(1, sentDiffs.size)
        assertEquals("off", sentDiffs[0]["policy"]?.jsonPrimitive?.content)

        // Turning ON from OFF restores LOOKUPS (iOS default).
        controller.setCoordinateWorkEnabled(true)
        advanceUntilIdle()
        assertEquals(BotWorkPolicy.LOOKUPS, controller.state.value.settings?.policy)
        assertEquals(2, sentDiffs.size)
        assertEquals("lookups", sentDiffs[1]["policy"]?.jsonPrimitive?.content)

        // Switching to OPEN and calling enabled = true again preserves OPEN.
        controller.setPolicy(BotWorkPolicy.OPEN)
        advanceUntilIdle()
        assertEquals(BotWorkPolicy.OPEN, controller.state.value.settings?.policy)
        controller.setCoordinateWorkEnabled(true)
        advanceUntilIdle()
        controller.stop()
        assertEquals(BotWorkPolicy.OPEN, controller.state.value.settings?.policy)
        assertEquals(3, sentDiffs.size)
    }

    @Test
    fun `section visibility rules match iOS across policy, quickSteps, and coordination states`() {
        val offState = BotWorkSettingsUiState(
            settings = sampleSettings(
                policy = BotWorkPolicy.OFF,
                coordination = BotWorkSettings.Coordination.ASK,
                quickSteps = 5,
                quickStepsChoices = listOf(5, 10),
            ),
            isLoading = false,
        )
        assertFalse(offState.showWorkDetails)
        assertFalse(offState.showQuickSteps)
        assertFalse(offState.showCoordinationSection)
        assertFalse(offState.showCoordinationSafetyNote)
        assertFalse(offState.showWorkstreamModelSection)
        assertFalse(offState.showSafetySection)

        val lookupsFull = BotWorkSettingsUiState(
            settings = sampleSettings(
                policy = BotWorkPolicy.LOOKUPS,
                coordination = BotWorkSettings.Coordination.ASK,
                quickSteps = 5,
                quickStepsChoices = listOf(5, 10, 20),
            ),
            isLoading = false,
        )
        assertTrue(lookupsFull.showWorkDetails)
        assertTrue(lookupsFull.showQuickSteps)
        assertTrue(lookupsFull.showCoordinationSection)
        assertTrue(lookupsFull.showCoordinationSafetyNote)
        assertTrue(lookupsFull.showWorkstreamModelSection)
        assertTrue(lookupsFull.showSafetySection)

        // Quick steps hidden when only 1 choice exists or when policy != LOOKUPS.
        val singleStepChoice = lookupsFull.copy(
            settings = sampleSettings(policy = BotWorkPolicy.LOOKUPS, quickSteps = 5, quickStepsChoices = listOf(5)),
        )
        assertFalse(singleStepChoice.showQuickSteps)

        val strictPolicy = lookupsFull.copy(
            settings = sampleSettings(policy = BotWorkPolicy.STRICT, quickSteps = 5, quickStepsChoices = listOf(5, 10)),
        )
        assertFalse(strictPolicy.showQuickSteps)
        assertTrue(strictPolicy.showWorkDetails)

        // Coordination section hidden when plugin omits coordination; safety note hidden when OFF.
        val noCoordination = lookupsFull.copy(
            settings = sampleSettings(policy = BotWorkPolicy.LOOKUPS, coordination = null),
        )
        assertFalse(noCoordination.showCoordinationSection)
        assertFalse(noCoordination.showCoordinationSafetyNote)

        val coordinationOff = lookupsFull.copy(
            settings = sampleSettings(policy = BotWorkPolicy.LOOKUPS, coordination = BotWorkSettings.Coordination.OFF),
        )
        assertTrue(coordinationOff.showCoordinationSection)
        assertFalse(coordinationOff.showCoordinationSafetyNote)

        // Policy choices gate "Everything Here" (OPEN) on availablePolicyChoices.
        val olderPlugin = sampleSettings(policy = BotWorkPolicy.LOOKUPS, policies = BotWorkPolicy.OLDER_POLICIES)
        assertEquals(listOf(BotWorkPolicy.LOOKUPS, BotWorkPolicy.STRICT), olderPlugin.availablePolicyChoices)
        val newerPlugin = sampleSettings(
            policy = BotWorkPolicy.LOOKUPS,
            policies = listOf(BotWorkPolicy.OFF, BotWorkPolicy.STRICT, BotWorkPolicy.LOOKUPS, BotWorkPolicy.OPEN),
        )
        assertEquals(
            listOf(BotWorkPolicy.LOOKUPS, BotWorkPolicy.OPEN, BotWorkPolicy.STRICT),
            newerPlugin.availablePolicyChoices,
        )
    }

    @Test
    fun `workstream model supports standalone reasoning effort on Same as Bot Chat and preserves effort across model changes`() = runTest {
        var current = sampleSettings(workstreamModel = null)
        val sentDiffs = mutableListOf<JsonObject>()

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { current },
            saveSettings = { diff ->
                sentDiffs += diff
                val modelEl = diff["workstream_model"]
                current = current.copy(workstreamModel = BotWorkModelSpec.parse(modelEl))
                current
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        // 1. Standalone reasoning effort on "Same as Bot Chat" (model == "", provider == "").
        controller.setWorkstreamReasoningEffort("high")
        advanceUntilIdle()
        assertEquals(BotWorkModelSpec(model = "", provider = "", reasoningEffort = "high"), controller.state.value.settings?.workstreamModel)
        assertTrue(controller.state.value.settings?.workstreamModel?.followsBotChat == true)
        assertEquals("high", sentDiffs[0]["workstream_model"]?.jsonObject?.get("reasoning_effort")?.jsonPrimitive?.content)
        assertNull(sentDiffs[0]["workstream_model"]?.jsonObject?.get("model"))
        assertNull(sentDiffs[0]["workstream_model"]?.jsonObject?.get("provider"))

        // 2. Picking a model preserves the existing reasoning effort.
        controller.setWorkstreamModel(provider = "anthropic", model = "claude-sonnet-4-5")
        advanceUntilIdle()
        assertEquals(
            BotWorkModelSpec(model = "claude-sonnet-4-5", provider = "anthropic", reasoningEffort = "high"),
            controller.state.value.settings?.workstreamModel,
        )

        // 3. Switching back to "Same as Bot Chat" keeps reasoning effort and drops provider.
        controller.setWorkstreamModel(provider = "", model = "")
        advanceUntilIdle()
        assertEquals(
            BotWorkModelSpec(model = "", provider = "", reasoningEffort = "high"),
            controller.state.value.settings?.workstreamModel,
        )

        // 4. Clearing reasoning effort on "Same as Bot Chat" resets workstreamModel to null (emits JsonNull).
        controller.setWorkstreamReasoningEffort(null)
        advanceUntilIdle()
        controller.stop()
        assertNull(controller.state.value.settings?.workstreamModel)
        assertEquals(JsonNull, sentDiffs[3]["workstream_model"])
    }

    @Test
    fun `workstreamModelLines formats Same as Bot Chat, provider title, model label, and reasoning`() {
        val providers = listOf(
            ProviderInfo(
                name = "anthropic",
                displayName = "Anthropic",
                models = listOf(ModelInfo(id = "claude-sonnet-4-5", label = "Claude Sonnet 4.5", reasoningCapable = true)),
            ),
        )

        assertEquals(
            "Same as Bot Chat" to null,
            BotWorkSettingsController.workstreamModelLines(null, providers),
        )
        assertEquals(
            "Same as Bot Chat" to "High",
            BotWorkSettingsController.workstreamModelLines(
                BotWorkModelSpec(model = "", provider = "", reasoningEffort = "high"),
                providers,
            ),
        )
        assertEquals(
            "Claude Sonnet 4.5" to "Anthropic · Extra High",
            BotWorkSettingsController.workstreamModelLines(
                BotWorkModelSpec(model = "claude-sonnet-4-5", provider = "anthropic", reasoningEffort = "xhigh"),
                providers,
            ),
        )
    }

    @Test
    fun `watch slot read drops stale slower responses in favor of latest refresh`() = runTest {
        val firstRead = CompletableDeferred<HelperModelSlot?>()
        val secondRead = CompletableDeferred<HelperModelSlot?>()
        var call = 0

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { sampleSettings() },
            saveSettings = { sampleSettings() },
            fetchWatchSlot = {
                call += 1
                if (call == 1) firstRead.await() else secondRead.await()
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        // Kick off a newer watch-slot refresh before the first finishes.
        controller.refreshWatchSlot()
        secondRead.complete(sampleWatchSlot(model = "new-fast-model"))
        advanceUntilIdle()
        assertEquals("new-fast-model", controller.state.value.watchSlot?.setting?.model)

        // Now the older read completes late: must be ignored.
        firstRead.complete(sampleWatchSlot(model = "stale-old-model"))
        advanceUntilIdle()
        controller.stop()
        assertEquals("new-fast-model", controller.state.value.watchSlot?.setting?.model)
    }

    @Test
    fun `approvals captions reflect chatApprovals off state and stepper clamps within bounds`() = runTest {
        var current = sampleSettings(maxRunning = 1, maxRunningLimit = 4)
        val sentDiffs = mutableListOf<JsonObject>()

        val controller = BotWorkSettingsController(
            scope = this,
            fetchSettings = { current },
            saveSettings = { diff ->
                sentDiffs += diff
                val nextMax = diff["max_running"]?.jsonPrimitive?.intOrNull ?: current.maxRunning
                current = current.copy(maxRunning = nextMax)
                current
            },
            delayFn = { },
        )

        controller.start()
        advanceUntilIdle()

        // Below lower bound clamps to 1 -> no-op, no save.
        controller.setMaxRunning(0)
        advanceUntilIdle()
        assertTrue(sentDiffs.isEmpty())

        // Above upper bound clamps to maxRunningLimit (4).
        controller.setMaxRunning(99)
        advanceUntilIdle()
        controller.stop()
        assertEquals(4, controller.state.value.settings?.maxRunning)
        assertEquals(4, sentDiffs.single()["max_running"]?.jsonPrimitive?.intOrNull)

        // Verify approvals captions sensitive to chatApprovals == "off".
        val chatsOff = sampleSettings(approvals = BotWorkSettings.Approvals.CHATS, chatApprovals = "off")
        assertTrue(BotWorkSettings.approvalsCaption(chatsOff, "Furina").contains("Approvals are off"))
        val askOff = sampleSettings(approvals = BotWorkSettings.Approvals.ASK, chatApprovals = "off")
        assertTrue(BotWorkSettings.approvalsCaption(askOff, "Furina").contains("no approval card comes"))
        val askManual = sampleSettings(approvals = BotWorkSettings.Approvals.ASK, chatApprovals = "manual")
        assertTrue(BotWorkSettings.approvalsCaption(askManual, "Furina").contains("never Furina’s alone"))
    }
}
