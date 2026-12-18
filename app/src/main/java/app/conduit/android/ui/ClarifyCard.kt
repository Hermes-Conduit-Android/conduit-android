package app.conduit.android.ui

import app.conduit.android.data.trf
import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.proto.ClarifyActivity
import app.conduit.android.proto.ClarifyChoice
import app.conduit.android.proto.ClarifyQuestion
import app.conduit.android.proto.ClarifyStatus
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu

// A clarification card, copied from iOS `ClarifyCard` and `ClarifyQuestionRow`
// (`Conduit/Views/ChatView.swift:4493` and `:4735`): one question answered
// with one tap, a free-text answer where the question offers none, a form of
// several fields sent together (any of them blank), multi-select with its
// confirm step, Skip / Skip all, and an expired question that keeps what was
// asked.

/** The card's status caption (iOS `ClarifyCard.statusTitle`). */
fun clarifyStatusTitle(status: ClarifyStatus): String = when (status) {
    ClarifyStatus.Pending -> tr("NEEDS YOUR INPUT")
    ClarifyStatus.Submitting -> tr("SENDING ANSWER")
    ClarifyStatus.Answered -> tr("ANSWERED")
    ClarifyStatus.Error -> tr("TRY AGAIN")
    ClarifyStatus.Expired -> tr("EXPIRED")
}

private fun clarifyStatusColor(status: ClarifyStatus): Color = when (status) {
    ClarifyStatus.Pending, ClarifyStatus.Submitting -> ConduitColors.Attention
    ClarifyStatus.Answered -> ConduitColors.Success
    ClarifyStatus.Error -> ConduitColors.Destructive
    ClarifyStatus.Expired -> ConduitColors.TextSecondary
}

/**
 * One clarification: the question (or the batch's summary) in the header and
 * every question's own controls under it.
 */
@Composable
fun ClarifyCard(
    clarify: ClarifyActivity,
    onAnswer: (questionId: String, answer: String) -> Unit,
    onSkip: (questionId: String) -> Unit,
    onSendForm: (Map<String, String>) -> Unit,
    onSkipAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayStatus = clarify.presentationStatus
    // Fields filled in and sent together (a form), while any of them still waits.
    val showsForm = clarify.isForm && clarify.hasPendingDecision
    val rowsShowTitles = clarify.questions.size > 1

    // Per-question draft state, keyed by the gateway qid: typed text and
    // in-progress picks. Picks buffer locally; an RPC fires only on that
    // question's confirm, or the form's Send.
    var customAnswers by remember(clarify.requestId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var selections by remember(clarify.requestId) { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }
    var ownAnswerFields by remember(clarify.requestId) { mutableStateOf<Set<String>>(emptySet()) }

    fun setCustom(questionId: String, text: String) {
        customAnswers = customAnswers + (questionId to text)
    }

    fun setSelection(questionId: String, values: Set<String>) {
        selections = selections + (questionId to values)
    }

    fun setOwnAnswer(questionId: String, typing: Boolean) {
        ownAnswerFields = if (typing) ownAnswerFields + questionId else ownAnswerFields - questionId
    }

    /** What each open field of a form holds, by qid; empty when left blank. */
    fun formAnswers(): Map<String, String> {
        val answers = mutableMapOf<String, String>()
        for (question in clarify.questions) {
            if (!question.isAnswerable) continue
            val typed = if (question.isFreeText || question.id in ownAnswerFields) {
                customAnswers[question.id].orEmpty()
            } else {
                ""
            }
            answers[question.id] = question.formAnswer(selections[question.id].orEmpty(), typed)
        }
        return answers
    }

    val answers = if (showsForm) formAnswers() else emptyMap()
    // A form sends once something in it is filled in, or once Hermes already
    // has an answer from it (a retry where only blanks are left), and not
    // while it is sending.
    val canSendForm = clarify.needsAnswer &&
        clarify.questions.none { it.status == ClarifyStatus.Submitting } &&
        (
            answers.values.any { it.isNotEmpty() } ||
                clarify.questions.any { it.status == ClarifyStatus.Answered && !it.isSkipped }
            )

    Surface(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(22.dp),
        color = ConduitColors.Accent.copy(alpha = 0.08f),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.HelpOutline,
                        contentDescription = null,
                        tint = ConduitColors.Attention,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = clarifyStatusTitle(displayStatus),
                        color = clarifyStatusColor(displayStatus),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp,
                    )
                    when {
                        displayStatus == ClarifyStatus.Submitting -> CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.5.dp,
                            color = ConduitColors.Attention,
                        )
                        displayStatus == ClarifyStatus.Answered &&
                            clarify.questions.any { it.answer != null } -> Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = ConduitColors.Success,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Text(
                    text = if (rowsShowTitles) {
                        trf("Hermes asked %s questions before it can continue", clarify.questions.size)
                    } else {
                        clarify.questions.firstOrNull()?.text.orEmpty()
                    },
                    color = ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                )
            }

            if (showsForm) {
                Text(
                    text = tr("Fill in what you know, and leave the rest blank."),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            clarify.questions.forEach { question ->
                ClarifyQuestionRow(
                    question = question,
                    showsTitle = rowsShowTitles,
                    isFormField = clarify.isForm,
                    customAnswer = customAnswers[question.id].orEmpty(),
                    onCustomAnswerChange = { setCustom(question.id, it) },
                    selection = selections[question.id].orEmpty(),
                    onSelectionChange = { setSelection(question.id, it) },
                    typesOwnAnswer = question.id in ownAnswerFields,
                    onTypesOwnAnswerChange = { setOwnAnswer(question.id, it) },
                    onSend = { onAnswer(question.id, it) },
                    onConfirmMultiSelect = { values ->
                        onAnswer(question.id, ClarifyQuestion.multiSelectAnswer(values))
                    },
                    onSkip = if (clarify.mayLeaveBlank(question)) ({ onSkip(question.id) }) else null,
                )
            }

            if (showsForm) {
                ClarifyActionButton(
                    label = tr("Send"),
                    icon = Icons.Filled.ArrowUpward,
                    enabled = canSendForm,
                    background = ConduitColors.Accent.copy(alpha = 0.14f),
                    foreground = ConduitColors.TextPrimary,
                    onClick = { onSendForm(answers) },
                )
            }

            if (clarify.offersSkipAll) {
                // Dismisses the questions still open in one tap; on a form,
                // ones with nothing filled in too, which Send can't.
                ClarifyActionButton(
                    label = tr("Skip all"),
                    icon = Icons.Filled.SkipNext,
                    enabled = true,
                    background = ConduitColors.overlay(0.06f),
                    foreground = ConduitColors.TextSecondary,
                    onClick = onSkipAll,
                )
            }

            clarify.error?.takeIf { it.isNotEmpty() }?.let { error ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.Error,
                        contentDescription = null,
                        tint = ConduitColors.Destructive,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(text = error, color = ConduitColors.Destructive, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** A full-width action inside the card (Send, Skip all): label left, icon right. */
@Composable
private fun ClarifyActionButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    background: Color,
    foreground: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = tr(label),
            color = if (enabled) foreground else foreground.copy(alpha = 0.45f),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.weight(1f))
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) foreground else foreground.copy(alpha = 0.45f),
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * One question inside a clarification card: single-choice buttons, genuine
 * multi-select toggles with a confirm step, or a free-text field. In a batch
 * each row draws its own box and title; a single-question card keeps the
 * flat layout (the card header already carries the question). A form's row
 * is a field instead, sent with the card's one Send.
 */
@Composable
private fun ClarifyQuestionRow(
    question: ClarifyQuestion,
    showsTitle: Boolean,
    isFormField: Boolean,
    customAnswer: String,
    onCustomAnswerChange: (String) -> Unit,
    selection: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    typesOwnAnswer: Boolean,
    onTypesOwnAnswerChange: (Boolean) -> Unit,
    onSend: (String) -> Unit,
    onConfirmMultiSelect: (List<String>) -> Unit,
    onSkip: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (showsTitle) {
                    Modifier.background(ConduitColors.overlay(0.04f), RoundedCornerShape(14.dp)).padding(12.dp)
                } else {
                    Modifier
                },
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showsTitle) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = question.text,
                    color = ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.weight(1f),
                )
                ClarifyQuestionStatusIcon(question)
            }
        }

        when (question.status) {
            ClarifyStatus.Answered -> AnsweredBlock(question)
            ClarifyStatus.Expired -> {
                Text(
                    text = tr("No longer active"),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                // What the question offered, kept once Hermes stops waiting.
                if (question.choices.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        question.choices.forEach { choice ->
                            Text(
                                text = "• ${choice.label.ifEmpty { choice.value }}",
                                color = ConduitColors.TextSecondary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
            ClarifyStatus.Submitting -> Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = ConduitColors.Attention,
                )
                Text(
                    text = tr("Locking your answer…"),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            ClarifyStatus.Pending, ClarifyStatus.Error -> {
                when {
                    isFormField -> FormField(
                        question = question,
                        customAnswer = customAnswer,
                        onCustomAnswerChange = onCustomAnswerChange,
                        selection = selection,
                        onSelectionChange = onSelectionChange,
                        typesOwnAnswer = typesOwnAnswer,
                        onTypesOwnAnswerChange = onTypesOwnAnswerChange,
                    )
                    question.multiSelect -> MultiSelectControls(
                        question = question,
                        selection = selection,
                        onSelectionChange = onSelectionChange,
                        customAnswer = customAnswer,
                        onCustomAnswerChange = onCustomAnswerChange,
                        onConfirm = onConfirmMultiSelect,
                        onSendCustom = onSend,
                    )
                    else -> SingleChoiceControls(
                        question = question,
                        customAnswer = customAnswer,
                        onCustomAnswerChange = onCustomAnswerChange,
                        onSend = onSend,
                    )
                }
                if (onSkip != null && !isFormField) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = question.isAnswerable, onClick = onSkip)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = ConduitColors.TextSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = tr("Skip"),
                            color = ConduitColors.TextSecondary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                question.error?.takeIf { it.isNotEmpty() }?.let { error ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Error,
                            contentDescription = null,
                            tint = ConduitColors.Destructive,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(text = error, color = ConduitColors.Destructive, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ClarifyQuestionStatusIcon(question: ClarifyQuestion) {
    when {
        question.status == ClarifyStatus.Answered && !question.isSkipped -> Icon(
            Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = ConduitColors.Success,
            modifier = Modifier.size(14.dp),
        )
        question.status == ClarifyStatus.Error -> Icon(
            Icons.Filled.Error,
            contentDescription = null,
            tint = ConduitColors.Destructive,
            modifier = Modifier.size(14.dp),
        )
        question.status == ClarifyStatus.Expired -> Icon(
            Icons.Filled.Schedule,
            contentDescription = null,
            tint = ConduitColors.TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}

/** An accepted answer, a field left blank ("Skipped"), or one answered elsewhere. */
@Composable
private fun AnsweredBlock(question: ClarifyQuestion) {
    if (question.isSkipped) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = tr("Skipped"),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            )
        }
        return
    }
    val answer = question.resolvedAnswer
    if (!answer.isNullOrEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(ConduitColors.Success.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = tr("YOUR ANSWER"),
                color = ConduitColors.Success,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp,
            )
            Text(text = answer, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        // Answered elsewhere (another surface took it first): settled, but
        // this device's text must not display as what Hermes received.
        Text(
            text = tr("Answered on another device"),
            color = ConduitColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** A form field: a text box for an open question, or a menu of choices that also takes the user's words. */
@Composable
private fun FormField(
    question: ClarifyQuestion,
    customAnswer: String,
    onCustomAnswerChange: (String) -> Unit,
    selection: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    typesOwnAnswer: Boolean,
    onTypesOwnAnswerChange: (Boolean) -> Unit,
) {
    if (question.isFreeText) {
        ClarifyTextField(
            value = customAnswer,
            onValueChange = onCustomAnswerChange,
            placeholder = tr("Type your answer…"),
            enabled = question.isAnswerable,
        )
        return
    }

    var menuOpen by remember(question.id) { mutableStateOf(false) }
    val parts = question.choices.filter { it.value in selection }.map { it.label }.toMutableList()
    if (typesOwnAnswer) parts += tr("Something else…")
    val menuTitle = if (parts.isEmpty()) tr("Choose") else parts.joinToString(", ")
    val hasPick = selection.isNotEmpty() || typesOwnAnswer

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ConduitColors.Accent.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
                .clickable(enabled = question.isAnswerable) { menuOpen = true }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tr(menuTitle),
                color = if (hasPick) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Icon(
                Icons.Filled.UnfoldMore,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
        ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            question.choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label.ifEmpty { choice.value }) },
                    trailingIcon = {
                        if (choice.value in selection) {
                            Icon(Icons.Filled.Check, contentDescription = null, tint = ConduitColors.Accent)
                        }
                    },
                    onClick = {
                        if (!question.multiSelect) {
                            menuOpen = false
                            onSelectionChange(setOf(choice.value))
                            onTypesOwnAnswerChange(false)
                        } else {
                            // Several picks in one go: the menu stays open.
                            onSelectionChange(
                                if (choice.value in selection) selection - choice.value else selection + choice.value,
                            )
                        }
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(tr("Something else…")) },
                trailingIcon = {
                    if (typesOwnAnswer) Icon(Icons.Filled.Check, contentDescription = null, tint = ConduitColors.Accent)
                },
                onClick = {
                    menuOpen = false
                    if (!question.multiSelect) onSelectionChange(emptySet())
                    onTypesOwnAnswerChange(!typesOwnAnswer)
                },
            )
            if (hasPick) {
                DropdownMenuItem(
                    text = { Text(tr("Leave blank")) },
                    onClick = {
                        menuOpen = false
                        onSelectionChange(emptySet())
                        onTypesOwnAnswerChange(false)
                        onCustomAnswerChange("")
                    },
                )
            }
        }
    }

    if (typesOwnAnswer) {
        ClarifyTextField(
            value = customAnswer,
            onValueChange = onCustomAnswerChange,
            placeholder = tr("Type your answer…"),
            enabled = question.isAnswerable,
        )
    }
}

/** A single-choice question: one button per choice, then a free-text answer. */
@Composable
private fun SingleChoiceControls(
    question: ClarifyQuestion,
    customAnswer: String,
    onCustomAnswerChange: (String) -> Unit,
    onSend: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        question.choices.forEach { choice ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ConduitColors.Accent.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
                    .clickable(enabled = question.isAnswerable) { onSend(choice.value) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = choice.label.ifEmpty { choice.value },
                    color = ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = ConduitColors.TextPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ConduitColors.overlay(0.05f), RoundedCornerShape(14.dp))
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ClarifyTextField(
                value = customAnswer,
                onValueChange = onCustomAnswerChange,
                placeholder = if (question.choices.isEmpty()) tr("Type your answer…") else tr("Something else…"),
                enabled = question.isAnswerable,
                modifier = Modifier.weight(1f),
                onSubmit = { onSubmitAnswer(customAnswer, question.isAnswerable, onSend) },
            )
            ClarifySendButton(
                enabled = question.isAnswerable && customAnswer.isNotBlank(),
                onClick = { onSubmitAnswer(customAnswer, question.isAnswerable, onSend) },
            )
        }
    }
}

/** A multi-select question: checkable choices with a confirm step, and a custom answer. */
@Composable
private fun MultiSelectControls(
    question: ClarifyQuestion,
    selection: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    customAnswer: String,
    onCustomAnswerChange: (String) -> Unit,
    onConfirm: (List<String>) -> Unit,
    onSendCustom: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        question.choices.forEach { choice: ClarifyChoice ->
            val picked = choice.value in selection
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        ConduitColors.Accent.copy(alpha = if (picked) 0.2f else 0.12f),
                        RoundedCornerShape(14.dp),
                    )
                    .clickable(enabled = question.isAnswerable) {
                        onSelectionChange(
                            if (picked) selection - choice.value else selection + choice.value,
                        )
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    if (picked) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (picked) ConduitColors.Attention else ConduitColors.TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = choice.label.ifEmpty { choice.value },
                    color = ConduitColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        ClarifyActionButton(
            label = if (selection.isEmpty()) tr("Select to confirm") else trf("Confirm %s selected", selection.size),
            icon = Icons.Filled.ArrowUpward,
            enabled = selection.isNotEmpty() && question.isAnswerable,
            background = ConduitColors.Accent.copy(alpha = 0.14f),
            foreground = ConduitColors.TextPrimary,
            onClick = {
                // Preserve the gateway's choice order rather than selection order.
                onConfirm(question.choices.filter { it.value in selection }.map { it.value })
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ConduitColors.overlay(0.05f), RoundedCornerShape(14.dp))
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ClarifyTextField(
                value = customAnswer,
                onValueChange = onCustomAnswerChange,
                placeholder = tr("Or type a custom answer…"),
                enabled = question.isAnswerable,
                modifier = Modifier.weight(1f),
                onSubmit = { onSubmitAnswer(customAnswer, question.isAnswerable, onSendCustom) },
            )
            ClarifySendButton(
                enabled = question.isAnswerable && customAnswer.isNotBlank(),
                onClick = { onSubmitAnswer(customAnswer, question.isAnswerable, onSendCustom) },
            )
        }
    }
}

private fun onSubmitAnswer(answer: String, enabled: Boolean, onSend: (String) -> Unit) {
    val trimmed = answer.trim()
    if (!enabled || trimmed.isEmpty()) return
    onSend(trimmed)
}

@Composable
private fun ClarifyTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onSubmit: (() -> Unit)? = null,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        placeholder = {
            Text(
                text = tr(placeholder),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
        shape = RoundedCornerShape(14.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            cursorColor = ConduitColors.Accent,
        ),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { onSubmit?.invoke() }),
        minLines = 1,
        maxLines = 4,
        modifier = modifier.fillMaxWidth().noAutofill(),
    )
}

/** A 36 pt orange circle with the up arrow (iOS `Send answer`). */
@Composable
private fun ClarifySendButton(enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(
                if (enabled) ConduitColors.Attention else ConduitColors.Attention.copy(alpha = 0.45f),
                CircleShape,
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.ArrowUpward,
            contentDescription = tr("Send answer"),
            tint = Color.White,
            modifier = Modifier.size(16.dp),
        )
    }
}
