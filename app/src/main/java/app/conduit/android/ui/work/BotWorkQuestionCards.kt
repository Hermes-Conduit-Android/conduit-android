package app.conduit.android.ui.work

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.BotQuestionAnswer
import app.conduit.android.data.BotWorkCoordination
import app.conduit.android.data.BotWorkLook
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.tabularNumbers
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.rememberReduceMotion

/** Pure layout & presentation rules for coordination questions (matches iOS `BotQuestionAnswerButtons`). */
object BotQuestionCardLogic {
    const val SIDE_BY_SIDE_CHOICE_MAX_CHARS: Int = 18

    /** Two short choices (each <= 18 chars) sit side by side unless accessibility text size is active. */
    fun shouldPlaceChoicesSideBySide(
        choices: List<String>,
        isAccessibilityScale: Boolean,
    ): Boolean = choices.size == 2 &&
        !isAccessibilityScale &&
        choices.all { it.length <= SIDE_BY_SIDE_CHOICE_MAX_CHARS }

    /** State text shown on a question card only while `goingAhead` is true. */
    fun goingAheadCaption(question: BotWorkCoordination.CoordinationItem): String? =
        if (question.goingAhead) question.stateText else null

    /** Maps a coordination item kind to its icon (matches iOS `BotWorkWhySheet.symbol`). */
    fun coordinationIcon(kind: BotWorkCoordination.Kind): ImageVector = when (kind) {
        BotWorkCoordination.Kind.FLAG -> Icons.Rounded.Visibility
        BotWorkCoordination.Kind.SENT -> Icons.AutoMirrored.Rounded.Send
        BotWorkCoordination.Kind.PROPOSAL -> Icons.Rounded.QuestionAnswer
    }
}

/**
 * A question the bot asked the user and waits on past its turn, shown in the "Asked you" section
 * of the Work panel (matches iOS `BotWorkQuestionCard`).
 */
@Composable
fun BotWorkQuestionCard(
    question: BotWorkCoordination.CoordinationItem,
    isActing: Boolean,
    isConnected: Boolean,
    onAnswer: (BotQuestionAnswer) -> Unit,
    onWhy: () -> Unit,
    modifier: Modifier = Modifier,
    nowSeconds: Double = System.currentTimeMillis() / 1000.0,
) {
    val view = LocalView.current
    val enabled = !isActing && isConnected
    val shape = RoundedCornerShape(ConduitRadius.SettingsCard)
    val timeText = remember(question.at, nowSeconds) {
        BotWorkLook.relativeTime(question.at, nowSeconds)
    }
    val renderedBody = rememberWorkInlineMarkdown(question.text, ConduitColors.TextPrimary)
    val goingAhead = remember(question) { BotQuestionCardLogic.goingAheadCaption(question) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(WorkPalette.Orange.copy(alpha = 0.09f), shape)
            .border(1.dp, WorkPalette.Orange.copy(alpha = 0.32f), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) {
                    Haptics.tap(view)
                    onWhy()
                }
                .semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = question.headline,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = WorkPalette.Orange,
                    modifier = Modifier.weight(1f),
                )
                if (timeText.isNotEmpty()) {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                        color = ConduitColors.TextTertiary,
                        maxLines = 1,
                    )
                }
            }
            if (question.title.isNotEmpty()) {
                Text(
                    text = question.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = ConduitColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = renderedBody,
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextPrimary,
            )
        }

        if (!goingAhead.isNullOrEmpty()) {
            Text(
                text = goingAhead,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextSecondary,
            )
        }

        if (question.answersInWords) {
            Text(
                text = tr("Answer it in its chat, in your own words."),
                style = MaterialTheme.typography.labelMedium,
                color = ConduitColors.TextSecondary,
            )
        } else {
            BotQuestionAnswerButtons(
                question = question,
                enabled = enabled,
                onAnswer = onAnswer,
            )
        }

        if (question.canDismiss) {
            BotQuestionDismissButton(
                enabled = enabled,
                onDismiss = { onAnswer(BotQuestionAnswer.Dismiss) },
            )
        }
    }
}

/**
 * Approve/Decline or choice buttons for a coordination question, placing two short choices
 * (`<= 18` chars each) side by side and stacking more or longer choices (matches iOS
 * `BotQuestionAnswerButtons`). The recommended choice is filled orange.
 */
@Composable
fun BotQuestionAnswerButtons(
    question: BotWorkCoordination.CoordinationItem,
    enabled: Boolean,
    onAnswer: (BotQuestionAnswer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isAccessibilityScale = LocalDensity.current.fontScale >= ACCESSIBILITY_FONT_SCALE_THRESHOLD

    if (question.choices.isEmpty()) {
        if (isAccessibilityScale) {
            Column(
                modifier = modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuestionChoiceButton(
                    title = tr("Approve"),
                    filled = true,
                    enabled = enabled,
                    onClick = { onAnswer(BotQuestionAnswer.Approve) },
                    modifier = Modifier.fillMaxWidth(),
                )
                QuestionChoiceButton(
                    title = tr("Decline"),
                    filled = false,
                    enabled = enabled,
                    onClick = { onAnswer(BotQuestionAnswer.Decline) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuestionChoiceButton(
                    title = tr("Approve"),
                    filled = true,
                    enabled = enabled,
                    onClick = { onAnswer(BotQuestionAnswer.Approve) },
                    modifier = Modifier.weight(1f),
                )
                QuestionChoiceButton(
                    title = tr("Decline"),
                    filled = false,
                    enabled = enabled,
                    onClick = { onAnswer(BotQuestionAnswer.Decline) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    } else {
        val sideBySide = BotQuestionCardLogic.shouldPlaceChoicesSideBySide(
            choices = question.choices,
            isAccessibilityScale = isAccessibilityScale,
        )
        if (sideBySide) {
            Row(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                question.choices.forEach { choice ->
                    val recommended = choice == question.recommended
                    QuestionChoiceButton(
                        title = choice,
                        filled = recommended,
                        enabled = enabled,
                        onClick = { onAnswer(BotQuestionAnswer.Choice(choice)) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            Column(
                modifier = modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                question.choices.forEach { choice ->
                    val recommended = choice == question.recommended
                    QuestionChoiceButton(
                        title = choice,
                        filled = recommended,
                        enabled = enabled,
                        onClick = { onAnswer(BotQuestionAnswer.Choice(choice)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun QuestionChoiceButton(
    title: String,
    filled: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val shape = RoundedCornerShape(16.dp)
    val bg = if (filled) WorkPalette.Orange else ConduitColors.overlay(0.08f)
    val fg = if (filled) WorkPalette.OnOrange else ConduitColors.TextPrimary
    val reduceMotion = rememberReduceMotion()
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.45f)
            .defaultMinSize(minHeight = 44.dp)
            .conduitPressable(
                interactionSource = interactionSource,
                enabled = enabled,
                reduceMotion = reduceMotion,
            )
            .clip(shape)
            .background(bg, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = fg.copy(alpha = 0.16f)),
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    Haptics.tap(view)
                    onClick()
                },
            )
            .padding(horizontal = 10.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Dismiss button below a question's answer buttons that removes the question without fabricating
 * an answer (matches iOS `BotQuestionDismissButton`).
 */
@Composable
fun BotQuestionDismissButton(
    enabled: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .defaultMinSize(minHeight = 44.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    Haptics.tap(view)
                    onDismiss()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tr("Dismiss question"),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Normal,
            color = ConduitColors.TextSecondary,
        )
    }
}

/**
 * Modal bottom sheet explaining why a Bot Chat took a coordination action: full text, state,
 * answer, and the `why[]` evidence ledger with exact `saidBy` labels (matches iOS `BotWorkWhySheet`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotWorkWhySheet(
    item: BotWorkCoordination.CoordinationItem,
    botName: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    nowSeconds: Double = System.currentTimeMillis() / 1000.0,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val timeText = remember(item.at, nowSeconds) { BotWorkLook.relativeTime(item.at, nowSeconds) }
    val caption = remember(item, botName) { item.whyCaption(botName) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ConduitColors.Surface,
        contentColor = ConduitColors.TextPrimary,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            ConduitSheetHeader(
                title = item.headline,
                onDismiss = onDismiss,
                dismissLabel = tr("Done"),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (item.title.isNotEmpty()) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = ConduitColors.TextSecondary,
                            )
                        }
                        SelectionContainer {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodyLarge,
                                color = ConduitColors.TextPrimary,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item.stateText?.let { state ->
                                Text(
                                    text = state,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ConduitColors.TextSecondary,
                                )
                            }
                            if (timeText.isNotEmpty()) {
                                Text(
                                    text = timeText,
                                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                    color = ConduitColors.TextSecondary,
                                )
                            }
                        }
                        if (item.answer.isNotEmpty()) {
                            SelectionContainer {
                                Text(
                                    text = item.answer,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ConduitColors.TextSecondary,
                                )
                            }
                        }
                    }
                }

                if (item.why.isNotEmpty()) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.FormatListBulleted,
                            contentDescription = null,
                            tint = ConduitColors.Accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = tr("What was behind it"),
                            style = MaterialTheme.typography.labelLarge,
                            color = ConduitColors.TextSecondary,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    if (!caption.isNullOrEmpty()) {
                        Text(
                            text = caption,
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    item.why.forEach { line ->
                        val lineTime = remember(line.at, nowSeconds) {
                            BotWorkLook.relativeTime(line.at, nowSeconds)
                        }
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = line.saidBy,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ConduitColors.TextSecondary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (lineTime.isNotEmpty()) {
                                        Text(
                                            text = lineTime,
                                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                            color = ConduitColors.TextSecondary,
                                        )
                                    }
                                }
                                SelectionContainer {
                                    Text(
                                        text = line.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ConduitColors.TextPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Open question pinned over the open chat's transcript (oldest first), with an optional
 * `"%s more waiting"` badge when additional questions are queued behind it
 * (matches iOS `ChatAskedQuestionBar`).
 */
@Composable
fun ChatAskedQuestionBar(
    questions: List<BotWorkCoordination.CoordinationItem>,
    isActing: Boolean,
    isConnected: Boolean,
    refusal: String?,
    onAnswer: (BotWorkCoordination.CoordinationItem, BotQuestionAnswer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val question = questions.firstOrNull() ?: return
    val enabled = !isActing && isConnected
    val shape = RoundedCornerShape(18.dp)
    val renderedBody = rememberWorkInlineMarkdown(question.text, ConduitColors.TextPrimary)
    val goingAhead = remember(question) { BotQuestionCardLogic.goingAheadCaption(question) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .clip(shape)
            .background(ConduitColors.Background, shape)
            .background(WorkPalette.Orange.copy(alpha = 0.09f), shape)
            .border(1.dp, WorkPalette.Orange.copy(alpha = 0.32f), shape)
            .padding(12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = question.headline,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = WorkPalette.Orange,
                    modifier = Modifier.weight(1f),
                )
                if (questions.size > 1) {
                    Text(
                        text = trf("%s more waiting", questions.size - 1),
                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                        color = ConduitColors.TextSecondary,
                        maxLines = 1,
                    )
                }
            }

            Text(
                text = renderedBody,
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextPrimary,
            )

            if (!goingAhead.isNullOrEmpty()) {
                Text(
                    text = goingAhead,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = ConduitColors.TextSecondary,
                )
            }

            if (question.answersInWords) {
                Text(
                    text = tr("Answer it below, in your own words."),
                    style = MaterialTheme.typography.labelMedium,
                    color = ConduitColors.TextSecondary,
                )
            } else {
                BotQuestionAnswerButtons(
                    question = question,
                    enabled = enabled,
                    onAnswer = { given -> onAnswer(question, given) },
                )
            }

            if (question.canDismiss) {
                BotQuestionDismissButton(
                    enabled = enabled,
                    onDismiss = { onAnswer(question, BotQuestionAnswer.Dismiss) },
                )
            }

            if (!refusal.isNullOrEmpty()) {
                Text(
                    text = refusal,
                    style = MaterialTheme.typography.labelMedium,
                    color = WorkPalette.Red,
                )
            }
        }
    }
}
