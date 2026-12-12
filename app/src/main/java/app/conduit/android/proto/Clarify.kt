package app.conduit.android.proto

import app.conduit.android.data.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One choice a clarification offers (iOS `ClarifyChoice`,
 * `Conduit/Models/Models.swift:323`): the words shown and the value
 * `clarify.lock` takes.
 */
data class ClarifyChoice(val label: String, val value: String)

/** One question's state, as the card and its lock lifecycle read it. */
enum class ClarifyStatus { Pending, Submitting, Answered, Error, Expired }

/**
 * One question inside a clarification request. The current gateway sends
 * batches (`clarify { questions: [...] }`), each entry carrying its own
 * `qid`; the legacy scalar payload normalizes into a batch of exactly one.
 * [id] is the wire identity — it is what `clarify.lock` keys answers by.
 * [syntheticId] marks an id minted locally for a legacy scalar payload: it
 * must never ride the wire as `question_id`.
 */
data class ClarifyQuestion(
    val id: String,
    val text: String,
    val choices: List<ClarifyChoice> = emptyList(),
    val multiSelect: Boolean = false,
    val status: ClarifyStatus = ClarifyStatus.Pending,
    /** The accepted answer exactly as it travels the wire; multi-select is a JSON array string. */
    val answer: String? = null,
    val error: String? = null,
    val syntheticId: Boolean = false,
) {
    /** True when the question offers no choices and expects typed text. */
    val isFreeText: Boolean get() = choices.isEmpty()

    /** Whether this question can accept an answer or retry. */
    val isAnswerable: Boolean
        get() = status == ClarifyStatus.Pending || status == ClarifyStatus.Error

    /** Left blank: a form's field the user didn't fill in, which Hermes reads as skipped. */
    val isSkipped: Boolean
        get() = status == ClarifyStatus.Answered && answer?.isEmpty() == true

    /**
     * The accepted answer in display form. A multi-select wire answer is a
     * JSON array of chosen values, rendered back in choice order
     * (iOS `ClarifyQuestion.resolvedAnswer`).
     */
    val resolvedAnswer: String?
        get() {
            val raw = answer?.takeIf { it.isNotEmpty() } ?: return null
            if (!multiSelect) return raw
            val values = runCatching {
                (Json.parseToJsonElement(raw) as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            }.getOrNull() ?: return raw
            val selected = values.toSet()
            val labels = choices.filter { it.value in selected }.map { it.label }.toMutableList()
            // Values that matched no offered choice keep their wire order.
            values.filter { value -> choices.none { it.value == value } }.forEach { labels += it }
            return labels.joinToString(", ")
        }

    /**
     * A form field's answer from what the user filled in: the picked choice,
     * or the typed text; a multi-select's picks in choice order, with any
     * typed text after them. Empty when the field was left blank
     * (iOS `ClarifyQuestion.formAnswer`).
     */
    fun formAnswer(picked: Set<String>, typed: String): String {
        val text = typed.trim()
        val values = choices.map { it.value }.filter { it in picked }
        if (!multiSelect) return values.firstOrNull() ?: text
        val all = if (text.isEmpty()) values else values + text
        return if (all.isEmpty()) "" else multiSelectAnswer(all)
    }

    companion object {
        /** A multi-select submission as the JSON array string the gateway's batch parser accepts. */
        fun multiSelectAnswer(values: List<String>): String =
            JsonArray(values.map { JsonPrimitive(it) }).toString()

        /** True when [answer] already is the JSON array string a multi-select sends. */
        fun isMultiSelectAnswer(answer: String): Boolean =
            runCatching { Json.parseToJsonElement(answer) is JsonArray }.getOrDefault(false)
    }
}

/**
 * A clarification request: the gateway's `clarify` server request, keyed by
 * its request id. Answering is per question (`clarify.lock`); [status]
 * summarizes the request for the card header.
 */
data class ClarifyActivity(
    val requestId: String,
    val questions: List<ClarifyQuestion>,
    /**
     * Set when the gateway expired the request (`request.cancel` / an
     * expired `clarify.lock` outcome). A late answer can never make an
     * expired request appear successfully answered.
     */
    val isExpired: Boolean = false,
    val error: String? = null,
    /**
     * The turn that asked, on a session authority's `clarify.request` /
     * resume `prompts[]` (`session_pending_controls.py:41-53`): such a
     * request is one question answered with `clarify.respond
     * {session_id, execution_generation, prompt_id, answer}`. Null for the
     * TUI gateway's `clarify` server request.
     */
    val executionGeneration: Long? = null,
) {
    /** Request-level status, derived so a partially answered batch stays presentable. */
    val status: ClarifyStatus
        get() {
            if (isExpired || questions.any { it.status == ClarifyStatus.Expired }) return ClarifyStatus.Expired
            val statuses = questions.map { it.status }
            if (statuses.contains(ClarifyStatus.Submitting)) return ClarifyStatus.Submitting
            if (statuses.isNotEmpty() && statuses.all { it == ClarifyStatus.Answered }) return ClarifyStatus.Answered
            if (statuses.contains(ClarifyStatus.Pending)) return ClarifyStatus.Pending
            if (statuses.contains(ClarifyStatus.Error)) return ClarifyStatus.Error
            return ClarifyStatus.Pending
        }

    /** Whether any question is currently answerable (request-level expiry suppresses every sibling). */
    val needsAnswer: Boolean
        get() = !isExpired && questions.any { it.isAnswerable }

    /** Visible question text for the transcript row (iOS `displayQuestion`, `Models.swift:603`). */
    val displayQuestion: String
        get() = questions.joinToString("\n") { it.text }

    /** Whether the card is unresolved: a sending question must stay until its result is known. */
    val hasPendingDecision: Boolean
        get() = !isExpired && questions.any { it.isAnswerable || it.status == ClarifyStatus.Submitting }

    /** The card's user-facing state; a batch can run out while another question still accepts an answer. */
    val presentationStatus: ClarifyStatus
        get() {
            if (status != ClarifyStatus.Expired || !hasPendingDecision) return status
            if (questions.any { it.status == ClarifyStatus.Submitting }) return ClarifyStatus.Submitting
            if (questions.any { it.status == ClarifyStatus.Pending }) return ClarifyStatus.Pending
            if (questions.any { it.status == ClarifyStatus.Error }) return ClarifyStatus.Error
            return ClarifyStatus.Expired
        }

    /**
     * Several questions, at least one typed: shown as a form whose fields are
     * sent together, any of them left blank. A question on its own, or a
     * batch of choices only, keeps the card that answers each one.
     */
    val isForm: Boolean
        get() = questions.size > 1 && questions.any { it.isFreeText }

    /** Whether [question] may go back blank, which Hermes reads as skipped. */
    fun mayLeaveBlank(question: ClarifyQuestion): Boolean = isForm || !question.syntheticId

    /**
     * Whether the card offers Skip all: two or more open questions that may
     * go blank, or on a form one or more, since a form's field has no Skip
     * of its own.
     */
    val offersSkipAll: Boolean
        get() = questions.count { it.isAnswerable && mayLeaveBlank(it) } > if (isForm) 0 else 1

    companion object {
        /**
         * The notice an expired card carries (iOS `clarifyExpiredNotice`).
         * Only a timeout (no reason, or "timeout") may claim Hermes timed
         * out; an interrupt or a session closing must not.
         */
        fun expiredNotice(questionCount: Int, reason: String?): String {
            val many = questionCount > 1
            if (reason == null || reason == "timeout") {
                return if (many) {
                    tr("These questions are no longer active — Hermes timed them out and continued.")
                } else {
                    tr("This question is no longer active — Hermes timed it out and continued.")
                }
            }
            if (reason == "superseded") {
                return if (many) {
                    tr("You wrote a message instead, so Hermes stopped waiting for these questions.")
                } else {
                    tr("You wrote a message instead, so Hermes stopped waiting for this question.")
                }
            }
            if (reason == "answered_elsewhere" || reason == "resolved") {
                return if (many) tr("These questions were answered elsewhere.") else tr("This question was answered elsewhere.")
            }
            return if (many) tr("These questions are no longer active.") else tr("This question is no longer active.")
        }
    }
}

/** What `clarify.lock` answered (iOS `ClarifyResponseOutcome`). */
sealed interface ClarifyOutcome {
    /**
     * The answer was taken. [remaining] is the gateway's list of questions it
     * still waits on — an explicit empty list confirms completion, while an
     * omitted field carries no sibling information at all.
     */
    data class Accepted(val remaining: List<String>?) : ClarifyOutcome

    /** The gateway timed the request out server-side; the answer wasn't taken. */
    data object Expired : ClarifyOutcome

    /** The session authority's `already_resolved`: another surface answered first. */
    data object AnsweredElsewhere : ClarifyOutcome

    /** The turn that asked has ended (`stale_generation`): nothing waits any more. */
    data object Ended : ClarifyOutcome
}
