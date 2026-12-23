package app.conduit.android.assistant

import app.conduit.android.data.AppStrings
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangeFields
import app.conduit.android.phone.PhoneChangePrompt
import app.conduit.android.proto.Approval
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AssistantConfirmationTest {
    @Before fun setUp() { AppStrings.resolver = null }
    @After fun tearDown() { AppStrings.resolver = null }

    private val timerChange = PhoneChange(
        id = "chg-timer-1",
        kind = PhoneChange.Kind.SET_TIMER,
        fields = PhoneChangeFields(seconds = 300),
    )

    private val cancelAlarmChange = PhoneChange(
        id = "chg-alarm-cancel",
        kind = PhoneChange.Kind.CANCEL_ALARM,
        alarmId = "alarm-1",
    )

    private fun approval(choices: List<String>? = listOf("once", "session", "always", "deny")) = Approval(
        sessionId = "s1",
        requestId = "req-1",
        command = "rm -rf build",
        description = "Clean build directory",
        choices = choices,
    )

    @Test fun `timer phone change parses affirmative negative curly apostrophe and verb phrases`() {
        for (phrase in listOf("yes", "Yes.", "Yes。", "  Yeah! ", "y", "ok", "Confirm", "Allow", "Start", "Start it.", "Start the timer!", "Yes, please.")) {
            assertEquals("expected approve for '$phrase'", true, parsePhoneConfirmation(phrase, timerChange))
        }
        for (phrase in listOf("no", "No.", "n", "Not now", "Cancel", "Deny", "Don't.", "Don\u2019t.", "Never mind!", "No, thanks.")) {
            assertEquals("expected deny for '$phrase'", false, parsePhoneConfirmation(phrase, timerChange))
        }
        for (phrase in listOf("", "   ", "Actually make it 10 minutes", "Yes, and set another one", "Start a 10 minute timer", "No, make it 3 minutes")) {
            assertNull("expected null for '$phrase'", parsePhoneConfirmation(phrase, timerChange))
        }
    }

    @Test fun `batch timer confirmation accepts batch approve verb`() {
        assertEquals(true, parsePhoneConfirmation("Start all", timerChange, batchSize = 2))
        assertNull(parsePhoneConfirmation("Start all", timerChange, batchSize = 1))
        assertEquals(false, parsePhoneConfirmation("Not now", timerChange, batchSize = 2))
    }

    @Test fun `cancel alarm card avoids bare cancel ambiguity`() {
        assertNull(parsePhoneConfirmation("cancel", cancelAlarmChange))
        assertNull(parsePhoneConfirmation("Cancel.", cancelAlarmChange))
        assertEquals(true, parsePhoneConfirmation("Cancel alarm", cancelAlarmChange))
        assertEquals(true, parsePhoneConfirmation("Yes", cancelAlarmChange))
        assertEquals(false, parsePhoneConfirmation("Not now", cancelAlarmChange))
    }

    @Test fun `a photo goes only from its card, never by a spoken or typed answer`() {
        val photo = PhoneChange(id = "chg-photo", kind = PhoneChange.Kind.SEND_PHOTO, photoId = "ph_1")
        for (phrase in listOf("yes", "ok", "Send", "Send it", "no", "Not now", "cancel")) {
            assertNull("expected null for '$phrase'", parsePhoneConfirmation(phrase, photo))
        }
    }

    @Test fun `approval card parses once session always deny and respects offered choices`() {
        val full = approval()
        assertEquals("once", parseApprovalConfirmation("Yes.", full))
        assertEquals("once", parseApprovalConfirmation("Once", full))
        assertEquals("session", parseApprovalConfirmation("This session", full))
        assertEquals("always", parseApprovalConfirmation("Always", full))
        assertEquals("deny", parseApprovalConfirmation("No", full))
        assertEquals("deny", parseApprovalConfirmation("Cancel", full))

        val restricted = approval(choices = listOf("once", "deny"))
        assertEquals("once", parseApprovalConfirmation("Yes", restricted))
        assertNull(parseApprovalConfirmation("Always", restricted))
        assertNull(parseApprovalConfirmation("This session", restricted))
        assertEquals("deny", parseApprovalConfirmation("Deny", restricted))

        val persistentOnly = approval(choices = listOf("always", "deny"))
        assertNull(parseApprovalConfirmation("Yes", persistentOnly))
        assertNull(parseApprovalConfirmation("ok", persistentOnly))
        assertEquals("always", parseApprovalConfirmation("Always", persistentOnly))
        assertEquals("deny", parseApprovalConfirmation("Deny", persistentOnly))

        val sessionOnly = approval(choices = listOf("session", "deny"))
        assertNull(parseApprovalConfirmation("Yes", sessionOnly))
        assertEquals("session", parseApprovalConfirmation("This session", sessionOnly))
        assertEquals("deny", parseApprovalConfirmation("No", sessionOnly))
    }

    @Test fun `matchAssistantConfirmation returns Stale on target drift or multi-card ambiguity`() {
        val prompt = PhoneChangePrompt(change = timerChange)
        val pending = approval()
        val phoneAnswers = mutableListOf<Boolean>()
        val approvalAnswers = mutableListOf<String>()

        // No expected key (e.g. keyboard submit when no single card is active) passes through.
        assertEquals(
            AssistantConfirmationOutcome.NotMatched,
            matchAssistantConfirmation(
                expectedKey = null,
                currentKey = null,
                hasMultipleConfirmations = false,
                raw = "Yes.",
                phoneBatch = listOf(prompt),
                pendingApproval = null,
                onPhoneAnswer = { _, ok -> phoneAnswers += ok },
                onApprovalAnswer = { _, choice -> approvalAnswers += choice; true },
            ),
        )

        // Card replaced or cleared before LaunchedEffect synced controller -> Stale (never leaks to chat).
        assertEquals(
            AssistantConfirmationOutcome.Stale,
            matchAssistantConfirmation(
                expectedKey = "p:chg-timer-1",
                currentKey = "p:chg-timer-2",
                hasMultipleConfirmations = false,
                raw = "Yes.",
                phoneBatch = listOf(prompt),
                pendingApproval = null,
                onPhoneAnswer = { _, ok -> phoneAnswers += ok },
                onApprovalAnswer = { _, choice -> approvalAnswers += choice; true },
            ),
        )

        // Second card appeared mid-capture -> Stale instead of leaking "Yes." to chat.
        assertEquals(
            AssistantConfirmationOutcome.Stale,
            matchAssistantConfirmation(
                expectedKey = "p:chg-timer-1",
                currentKey = null,
                hasMultipleConfirmations = true,
                raw = "Yes.",
                phoneBatch = listOf(prompt),
                pendingApproval = pending,
                onPhoneAnswer = { _, ok -> phoneAnswers += ok },
                onApprovalAnswer = { _, choice -> approvalAnswers += choice; true },
            ),
        )
        assertTrue(phoneAnswers.isEmpty())
        assertTrue(approvalAnswers.isEmpty())

        // Exact key match dispatches cleanly, and rejected approval reports Stale.
        assertEquals(
            AssistantConfirmationOutcome.Handled,
            matchAssistantConfirmation(
                expectedKey = "p:chg-timer-1",
                currentKey = "p:chg-timer-1",
                hasMultipleConfirmations = false,
                raw = "Yes.",
                phoneBatch = listOf(prompt),
                pendingApproval = null,
                onPhoneAnswer = { _, ok -> phoneAnswers += ok },
                onApprovalAnswer = { _, choice -> approvalAnswers += choice; true },
            ),
        )
        assertEquals(listOf(true), phoneAnswers)

        assertEquals(
            AssistantConfirmationOutcome.Stale,
            matchAssistantConfirmation(
                expectedKey = pending,
                currentKey = pending,
                hasMultipleConfirmations = false,
                raw = "Yes.",
                phoneBatch = emptyList(),
                pendingApproval = pending,
                onPhoneAnswer = { _, ok -> phoneAnswers += ok },
                onApprovalAnswer = { _, choice -> approvalAnswers += choice; false },
            ),
        )
        assertEquals(listOf("once"), approvalAnswers)
    }

    @Test fun `nextDraftConfirmationKey binds on draft start and never rebinds mid-draft to successor card`() {
        val first = approval().copy(requestId = "req-1")
        val second = approval().copy(requestId = "req-2", command = "rm -rf /")

        // Typing from empty binds to first card.
        var bound = nextDraftConfirmationKey("", "a", null, first)
        assertEquals(first, bound)

        // Second card replaces first mid-draft: bound key stays on first so submit is Stale.
        bound = nextDraftConfirmationKey("a", "always", bound, second)
        assertEquals(first, bound)
        var answered = false
        assertEquals(
            AssistantConfirmationOutcome.Stale,
            matchAssistantConfirmation(
                expectedKey = bound,
                currentKey = second,
                hasMultipleConfirmations = false,
                raw = "always",
                phoneBatch = emptyList(),
                pendingApproval = second,
                onPhoneAnswer = { _, _ -> answered = true },
                onApprovalAnswer = { _, _ -> answered = true; true },
            ),
        )
        assertFalse(answered)

        // Clearing the draft resets binding; typing fresh now binds to second.
        bound = nextDraftConfirmationKey("always", "", bound, second)
        assertNull(bound)
        bound = nextDraftConfirmationKey("", "y", bound, second)
        assertEquals(second, bound)

        // Typing started with no card stays unbound even if a card pops up before Send.
        var preCard = nextDraftConfirmationKey("", "y", null, null)
        assertNull(preCard)
        preCard = nextDraftConfirmationKey("y", "yes", preCard, second)
        assertNull(preCard)
    }
}
