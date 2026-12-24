package app.conduit.android.assistant

import app.conduit.android.data.tr
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangePrompt
import app.conduit.android.proto.Approval
import app.conduit.android.ui.PhoneChangeWording
import java.util.Locale

/** Result of matching spoken or typed text against the currently shown confirmation card. */
internal enum class AssistantConfirmationOutcome { NotMatched, Handled, Stale }

private val EDGE_PUNCT = Regex("^[\\p{P}\\s]+|[\\p{P}\\s]+$")
private val SPACES = Regex("\\s+")

private val AFFIRMATIVE = setOf(
    "y", "yes", "yeah", "yep", "yup", "ya", "ok", "okay", "sure",
    "confirm", "confirmed", "approve", "approved", "allow", "accept", "agree",
    "go ahead", "do it", "please do", "yes please", "yeah please", "sure thing", "sounds good",
)

private val NEGATIVE = setOf(
    "n", "no", "nope", "nah", "not now", "no thanks", "no thank you", "no way",
    "deny", "decline", "reject", "dismiss", "skip", "abort", "stop",
    "dont", "do not", "dont do it", "never mind", "nevermind", "forget it",
)

private fun normalize(text: String): String = text.trim()
    .replace(',', ' ')
    .replace("'", "").replace("\u2019", "")
    .replace(EDGE_PUNCT, "")
    .replace(SPACES, " ")
    .lowercase(Locale.ROOT)

/** Parses an unambiguous voice/keyboard confirm (`true`) or deny (`false`) for [change]; `null` passes through to chat. */
internal fun parsePhoneConfirmation(raw: String, change: PhoneChange, batchSize: Int = 1): Boolean? {
    if (PhoneChangeWording.answeredOnlyOnCard(change.kind)) return null
    val norm = normalize(raw)
    if (norm.isEmpty()) return null
    val verb = normalize(PhoneChangeWording.approveTitle(change))
    val batchVerb = if (batchSize > 1) normalize(PhoneChangeWording.batchApproveTitle(change.kind, batchSize).substringBefore('(').substringBefore('\uFF08')) else ""
    val extras = when (change.kind) {
        PhoneChange.Kind.SET_TIMER -> listOf("start timer", "start the timer", "set timer", "set the timer")
        PhoneChange.Kind.SET_ALARM -> listOf("set alarm", "set the alarm")
        PhoneChange.Kind.CANCEL_ALARM -> listOf("cancel the alarm", "cancel it")
        PhoneChange.Kind.COMPLETE_REMINDER -> if (change.fields.completed == false) emptyList() else listOf("done", "complete", "complete it")
        else -> emptyList()
    }
    if (norm in AFFIRMATIVE || (verb.isNotEmpty() && (norm == verb || norm == "$verb it")) || (batchVerb.isNotEmpty() && norm == batchVerb) || norm in extras) return true
    // Bare "cancel" on CANCEL_ALARM is ambiguous between confirming alarm cancellation and declining the card.
    return if (norm in NEGATIVE || norm == normalize(tr("Not now")) || (change.kind != PhoneChange.Kind.CANCEL_ALARM && norm == "cancel")) false else null
}

/** Parses an unambiguous approval choice (`"once"`, `"session"`, `"always"`, `"deny"`) allowed by [approval]. */
internal fun parseApprovalConfirmation(raw: String, approval: Approval): String? {
    val norm = normalize(raw)
    if (norm.isEmpty()) return null
    val offered = approval.choices
    fun allowed(choice: String) = offered == null || choice in offered
    return when (norm) {
        "once", "allow once", "approve once", "yes once", normalize(tr("Once")) -> "once".takeIf(::allowed)
        "session", "this session", "for this session", "allow session", "allow this session",
        "allow for this session", normalize(tr("This session")),
        -> "session".takeIf(::allowed)
        "always", "allow always", "always allow", normalize(tr("Always")) -> "always".takeIf(::allowed)
        "cancel", normalize(tr("Deny")), in NEGATIVE -> "deny".takeIf(::allowed)
        in AFFIRMATIVE -> "once".takeIf(::allowed)
        else -> null
    }
}

/** Dispatches spoken/typed confirmation input against the currently active card, marking stale target transitions. */
internal fun matchAssistantConfirmation(
    expectedKey: Any?,
    currentKey: Any?,
    hasMultipleConfirmations: Boolean,
    raw: String,
    phoneBatch: List<PhoneChangePrompt>,
    pendingApproval: Approval?,
    onPhoneAnswer: (List<PhoneChangePrompt>, Boolean) -> Unit,
    onApprovalAnswer: (Approval, String) -> Boolean,
): AssistantConfirmationOutcome {
    if (expectedKey == null) return AssistantConfirmationOutcome.NotMatched
    if (hasMultipleConfirmations || expectedKey != currentKey) return AssistantConfirmationOutcome.Stale
    return when {
        phoneBatch.isNotEmpty() -> {
            val ok = parsePhoneConfirmation(raw, phoneBatch.first().change, phoneBatch.size)
                ?: return AssistantConfirmationOutcome.NotMatched
            onPhoneAnswer(phoneBatch, ok)
            AssistantConfirmationOutcome.Handled
        }
        pendingApproval != null -> {
            val choice = parseApprovalConfirmation(raw, pendingApproval)
                ?: return AssistantConfirmationOutcome.NotMatched
            if (onApprovalAnswer(pendingApproval, choice)) AssistantConfirmationOutcome.Handled
            else AssistantConfirmationOutcome.Stale
        }
        else -> AssistantConfirmationOutcome.NotMatched
    }
}

/** Binds a keyboard draft to the confirmation card visible when typing starts, clearing when emptied. */
internal fun nextDraftConfirmationKey(
    previousDraft: String,
    nextDraft: String,
    boundKey: Any?,
    activeConfirmationKey: Any?,
): Any? = when {
    nextDraft.isBlank() -> null
    previousDraft.isBlank() -> activeConfirmationKey
    else -> boundKey
}
