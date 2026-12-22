package app.conduit.android.ui.work

import app.conduit.android.data.BotWorkAction
import app.conduit.android.data.BotWorkApproval
import app.conduit.android.data.BotWorkCoordination
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkKind
import app.conduit.android.data.BotWorkManageAction
import app.conduit.android.data.BotWorkModelSpec
import app.conduit.android.data.BotWorkResolvedList
import app.conduit.android.data.BotWorkSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotWorkUiTest {

    // --- ApprovalTextReveal ---

    @Test
    fun approvalRevealKeepsPlainTextTabsAndCrlfUnchanged() {
        val cmd = "git status\t--short\r\necho 'ok'\n"
        assertEquals(cmd, ApprovalTextReveal.revealingHidden(cmd))
    }

    @Test
    fun approvalRevealEscapesBidiOverridesZeroWidthAndBareCr() {
        val sneaky = "rm -rf ~\u202E # safe\u200B\rfoo"
        assertEquals(
            "rm -rf ~<U+202E> # safe<U+200B><U+000D>foo",
            ApprovalTextReveal.revealingHidden(sneaky),
        )
    }

    @Test
    fun approvalRevealPreservesEmojiZwjButEscapesNonEmojiZwj() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69"
        assertEquals(family, ApprovalTextReveal.revealingHidden(family))

        val disguised = "a\u200Db"
        assertEquals("a<U+200D>b", ApprovalTextReveal.revealingHidden(disguised))
    }

    @Test
    fun approvalRevealCapsCombiningMarksAtThree() {
        val stacked = "a\u0300\u0301\u0302\u0303\u0304b"
        assertEquals(
            "a\u0300\u0301\u0302<U+0303><U+0304>b",
            ApprovalTextReveal.revealingHidden(stacked),
        )
    }

    @Test
    fun approvalRevealEscapesLineParagraphSeparatorsAndPrivateUse() {
        val weird = "x\u2028y\u2029z\uE000"
        assertEquals("x<U+2028>y<U+2029>z<U+E000>", ApprovalTextReveal.revealingHidden(weird))
    }

    // --- BotWorkTextRender ---

    @Test
    fun tidyMarkdownStripsHeadingsAndNormalizesBullets() {
        val raw = "  ## Summary\n- First item\n  * Second item\n+ Third\nPlain line"
        assertEquals(
            "Summary\n• First item\n• Second item\n• Third\nPlain line",
            BotWorkTextRender.tidyMarkdown(raw),
        )
    }

    @Test
    fun plainPreviewCollapsesMarkdownToSingleLine() {
        val raw = "# Done\n- Updated **config** and [docs](https://example.com)"
        assertEquals("Done • Updated config and docs", BotWorkTextRender.plainPreview(raw))
    }

    @Test
    fun plainPreviewKeepsIdentifiersAndLiteralMarks() {
        assertEquals("Use conduit_pulse_add now", BotWorkTextRender.plainPreview("Use `conduit_pulse_add` now"))
        assertEquals("Run __init__ on 5 * 3 = 15", BotWorkTextRender.plainPreview("Run `__init__` on 5 * 3 = 15"))
        assertEquals("Pass **kwargs to src/**/*.kt", BotWorkTextRender.plainPreview("Pass `**kwargs` to `src/**/*.kt`"))
    }

    /** Hermes cuts a roster preview at 80 characters, often inside a span. */
    @Test
    fun plainPreviewDropsMarksLeftOpenByACut() {
        assertEquals("Good news: two sites left...", BotWorkTextRender.plainPreview("Good news: **two sites left..."))
        assertEquals("Call conduit_pulse...", BotWorkTextRender.plainPreview("Call `conduit_pulse..."))
        assertEquals("python print(1)...", BotWorkTextRender.plainPreview("```python print(1)..."))
        assertEquals("See the docs...", BotWorkTextRender.plainPreview("See [the docs](https://example.com/a..."))
        assertEquals("See the docs...", BotWorkTextRender.plainPreview("See [the docs](https://example.com/Foo_(bar..."))
        for (mark in listOf("*", "***", "__", "~~")) {
            assertEquals("Good news: two sites...", BotWorkTextRender.plainPreview("Good news: ${mark}two sites..."))
        }
        assertEquals("Power: 5 ** 3...", BotWorkTextRender.plainPreview("Power: 5 ** 3..."))
    }

    @Test
    fun plainPreviewKeepsFinishedCodeInACutPreview() {
        assertEquals("Pass **kwargs now...", BotWorkTextRender.plainPreview("Pass `**kwargs` now..."))
        assertEquals("Write [a](b as text...", BotWorkTextRender.plainPreview("Write `[a](b` as text..."))
        assertEquals("Write [a](b...", BotWorkTextRender.plainPreview("Write `[a](b`..."))
    }

    // --- BotWorkRowLogic ---

    @Test
    fun controlActionsFollowExactIosOrderAndProminence() {
        val item = BotWorkItem(
            ref = "W1",
            kind = BotWorkKind.WORKSTREAM,
            status = "interrupted",
            actions = listOf(BotWorkAction.STOP, BotWorkAction.CONTINUE, BotWorkAction.CHECK, BotWorkAction.SEND),
        )
        val controls = BotWorkRowLogic.controlActions(item)
        assertEquals(listOf(BotWorkAction.CHECK, BotWorkAction.CONTINUE, BotWorkAction.STOP), controls)
        assertTrue(BotWorkRowLogic.isProminentControl(BotWorkAction.CHECK, controls))
        assertFalse(BotWorkRowLogic.isProminentControl(BotWorkAction.CONTINUE, controls))
        assertFalse(BotWorkRowLogic.isProminentControl(BotWorkAction.STOP, controls))

        val stopOnly = listOf(BotWorkAction.STOP)
        assertFalse(BotWorkRowLogic.isProminentControl(BotWorkAction.STOP, stopOnly))

        val askItem = item.copy(kind = BotWorkKind.ASK_OUT)
        assertTrue(BotWorkRowLogic.controlActions(askItem).isEmpty())
    }

    @Test
    fun closedCardChatCtaAppearsOnlyWhenWaitingWithoutApprovalOrScreenAsk() {
        val base = BotWorkItem(
            ref = "W2",
            kind = BotWorkKind.WORKSTREAM,
            status = "needs_you",
            sessionId = "sess-2",
        )
        assertTrue(BotWorkRowLogic.offersChatClosed(base))

        assertFalse(
            BotWorkRowLogic.offersChatClosed(
                base.copy(approval = BotWorkApproval(requestId = "r1", command = "ls")),
            ),
        )
        assertFalse(BotWorkRowLogic.offersChatClosed(base.copy(screenAsk = "Sign in")))
        assertFalse(BotWorkRowLogic.offersChatClosed(base.copy(sessionId = "")))
        assertFalse(BotWorkRowLogic.offersChatClosed(base.copy(status = "running")))
    }

    @Test
    fun swipeAndHandOverActionsRespectManageCapabilities() {
        val item = BotWorkItem(
            ref = "W3",
            kind = BotWorkKind.WORKSTREAM,
            manage = listOf(
                BotWorkManageAction.PIN,
                BotWorkManageAction.RESOLVE,
                BotWorkManageAction.LEAVE_ALONE,
            ),
        )
        assertEquals(BotWorkManageAction.PIN, BotWorkRowLogic.leadingSwipeAction(item))
        assertEquals(BotWorkManageAction.RESOLVE, BotWorkRowLogic.trailingSwipeAction(item))
        assertEquals(BotWorkManageAction.LEAVE_ALONE, BotWorkRowLogic.handOverAction(item))

        val pinnedClosed = item.copy(
            manage = listOf(
                BotWorkManageAction.UNPIN,
                BotWorkManageAction.REOPEN,
                BotWorkManageAction.COORDINATE,
            ),
        )
        assertEquals(BotWorkManageAction.UNPIN, BotWorkRowLogic.leadingSwipeAction(pinnedClosed))
        assertEquals(BotWorkManageAction.REOPEN, BotWorkRowLogic.trailingSwipeAction(pinnedClosed))
        assertEquals(BotWorkManageAction.COORDINATE, BotWorkRowLogic.handOverAction(pinnedClosed))
    }

    @Test
    fun fittedRowOrStackDistributesExtraRoomOrFallsBackToStack() {
        // Fits with 30px leftover across 3 buttons -> +10px each
        assertEquals(
            listOf(110, 90, 70),
            BotWorkRowLogic.computeFittedRowWidths(
                availableWidth = 286,
                idealWidths = listOf(100, 80, 60),
                spacingPx = 8,
            ),
        )
        // Exact boundary fit (room == 0)
        assertEquals(
            listOf(100, 80),
            BotWorkRowLogic.computeFittedRowWidths(
                availableWidth = 188,
                idealWidths = listOf(100, 80),
                spacingPx = 8,
            ),
        )
        // 1px short -> stacks vertically (null)
        assertNull(
            BotWorkRowLogic.computeFittedRowWidths(
                availableWidth = 187,
                idealWidths = listOf(100, 80),
                spacingPx = 8,
            ),
        )
    }

    @Test
    fun formatModelDisplayJoinsNonEmptyFields() {
        assertEquals(
            "claude-sonnet · anthropic · high",
            BotWorkRowLogic.formatModelDisplay(
                BotWorkModelSpec(model = "claude-sonnet", provider = "anthropic", reasoningEffort = "high"),
            ),
        )
        assertEquals(
            "gpt-5",
            BotWorkRowLogic.formatModelDisplay(BotWorkModelSpec(model = "gpt-5")),
        )
    }

    // --- BotQuestionCardLogic ---

    @Test
    fun questionChoicesSideBySideThresholdMatchesIosEighteenChars() {
        assertTrue(
            BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
                choices = listOf("Use branch A", "Use branch B"),
                isAccessibilityScale = false,
            ),
        )
        assertTrue(
            BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
                choices = listOf("123456789012345678", "OK"),
                isAccessibilityScale = false,
            ),
        )
        assertFalse(
            BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
                choices = listOf("1234567890123456789", "OK"),
                isAccessibilityScale = false,
            ),
        )
        assertFalse(
            BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
                choices = listOf("Yes", "No", "Later"),
                isAccessibilityScale = false,
            ),
        )
        assertFalse(
            BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
                choices = listOf("Yes", "No"),
                isAccessibilityScale = true,
            ),
        )
    }

    // --- BotWorkPanelLogic ---

    @Test
    fun panelSectionsFollowExactIosOrder() {
        val question = sampleQuestion(id = "P1", at = 100.0)
        val snapshot = BotWorkSnapshot(
            profile = "atlas",
            policy = "lookups",
            resolvedCount = 4,
            coordination = BotWorkCoordination(mode = "ask", items = listOf(question)),
            items = listOf(
                BotWorkItem(ref = "W1", status = "running", isPinned = true),
                BotWorkItem(ref = "W2", status = "running"),
                BotWorkItem(ref = "W3", status = "done"),
            ),
        )
        assertEquals(
            listOf(
                BotWorkPanelLogic.PanelSection.ASKED_YOU,
                BotWorkPanelLogic.PanelSection.PINNED,
                BotWorkPanelLogic.PanelSection.ACTIVE,
                BotWorkPanelLogic.PanelSection.RECENT,
                BotWorkPanelLogic.PanelSection.COORDINATION,
                BotWorkPanelLogic.PanelSection.RESOLVED,
            ),
            BotWorkPanelLogic.orderedSections(snapshot),
        )
    }

    @Test
    fun recentCollapsesToThreeAndExpandsToAll() {
        val recent = (1..5).map { BotWorkItem(ref = "W$it", status = "done") }
        assertTrue(BotWorkPanelLogic.hasMoreRecent(recent))
        assertEquals(
            listOf("W1", "W2", "W3"),
            BotWorkPanelLogic.visibleRecent(recent, showsAllRecent = false).map { it.ref },
        )
        assertEquals(
            listOf("W1", "W2", "W3", "W4", "W5"),
            BotWorkPanelLogic.visibleRecent(recent, showsAllRecent = true).map { it.ref },
        )
        assertFalse(BotWorkPanelLogic.hasMoreRecent(recent.take(3)))
    }

    @Test
    fun countStripEmptyAndResolvedLoadMoreStatesMatchIos() {
        val emptyOn = BotWorkSnapshot(profile = "atlas", policy = "lookups")
        assertFalse(BotWorkPanelLogic.showsCountStrip(emptyOn))
        assertTrue(BotWorkPanelLogic.showsEmptyState(emptyOn))
        assertFalse(BotWorkPanelLogic.showsBackgroundChip(emptyOn))

        val bgOnly = emptyOn.copy(backgroundCount = 2)
        assertTrue(BotWorkPanelLogic.showsCountStrip(bgOnly))
        assertFalse(BotWorkPanelLogic.showsEmptyState(bgOnly))
        assertTrue(BotWorkPanelLogic.showsBackgroundChip(bgOnly))

        val resolvedOnly = emptyOn.copy(resolvedCount = 1)
        assertFalse(BotWorkPanelLogic.showsEmptyState(resolvedOnly))

        // Show more stays visible on retry even when failed == true
        val failedMore = BotWorkResolvedList(items = emptyList(), hasMore = true, isLoading = false, failed = true)
        assertTrue(BotWorkPanelLogic.showsResolvedLoadMore(failedMore))
        assertFalse(BotWorkPanelLogic.showsResolvedLoadMore(failedMore.copy(isLoading = true)))
        assertFalse(BotWorkPanelLogic.showsResolvedLoadMore(failedMore.copy(hasMore = false)))
    }

    @Test
    fun overviewSectionsRespectWorkAndHoldsAvailability() {
        assertEquals(
            listOf(BotOverviewSection.WORK, BotOverviewSection.HOLDS, BotOverviewSection.ARTIFACTS),
            BotWorkPanelLogic.overviewSections(showsWork = true, showsHolds = true),
        )
        assertEquals(
            listOf(BotOverviewSection.WORK, BotOverviewSection.ARTIFACTS),
            BotWorkPanelLogic.overviewSections(showsWork = true, showsHolds = false),
        )
        assertEquals(
            listOf(BotOverviewSection.ARTIFACTS),
            BotWorkPanelLogic.overviewSections(showsWork = false, showsHolds = false),
        )
    }

    // --- BotWorkChatChromeLogic ---

    @Test
    fun workstreamBarShowsOnlyForInterruptedOrRefusal() {
        val running = BotWorkItem(
            ref = "W1",
            status = "running",
            actions = listOf(BotWorkAction.STOP, BotWorkAction.CONTINUE, BotWorkAction.CHECK),
        )
        assertTrue(BotWorkChatChromeLogic.workstreamBarControls(running).isEmpty())
        assertFalse(BotWorkChatChromeLogic.showsWorkstreamBar(running, refusal = null))
        assertTrue(BotWorkChatChromeLogic.showsWorkstreamBar(running, refusal = "Already finished"))

        val interrupted = running.copy(status = "interrupted")
        assertEquals(
            listOf(BotWorkAction.CHECK, BotWorkAction.CONTINUE),
            BotWorkChatChromeLogic.workstreamBarControls(interrupted),
        )
        assertTrue(BotWorkChatChromeLogic.showsWorkstreamBar(interrupted, refusal = null))
    }

    @Test
    fun chatDeckWorkItemsFilterActiveWorkstreamsWithSessionNeedsYouFirst() {
        val snapshot = BotWorkSnapshot(
            profile = "atlas",
            policy = "lookups",
            items = listOf(
                BotWorkItem(ref = "W1", kind = BotWorkKind.WORKSTREAM, status = "running", sessionId = "s1"),
                BotWorkItem(ref = "W2", kind = BotWorkKind.WORKSTREAM, status = "needs_you", sessionId = "s2"),
                BotWorkItem(ref = "W3", kind = BotWorkKind.WORKSTREAM, status = "running", sessionId = ""),
                BotWorkItem(ref = "A1", kind = BotWorkKind.ASK_OUT, status = "waiting", sessionId = "s3"),
                BotWorkItem(ref = "W4", kind = BotWorkKind.WORKSTREAM, status = "done", sessionId = "s4"),
            ),
        )
        assertEquals(
            listOf("W2", "W1"),
            BotWorkChatChromeLogic.chatDeckWorkItems(snapshot).map { it.ref },
        )
        assertTrue(BotWorkChatChromeLogic.chatDeckWorkItems(snapshot.copy(policy = "off", isOn = false)).isEmpty())
    }

    @Test
    fun botsHomeWorkPreviewCapsAtThreeNeedsYouFirst() {
        val snapshot = BotWorkSnapshot(
            profile = "atlas",
            policy = "lookups",
            items = listOf(
                BotWorkItem(ref = "W1", status = "running"),
                BotWorkItem(ref = "W2", status = "running"),
                BotWorkItem(ref = "W3", status = "needs_you"),
                BotWorkItem(ref = "W4", status = "interrupted"),
                BotWorkItem(ref = "W5", status = "done"),
            ),
        )
        assertEquals(
            listOf("W3", "W4", "W1"),
            BotWorkChatChromeLogic.botsHomeWorkPreview(snapshot).map { it.ref },
        )
    }

    @Test
    fun titleDotToneAndWorkStartStatusText() {
        assertEquals(
            BotWorkChatChromeLogic.TitleDotTone.ORANGE,
            BotWorkChatChromeLogic.titleDotTone(BotWorkSnapshot(needsYouCount = 1, workingCount = 2)),
        )
        assertEquals(
            BotWorkChatChromeLogic.TitleDotTone.BLUE,
            BotWorkChatChromeLogic.titleDotTone(BotWorkSnapshot(needsYouCount = 0, workingCount = 2)),
        )
        assertEquals(
            BotWorkChatChromeLogic.TitleDotTone.SECONDARY,
            BotWorkChatChromeLogic.titleDotTone(BotWorkSnapshot(needsYouCount = 0, workingCount = 0, readyCount = 1)),
        )

        val working = BotWorkItem(ref = "W1", status = "running", step = "Running tests")
        assertEquals("Working · Running tests", BotWorkChatChromeLogic.workStartStatusText(working))

        val finished = BotWorkItem(ref = "W2", status = "ready", result = "## Done\n- All green")
        assertEquals("Ready · Done • All green", BotWorkChatChromeLogic.workStartStatusText(finished))
    }

    private fun sampleQuestion(id: String, at: Double) = BotWorkCoordination.CoordinationItem(
        id = id,
        kind = BotWorkCoordination.Kind.PROPOSAL,
        ref = "W1",
        refs = listOf("W1"),
        title = "Confirm deploy",
        at = at,
        text = "Deploy now?",
        with = emptyList(),
        woke = true,
        state = "",
        status = "open",
        answer = "",
        why = emptyList(),
        canAnswer = true,
        canDismiss = true,
        choices = emptyList(),
        recommended = "",
        goingAhead = false,
        chat = "",
        answersInWords = false,
    )
}
