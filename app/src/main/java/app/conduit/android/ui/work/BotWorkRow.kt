package app.conduit.android.ui.work

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.BotWorkAction
import app.conduit.android.data.BotWorkApproval
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkKind
import app.conduit.android.data.BotWorkLook
import app.conduit.android.data.BotWorkManageAction
import app.conduit.android.data.BotWorkModelSpec
import app.conduit.android.data.BotWorkPlan
import app.conduit.android.data.BotWorkPlanItem
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.ConduitCodeTextStyle
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.orbs.ConduitOrb
import app.conduit.android.ui.orbs.OrbState
import app.conduit.android.ui.render.InlineMarkdownPalette
import app.conduit.android.ui.render.InlineMarkdownParser
import app.conduit.android.ui.tabularNumbers
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.conduitMenuItemColors
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.rememberReduceMotion
import kotlinx.coroutines.launch
import kotlin.math.max

/** Semantic colors for workstream states, tuned for dark and light modes. */
internal object WorkPalette {
    val Orange: Color get() = ConduitColors.Attention
    val OnOrange: Color get() = if (AppearanceSettings.isDark) Color.Black.copy(alpha = 0.85f) else Color.White
    val Blue: Color get() = ConduitColors.AuraText
    val Green: Color get() = ConduitColors.Success
    val Red: Color get() = ConduitColors.Destructive
    val Purple: Color get() = ConduitColors.Voice
    val Secondary: Color get() = ConduitColors.TextSecondary

    fun colorFor(tone: BotWorkLook.Tone): Color = when (tone) {
        BotWorkLook.Tone.ORANGE -> Orange
        BotWorkLook.Tone.RED -> Red
        BotWorkLook.Tone.GREEN -> Green
        BotWorkLook.Tone.BLUE -> Blue
        BotWorkLook.Tone.SECONDARY -> Secondary
    }

    fun iconFor(icon: BotWorkLook.Icon): ImageVector = when (icon) {
        BotWorkLook.Icon.ARCHIVE -> Icons.Rounded.Archive
        BotWorkLook.Icon.DISPLAY -> Icons.Rounded.DesktopWindows
        BotWorkLook.Icon.EXCLAMATION -> Icons.Rounded.PriorityHigh
        BotWorkLook.Icon.CROSS -> Icons.Rounded.Close
        BotWorkLook.Icon.CHECKMARK -> Icons.Rounded.Check
        BotWorkLook.Icon.STOP -> Icons.Rounded.Stop
        BotWorkLook.Icon.HOURGLASS -> Icons.Rounded.HourglassTop
        BotWorkLook.Icon.WORKING -> Icons.Rounded.RadioButtonChecked
        BotWorkLook.Icon.CIRCLE -> Icons.Rounded.RadioButtonUnchecked
    }
}

/** Font scale threshold matching iOS `dynamicTypeSize.isAccessibilitySize`. */
internal const val ACCESSIBILITY_FONT_SCALE_THRESHOLD: Float = 1.5f

/**
 * Reveals hidden, bidirectional-override, format, private-use, unassigned, and stacked
 * combining-mark characters in approval text (`<U+XXXX>`), matching iOS `ApprovalDisplayText`.
 */
object ApprovalTextReveal {
    const val MAX_COMBINING_MARKS: Int = 3

    fun revealingHidden(text: String): String {
        if (text.isEmpty()) return text
        val codePoints = ArrayList<Int>(text.length)
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            codePoints.add(cp)
            offset += Character.charCount(cp)
        }
        val out = StringBuilder(text.length)
        var marks = 0
        for (index in codePoints.indices) {
            val cp = codePoints[index]
            val prev = if (index > 0) codePoints[index - 1] else null
            val next = if (index + 1 < codePoints.size) codePoints[index + 1] else null
            if (isHidden(cp, previous = prev, next = next)) {
                out.append(escaped(cp))
                marks = 0
                continue
            }
            when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK,
                Character.COMBINING_SPACING_MARK,
                Character.ENCLOSING_MARK,
                -> {
                    marks += 1
                    if (marks > MAX_COMBINING_MARKS) {
                        out.append(escaped(cp))
                        continue
                    }
                }
                else -> marks = 0
            }
            out.appendCodePoint(cp)
        }
        return out.toString()
    }

    private fun isHidden(cp: Int, previous: Int?, next: Int?): Boolean {
        when (cp) {
            0x09, 0x0A -> return false
            0x0D -> return next != 0x0A
            0x200D -> {
                if (previous == null || next == null) return true
                return !(isPictographLike(previous) && isPictographLike(next))
            }
        }
        return when (Character.getType(cp).toByte()) {
            Character.CONTROL,
            Character.FORMAT,
            Character.PRIVATE_USE,
            Character.UNASSIGNED,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE,
            -> true
            else -> false
        }
    }

    internal fun escaped(cp: Int): String {
        val hex = cp.toString(16).uppercase()
        val pad = max(0, 4 - hex.length)
        return buildString(hex.length + pad + 4) {
            append("<U+")
            repeat(pad) { append('0') }
            append(hex)
            append('>')
        }
    }

    private fun isPictographLike(cp: Int): Boolean {
        if (cp == 0xFE0F) return true
        // Fitzpatrick skin-tone modifiers (U+1F3FB..U+1F3FF) and emoji/pictograph blocks.
        if (cp in 0x1F3FB..0x1F3FF) return true
        if (cp in 0x1F000..0x1FAFF) return true
        if (cp in 0x2600..0x27BF) return true
        if (cp in 0x2300..0x23FF) return true
        if (cp in 0x2B00..0x2BFF) return true
        if (cp == 0x200D) return false
        return Character.getType(cp).toByte() == Character.OTHER_SYMBOL && cp > 0xFF
    }
}

/**
 * Tidies model Markdown for compact Work panel snippets (strips leading ATX `#` headings
 * and normalizes bullet prefixes to `• `, matching iOS `BotWorkLook.rendered`).
 */
object BotWorkTextRender {
    private val HEADING_PREFIX = Regex("""^\s{0,3}#{1,6}\s+""")
    private val BULLET_PREFIX = Regex("""^\s*[-*+]\s+""")

    fun tidyMarkdown(text: String): String {
        if (text.isBlank()) return ""
        return text.replace("\r\n", "\n")
            .split('\n')
            .joinToString("\n") { raw ->
                val withoutHeading = HEADING_PREFIX.replaceFirst(raw, "")
                BULLET_PREFIX.replaceFirst(withoutHeading, "• ")
            }
            .trim()
    }

    // Hermes cuts a long preview with "...", which can leave its last link or marks open.
    private val CUT_OPEN = Regex("""(?<!\S)(?:\*{1,3}|__|~~|`)++(?=\S)|\[([^\[\]]+)]\(\S*$""")
    private val PLAIN = Color.Unspecified.let { InlineMarkdownPalette(it, it, it, it, it) }

    /** Plain-text single-line preview: Markdown marks dropped, code and identifiers kept (iOS `PreviewText.plain`). */
    fun plainPreview(text: String): String {
        val line = tidyMarkdown(text).replace(Regex("""\s+"""), " ")
        val code = mutableListOf<IntRange>()
        val plain = InlineMarkdownParser.parse(line, PLAIN, code).text.replace('\n', ' ')
        if (!plain.endsWith("...")) return plain.trim()
        return CUT_OPEN.replace(plain) { cut ->
            if (code.any { cut.range.first in it }) cut.value else cut.groups[1]?.let { "${it.value}..." }.orEmpty()
        }
    }
}

@Composable
internal fun rememberWorkInlineMarkdown(
    text: String,
    textColor: Color = ConduitColors.TextPrimary,
): AnnotatedString {
    val isDark = AppearanceSettings.isDark
    val accent = ConduitColors.Accent
    val attention = ConduitColors.Attention
    return remember(text, textColor, isDark, accent, attention) {
        val tidy = BotWorkTextRender.tidyMarkdown(text)
        if (tidy.isEmpty()) {
            AnnotatedString("")
        } else {
            val palette = InlineMarkdownPalette.create(
                textColor = textColor,
                accentColor = accent,
                attentionColor = attention,
                isDark = isDark,
                usesAccentSurface = false,
                inlineCodeFontSize = 13.sp,
            )
            InlineMarkdownParser.parse(tidy, palette)
        }
    }
}

/** Pure UI decision helpers for [BotWorkRow], kept pure-Kotlin for unit testing. */
object BotWorkRowLogic {
    val CONTROL_ORDER: List<BotWorkAction> = listOf(
        BotWorkAction.CHECK,
        BotWorkAction.CONTINUE,
        BotWorkAction.STOP,
    )

    val HANDOVER_ORDER: List<BotWorkManageAction> = listOf(
        BotWorkManageAction.LEAVE_ALONE,
        BotWorkManageAction.COORDINATE,
    )

    fun controlActions(item: BotWorkItem): List<BotWorkAction> =
        if (item.kind == BotWorkKind.WORKSTREAM) {
            CONTROL_ORDER.filter { item.canAct(it) }
        } else {
            emptyList()
        }

    fun isProminentControl(action: BotWorkAction, controls: List<BotWorkAction>): Boolean =
        action == controls.firstOrNull() && action != BotWorkAction.STOP

    fun handOverAction(item: BotWorkItem): BotWorkManageAction? =
        if (item.kind == BotWorkKind.WORKSTREAM) {
            HANDOVER_ORDER.firstOrNull { item.canManage(it) }
        } else {
            null
        }

    fun tapOpensChat(item: BotWorkItem): Boolean =
        item.kind == BotWorkKind.WORKSTREAM && item.sessionId.isNotEmpty()

    fun offersChatClosed(item: BotWorkItem): Boolean =
        item.needsYou &&
            item.approval == null &&
            item.screenAsk.isEmpty() &&
            item.kind == BotWorkKind.WORKSTREAM &&
            item.sessionId.isNotEmpty()

    fun showsApprovalBox(item: BotWorkItem): Boolean =
        item.status == "needs_you" &&
            !item.isClosed &&
            item.kind == BotWorkKind.WORKSTREAM &&
            item.sessionId.isNotEmpty() &&
            item.approval != null

    fun showsScreenBox(item: BotWorkItem): Boolean =
        !item.isClosed &&
            item.kind == BotWorkKind.WORKSTREAM &&
            (item.screenAsk.isNotEmpty() || item.screen.isNotEmpty())

    fun leadingSwipeAction(item: BotWorkItem): BotWorkManageAction? = when {
        item.canManage(BotWorkManageAction.PIN) -> BotWorkManageAction.PIN
        item.canManage(BotWorkManageAction.UNPIN) -> BotWorkManageAction.UNPIN
        else -> null
    }

    fun trailingSwipeAction(item: BotWorkItem): BotWorkManageAction? = when {
        item.canManage(BotWorkManageAction.RESOLVE) -> BotWorkManageAction.RESOLVE
        item.canManage(BotWorkManageAction.REOPEN) -> BotWorkManageAction.REOPEN
        else -> null
    }

    fun showsSubtitle(expanded: Boolean, subtitle: String, statusText: String): Boolean =
        expanded || subtitle != statusText

    fun formatModelDisplay(model: BotWorkModelSpec): String {
        val parts = buildList {
            if (model.model.isNotEmpty()) add(model.model)
            if (model.provider.isNotEmpty()) add(model.provider)
            if (model.reasoningEffort.isNotEmpty()) add(model.reasoningEffort)
        }
        return parts.joinToString(" · ")
    }

    /**
     * Computes per-item widths when placing [idealWidths] side by side inside [availableWidth]
     * with [spacingPx] gaps, returning `null` when they do not fit on a single row and should
     * stack vertically instead (matches iOS `FittedRowOrStack.rowWidths`).
     */
    fun computeFittedRowWidths(
        availableWidth: Int,
        idealWidths: List<Int>,
        spacingPx: Int,
    ): List<Int>? {
        if (idealWidths.isEmpty() || availableWidth <= 0) return null
        val gaps = spacingPx * (idealWidths.size - 1)
        val totalIdeal = idealWidths.sum()
        val room = availableWidth - gaps - totalIdeal
        if (room < 0) return null
        val baseExtra = room / idealWidths.size
        var remainder = room % idealWidths.size
        return idealWidths.map { w ->
            val bonus = if (remainder > 0) {
                remainder -= 1
                1
            } else {
                0
            }
            w + baseExtra + bonus
        }
    }
}

/**
 * Places children in one horizontal row when all labels fit on one line (giving each child its
 * ideal width plus an equal share of remaining width), or stacks them vertically when they would
 * clip or wrap (matches iOS `FittedRowOrStack`).
 */
@Composable
fun FittedRowOrStack(
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    forceStack: Boolean = false,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(0, 0) {}
        }
        val spacingPx = spacing.roundToPx()
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity

        val rowWidths = if (!forceStack && maxWidth != Constraints.Infinity) {
            val ideals = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
            BotWorkRowLogic.computeFittedRowWidths(maxWidth, ideals, spacingPx)
        } else {
            null
        }

        if (rowWidths != null) {
            val placeables = measurables.zip(rowWidths).map { (measurable, width) ->
                measurable.measure(
                    constraints.copy(minWidth = width, maxWidth = width, minHeight = 0),
                )
            }
            val height = placeables.maxOf { it.height }
            val aligned = measurables.zip(rowWidths).mapIndexed { index, (measurable, width) ->
                if (placeables[index].height == height) {
                    placeables[index]
                } else {
                    measurable.measure(
                        constraints.copy(
                            minWidth = width,
                            maxWidth = width,
                            minHeight = height,
                            maxHeight = height,
                        ),
                    )
                }
            }
            layout(maxWidth, height) {
                var x = 0
                aligned.forEachIndexed { index, placeable ->
                    placeable.placeRelative(x, 0)
                    x += placeable.width + if (index < aligned.lastIndex) spacingPx else 0
                }
            }
        } else {
            val childConstraints = if (maxWidth != Constraints.Infinity) {
                constraints.copy(minWidth = maxWidth, maxWidth = maxWidth, minHeight = 0)
            } else {
                constraints.copy(minHeight = 0)
            }
            val placeables = measurables.map { it.measure(childConstraints) }
            val totalHeight = placeables.sumOf { it.height } + spacingPx * (placeables.size - 1)
            val layoutWidth = if (maxWidth != Constraints.Infinity) {
                maxWidth
            } else {
                placeables.maxOf { it.width }
            }
            layout(layoutWidth, totalHeight) {
                var y = 0
                placeables.forEachIndexed { index, placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height + if (index < placeables.lastIndex) spacingPx else 0
                }
            }
        }
    }
}

/**
 * A work row's 30dp circular mark: filled orange when waiting on the user, animated working orb
 * while starting/running, else state icon in its semantic tint (matches iOS `BotWorkMark`).
 */
@Composable
fun BotWorkMark(
    item: BotWorkItem,
    modifier: Modifier = Modifier,
    moving: Boolean = true,
) {
    val tone = BotWorkLook.tone(item)
    val tint = WorkPalette.colorFor(tone)
    val bgColor = if (item.needsYou) WorkPalette.Orange else tint.copy(alpha = 0.16f)

    Box(
        modifier = modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(bgColor)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (BotWorkLook.drawsOrb(item)) {
            ConduitOrb(
                state = OrbState.Working,
                displaySize = 18.dp,
                moving = moving,
            )
        } else {
            Icon(
                imageVector = WorkPalette.iconFor(BotWorkLook.icon(item)),
                contentDescription = null,
                tint = if (item.needsYou) WorkPalette.OnOrange else tint,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/**
 * Compact inline glyph for workstream title lines, deck chips, and status lines
 * (matches iOS `BotWorkGlyph`).
 */
@Composable
fun BotWorkGlyph(
    item: BotWorkItem,
    modifier: Modifier = Modifier,
    orbSize: Dp = 14.dp,
    moving: Boolean = true,
) {
    Box(
        modifier = modifier.clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (BotWorkLook.drawsOrb(item)) {
            ConduitOrb(
                state = OrbState.Working,
                displaySize = orbSize,
                moving = moving,
            )
        } else {
            Icon(
                imageVector = WorkPalette.iconFor(BotWorkLook.icon(item)),
                contentDescription = null,
                tint = WorkPalette.colorFor(BotWorkLook.tone(item)),
                modifier = Modifier.size(orbSize),
            )
        }
    }
}

/**
 * Capsule status chip at the trailing edge of a work card's header: filled orange with high-contrast
 * text when `needsYou`, else softly tinted pill with dot (matches iOS `BotWorkStatusChip`).
 */
@Composable
fun BotWorkStatusChip(
    item: BotWorkItem,
    modifier: Modifier = Modifier,
) {
    val tone = BotWorkLook.tone(item)
    val tint = WorkPalette.colorFor(tone)
    val needs = item.needsYou
    val bgColor = when {
        needs -> WorkPalette.Orange
        tone == BotWorkLook.Tone.SECONDARY -> tint.copy(alpha = 0.12f)
        else -> tint.copy(alpha = 0.15f)
    }
    val fgColor = if (needs) WorkPalette.OnOrange else tint

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(bgColor)
            .padding(horizontal = 9.dp, vertical = 3.dp)
            .semantics(mergeDescendants = true) { contentDescription = item.statusText },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (tone != BotWorkLook.Tone.SECONDARY) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(fgColor),
            )
        }
        Text(
            text = item.statusText,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = fgColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Inline approval box shown on a workstream card (even while collapsed), revealing hidden/control
 * characters and enforcing deny-only mode when `!approval.isApprovable` (matches iOS `WorkstreamApprovalBox`).
 */
@Composable
fun WorkstreamApprovalBox(
    approval: BotWorkApproval,
    isActing: Boolean,
    isConnected: Boolean,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val enabled = !isActing && isConnected
    val isAccessibilityScale = LocalDensity.current.fontScale >= ACCESSIBILITY_FONT_SCALE_THRESHOLD
    val revealedDescription = remember(approval.description) {
        ApprovalTextReveal.revealingHidden(approval.description)
    }
    val revealedCommand = remember(approval.command) {
        ApprovalTextReveal.revealingHidden(approval.command)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (revealedDescription.isNotEmpty()) {
            Text(
                text = revealedDescription,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextPrimary,
            )
        }
        if (revealedCommand.isNotEmpty()) {
            Text(
                text = revealedCommand,
                style = ConduitCodeTextStyle,
                color = ConduitColors.TextSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(ConduitColors.overlay(0.06f))
                    .padding(10.dp),
            )
        }
        if (!approval.isApprovable) {
            Text(
                text = tr("This card can’t show all of it. Approve it in its chat, or deny it here."),
                style = MaterialTheme.typography.labelMedium,
                color = ConduitColors.TextSecondary,
            )
        }
        if (isAccessibilityScale) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (approval.isApprovable) {
                    ApprovalActionButton(
                        title = tr("Approve"),
                        prominent = true,
                        enabled = enabled,
                        maxLines = Int.MAX_VALUE,
                        onClick = {
                            Haptics.tap(view)
                            onApprove()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                ApprovalActionButton(
                    title = tr("Deny"),
                    prominent = false,
                    enabled = enabled,
                    maxLines = Int.MAX_VALUE,
                    onClick = {
                        Haptics.tap(view)
                        onDeny()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (approval.isApprovable) {
                    ApprovalActionButton(
                        title = tr("Approve"),
                        prominent = true,
                        enabled = enabled,
                        maxLines = 1,
                        onClick = {
                            Haptics.tap(view)
                            onApprove()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                ApprovalActionButton(
                    title = tr("Deny"),
                    prominent = false,
                    enabled = enabled,
                    maxLines = 1,
                    onClick = {
                        Haptics.tap(view)
                        onDeny()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ApprovalActionButton(
    title: String,
    prominent: Boolean,
    enabled: Boolean,
    maxLines: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    val bg = if (prominent) WorkPalette.Orange else WorkPalette.Red.copy(alpha = 0.12f)
    val fg = if (prominent) WorkPalette.OnOrange else WorkPalette.Red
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
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Checklist plan rows rendered inside an expanded workstream card (matches iOS `PlanItemRow`).
 * Resolved items already map `DOING` steps to `PENDING` in [BotWorkItem.checklistPlan].
 */
@Composable
fun WorkstreamChecklistCard(
    plan: BotWorkPlan,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val pulseTransition = rememberInfiniteTransition(label = "workChecklistPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (reduceMotion) 1f else 0.42f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "workChecklistPulseAlpha",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ConduitColors.overlay(0.05f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        plan.items.forEach { step ->
            val icon = when (step.status) {
                BotWorkPlanItem.Status.COMPLETED -> Icons.Rounded.CheckCircle
                BotWorkPlanItem.Status.IN_PROGRESS -> Icons.Rounded.RadioButtonChecked
                BotWorkPlanItem.Status.PENDING -> Icons.Rounded.RadioButtonUnchecked
            }
            val iconTint = when (step.status) {
                BotWorkPlanItem.Status.COMPLETED -> WorkPalette.Green
                BotWorkPlanItem.Status.IN_PROGRESS -> ConduitColors.Accent
                BotWorkPlanItem.Status.PENDING -> ConduitColors.TextSecondary
            }
            val textColor = when (step.status) {
                BotWorkPlanItem.Status.COMPLETED -> ConduitColors.TextSecondary
                BotWorkPlanItem.Status.IN_PROGRESS,
                BotWorkPlanItem.Status.PENDING,
                -> ConduitColors.TextPrimary
            }
            val statusLabel = when (step.status) {
                BotWorkPlanItem.Status.COMPLETED -> tr("Done")
                BotWorkPlanItem.Status.IN_PROGRESS -> tr("In progress")
                BotWorkPlanItem.Status.PENDING -> tr("To do")
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        contentDescription = "${step.content}, $statusLabel"
                    },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(16.dp)
                        .alpha(if (step.status == BotWorkPlanItem.Status.IN_PROGRESS) pulseAlpha else 1f),
                )
                Text(
                    text = step.content,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (step.status == BotWorkPlanItem.Status.IN_PROGRESS) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    },
                    color = textColor,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * Full port of iOS `BotWorkRow`: card styling, swipe actions (leading Pin/Unpin, trailing
 * Resolve/Reopen), long-press context menu, always-visible approval & screen boxes, collapsed
 * progress bar, and expanded detail stack in exact iOS order.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BotWorkRow(
    item: BotWorkItem,
    botName: String,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    reply: String,
    onReplyChange: (String) -> Unit,
    isActing: Boolean,
    isConnected: Boolean,
    onOpenChat: () -> Unit,
    onAction: suspend (BotWorkAction, String?, String?) -> Boolean,
    onManage: (BotWorkManageAction) -> Unit,
    modifier: Modifier = Modifier,
    nowSeconds: Double = System.currentTimeMillis() / 1000.0,
    groupRoomName: String? = null,
    hasGroupRoom: Boolean = groupRoomName != null,
    onOpenGroupRoom: (() -> Unit)? = null,
    onOpenScreen: (() -> Unit)? = null,
    modelDisplay: String? = item.model?.let(BotWorkRowLogic::formatModelDisplay),
    enableSwipeActions: Boolean = true,
) {
    val view = LocalView.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val leadingSwipe = remember(item.manage) { BotWorkRowLogic.leadingSwipeAction(item) }
    val trailingSwipe = remember(item.manage) { BotWorkRowLogic.trailingSwipeAction(item) }
    val canMutate = !isActing && isConnected

    var contextMenuOpen by remember { mutableStateOf(false) }

    val cardContent: @Composable () -> Unit = {
        Box(modifier = Modifier.fillMaxWidth()) {
            BotWorkRowCardBody(
                item = item,
                botName = botName,
                expanded = expanded,
                onToggleExpanded = onToggleExpanded,
                reply = reply,
                onReplyChange = onReplyChange,
                isActing = isActing,
                isConnected = isConnected,
                nowSeconds = nowSeconds,
                groupRoomName = groupRoomName,
                hasGroupRoom = hasGroupRoom,
                onOpenChat = onOpenChat,
                onOpenGroupRoom = onOpenGroupRoom,
                onOpenScreen = onOpenScreen,
                modelDisplay = modelDisplay,
                onLongPress = {
                    if (item.manage.isNotEmpty() || BotWorkRowLogic.tapOpensChat(item)) {
                        Haptics.longPress(view)
                        contextMenuOpen = true
                    }
                },
                onAction = { action, text, requestId ->
                    scope.launch { onAction(action, text, requestId) }
                },
                onSendReply = { text ->
                    scope.launch {
                        val sent = onAction(BotWorkAction.SEND, text, null)
                        if (sent) onReplyChange("")
                    }
                },
                onManage = onManage,
                onCopyBranch = { branch ->
                    copyToClipboard(context, label = tr("Branch"), text = branch)
                    Haptics.tap(view)
                },
            )

            // Long-press context menu with all item.manage actions + Open chat
            ConduitDropdownMenu(
                expanded = contextMenuOpen,
                onDismissRequest = { contextMenuOpen = false },
            ) {
                item.manage.forEach { manageAction ->
                    val meta = manageActionMeta(manageAction, botName)
                    DropdownMenuItem(
                        text = { Text(meta.title) },
                        leadingIcon = {
                            Icon(
                                imageVector = meta.icon,
                                contentDescription = null,
                                tint = meta.tint,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        enabled = canMutate,
                        colors = conduitMenuItemColors(),
                        onClick = {
                            contextMenuOpen = false
                            Haptics.tap(view)
                            onManage(manageAction)
                        },
                    )
                }
                if (BotWorkRowLogic.tapOpensChat(item)) {
                    DropdownMenuItem(
                        text = { Text(trf("Open %s’s chat", item.ref)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Chat,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        colors = conduitMenuItemColors(),
                        onClick = {
                            contextMenuOpen = false
                            Haptics.tap(view)
                            onOpenChat()
                        },
                    )
                }
            }
        }
    }

    if (enableSwipeActions && (leadingSwipe != null || trailingSwipe != null)) {
        val dismissState = rememberSwipeToDismissBoxState()
        LaunchedEffect(dismissState.currentValue) {
            when (dismissState.currentValue) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    if (leadingSwipe != null && canMutate) {
                        Haptics.tap(view)
                        onManage(leadingSwipe)
                    }
                    dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    if (trailingSwipe != null && canMutate) {
                        Haptics.tap(view)
                        onManage(trailingSwipe)
                    }
                    dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                }
                SwipeToDismissBoxValue.Settled -> Unit
            }
        }
        SwipeToDismissBox(
            state = dismissState,
            modifier = modifier.fillMaxWidth(),
            enableDismissFromStartToEnd = leadingSwipe != null && canMutate,
            enableDismissFromEndToStart = trailingSwipe != null && canMutate,
            backgroundContent = {
                val direction = dismissState.dismissDirection
                val action = when (direction) {
                    SwipeToDismissBoxValue.StartToEnd -> leadingSwipe
                    SwipeToDismissBoxValue.EndToStart -> trailingSwipe
                    else -> null
                }
                if (action != null) {
                    val meta = manageActionMeta(action, botName)
                    val isStart = direction == SwipeToDismissBoxValue.StartToEnd
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(ConduitRadius.SettingsCard))
                            .background(meta.tint.copy(alpha = 0.20f))
                            .padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = if (isStart) Arrangement.Start else Arrangement.End,
                    ) {
                        Icon(
                            imageVector = meta.icon,
                            contentDescription = meta.title,
                            tint = meta.tint,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = meta.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = meta.tint,
                        )
                    }
                }
            },
            content = { cardContent() },
        )
    } else {
        Box(modifier = modifier.fillMaxWidth()) {
            cardContent()
        }
    }
}

private data class ManageActionMeta(
    val title: String,
    val icon: ImageVector,
    val tint: Color,
)

@Composable
private fun manageActionMeta(action: BotWorkManageAction, botName: String): ManageActionMeta = when (action) {
    BotWorkManageAction.PIN -> ManageActionMeta(
        title = tr("Pin"),
        icon = Icons.Rounded.PushPin,
        tint = WorkPalette.Orange,
    )
    BotWorkManageAction.UNPIN -> ManageActionMeta(
        title = tr("Unpin"),
        icon = Icons.Rounded.PushPin,
        tint = ConduitColors.TextSecondary,
    )
    BotWorkManageAction.RESOLVE -> ManageActionMeta(
        title = tr("Resolve"),
        icon = Icons.Rounded.CheckCircle,
        tint = WorkPalette.Green,
    )
    BotWorkManageAction.REOPEN -> ManageActionMeta(
        title = tr("Reopen"),
        icon = Icons.AutoMirrored.Rounded.Undo,
        tint = ConduitColors.Accent,
    )
    BotWorkManageAction.LEAVE_ALONE -> ManageActionMeta(
        title = trf("Keep %s out of this", botName),
        icon = Icons.Rounded.PanTool,
        tint = ConduitColors.TextSecondary,
    )
    BotWorkManageAction.COORDINATE -> ManageActionMeta(
        title = trf("Let %s coordinate this", botName),
        icon = Icons.Rounded.Hub,
        tint = WorkPalette.Blue,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BotWorkRowCardBody(
    item: BotWorkItem,
    botName: String,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    reply: String,
    onReplyChange: (String) -> Unit,
    isActing: Boolean,
    isConnected: Boolean,
    nowSeconds: Double,
    groupRoomName: String?,
    hasGroupRoom: Boolean,
    onOpenChat: () -> Unit,
    onOpenGroupRoom: (() -> Unit)?,
    onOpenScreen: (() -> Unit)?,
    modelDisplay: String?,
    onLongPress: () -> Unit,
    onAction: (BotWorkAction, String?, String?) -> Unit,
    onSendReply: (String) -> Unit,
    onManage: (BotWorkManageAction) -> Unit,
    onCopyBranch: (String) -> Unit,
) {
    val view = LocalView.current
    val shape = RoundedCornerShape(ConduitRadius.SettingsCard)
    val needsYou = item.needsYou
    val fill = if (needsYou) WorkPalette.Orange.copy(alpha = 0.09f) else ConduitColors.CardFill
    val borderColor = if (needsYou) WorkPalette.Orange.copy(alpha = 0.32f) else ConduitColors.CardStroke
    val borderWidth = if (needsYou) 1.dp else 0.5.dp

    val tapOpensChat = BotWorkRowLogic.tapOpensChat(item)
    val subtitle = remember(item, botName) { BotWorkLook.subtitle(item, botName) }
    val timeText = remember(item.closedAt, item.updatedAt, nowSeconds) {
        BotWorkLook.relativeTime(item.closedAt ?: item.updatedAt, nowSeconds)
    }
    val reduceMotion = rememberReduceMotion()
    val isAccessibilityScale = LocalDensity.current.fontScale >= ACCESSIBILITY_FONT_SCALE_THRESHOLD
    val controls = remember(item.kind, item.actions) { BotWorkRowLogic.controlActions(item) }
    val handOver = remember(item.kind, item.manage) { BotWorkRowLogic.handOverAction(item) }
    val canMutate = !isActing && isConnected

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(fill, shape)
            .border(borderWidth, borderColor, shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Summary header row + optional trailing chevron button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .combinedClickable(
                        onClick = {
                            Haptics.tap(view)
                            if (tapOpensChat) onOpenChat() else onToggleExpanded()
                        },
                        onLongClick = onLongPress,
                    )
                    .semantics(mergeDescendants = true) {
                        if (!tapOpensChat) {
                            stateDescription = if (expanded) tr("Expanded") else tr("Collapsed")
                        }
                    },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BotWorkMark(item = item)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    // Top metadata line: ref, relative time, left-alone/pinned icons, status chip
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = item.ref,
                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            fontWeight = FontWeight.SemiBold,
                            color = ConduitColors.TextSecondary,
                            maxLines = 1,
                        )
                        if (timeText.isNotEmpty()) {
                            Text(
                                text = timeText,
                                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                color = ConduitColors.TextTertiary,
                                maxLines = 1,
                            )
                        }
                        if (item.isLeftAlone) {
                            Icon(
                                imageVector = Icons.Rounded.PanTool,
                                contentDescription = trf("%s kept out", botName),
                                tint = ConduitColors.TextSecondary,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        if (item.isPinned) {
                            Icon(
                                imageVector = Icons.Rounded.PushPin,
                                contentDescription = tr("Pinned"),
                                tint = WorkPalette.Orange,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        BotWorkStatusChip(item = item)
                    }

                    // Title (2 lines collapsed / unlimited expanded)
                    Text(
                        text = item.shownTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ConduitColors.TextPrimary,
                        maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    // Subtitle (shown when expanded or != statusText)
                    if (BotWorkRowLogic.showsSubtitle(expanded, subtitle, item.statusText)) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (needsYou) WorkPalette.Orange else ConduitColors.TextSecondary,
                            maxLines = if (expanded) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Origin / runtime metadata lines
                    if (item.call.isNotEmpty()) {
                        WorkMetadataLine(
                            icon = if (item.call == "watch") Icons.Rounded.Watch else Icons.Rounded.GraphicEq,
                            text = if (item.call == "watch") tr("From a Watch call") else tr("From a voice call"),
                        )
                    }
                    if (item.room.isNotEmpty()) {
                        val trimmedRoom = groupRoomName?.trim().orEmpty()
                        WorkMetadataLine(
                            icon = Icons.Rounded.Groups,
                            text = if (trimmedRoom.isNotEmpty()) {
                                trf("From the group chat “%s”", trimmedRoom)
                            } else {
                                tr("From a group chat")
                            },
                        )
                    }
                    if (!modelDisplay.isNullOrEmpty()) {
                        WorkMetadataLine(
                            icon = Icons.Rounded.Memory,
                            text = trf("Runs on %s", modelDisplay),
                        )
                    }
                    if (item.processCount > 0) {
                        WorkMetadataLine(
                            icon = Icons.Rounded.Terminal,
                            text = BotWorkLook.backgroundProcessesLabel(item.processCount),
                        )
                    }

                    // Rendered inline Markdown result (2/12 lines) or goal for asks (2/8 lines)
                    if (item.result.isNotEmpty()) {
                        val rendered = rememberWorkInlineMarkdown(
                            text = item.result,
                            textColor = ConduitColors.TextPrimary.copy(alpha = 0.85f),
                        )
                        Text(
                            text = rendered,
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextPrimary.copy(alpha = 0.85f),
                            maxLines = if (expanded) 12 else 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                    } else if (item.kind != BotWorkKind.WORKSTREAM && item.goal.isNotEmpty()) {
                        val rendered = rememberWorkInlineMarkdown(
                            text = item.goal,
                            textColor = ConduitColors.TextSecondary,
                        )
                        Text(
                            text = rendered,
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                            maxLines = if (expanded) 8 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Collapsed checklist progress bar (hidden when closed or expanded)
                    if (!expanded && item.checklist.isNotEmpty() && !item.isClosed) {
                        WorkChecklistProgressBar(
                            doneCount = item.doneCount,
                            totalCount = item.checklist.size,
                            tint = WorkPalette.colorFor(BotWorkLook.tone(item)),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            if (tapOpensChat) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                Haptics.tap(view)
                                onToggleExpanded()
                            },
                        )
                        .semantics {
                            contentDescription = tr("Details")
                            stateDescription = if (expanded) tr("Expanded") else tr("Collapsed")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = ConduitColors.TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // Always-visible inline approval box
        if (BotWorkRowLogic.showsApprovalBox(item)) {
            val approval = item.approval!!
            WorkstreamApprovalBox(
                approval = approval,
                isActing = isActing,
                isConnected = isConnected,
                onApprove = { onAction(BotWorkAction.APPROVE, null, approval.requestId) },
                onDeny = { onAction(BotWorkAction.DENY, null, approval.requestId) },
            )
        }

        // Always-visible inline screen box
        if (BotWorkRowLogic.showsScreenBox(item)) {
            WorkstreamScreenBox(
                item = item,
                enabled = canMutate,
                onOpenScreen = onOpenScreen,
                onDoneCarryOn = {
                    onAction(BotWorkAction.SEND, tr("I did it on the screen. Carry on."), null)
                },
            )
        }

        // Closed-card "Open %s's chat" CTA when waiting on user with no approval/screen box
        if (!expanded && BotWorkRowLogic.offersChatClosed(item)) {
            ConduitAccentButton(
                label = trf("Open %s’s chat", item.ref),
                icon = Icons.AutoMirrored.Rounded.Chat,
                style = AccentButtonStyle.TONAL,
                onClick = {
                    Haptics.tap(view)
                    onOpenChat()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Expanded detail stack in exact iOS order:
        // 1. Open chat, 2. Open group chat, 3. Branch line, 4. Checklist,
        // 5. [CHECK, CONTINUE, STOP] controls, 6. Inline reply, 7. Hand-over + caption.
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(ConduitMotion.settleSpec(reduceMotion)) +
                expandVertically(ConduitMotion.responseSpec(reduceMotion)),
            exit = fadeOut(ConduitMotion.settleSpec(reduceMotion)) +
                shrinkVertically(ConduitMotion.responseSpec(reduceMotion)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (tapOpensChat) {
                    ConduitAccentButton(
                        label = trf("Open %s’s chat", item.ref),
                        icon = Icons.AutoMirrored.Rounded.Chat,
                        style = AccentButtonStyle.TONAL,
                        onClick = {
                            Haptics.tap(view)
                            onOpenChat()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (hasGroupRoom && onOpenGroupRoom != null) {
                    ConduitAccentButton(
                        label = tr("Open the group chat"),
                        icon = Icons.Rounded.Groups,
                        style = AccentButtonStyle.TONAL,
                        onClick = {
                            Haptics.tap(view)
                            onOpenGroupRoom()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (item.branch.isNotEmpty()) {
                    WorkBranchLine(
                        branch = item.branch,
                        tint = WorkPalette.colorFor(BotWorkLook.tone(item)),
                        onCopy = { onCopyBranch(item.branch) },
                    )
                }

                item.checklistPlan?.let { plan ->
                    WorkstreamChecklistCard(plan = plan)
                }

                if (controls.isNotEmpty()) {
                    FittedRowOrStack(
                        spacing = 8.dp,
                        forceStack = isAccessibilityScale,
                    ) {
                        controls.forEach { action ->
                            val prominent = BotWorkRowLogic.isProminentControl(action, controls)
                            val label = when (action) {
                                BotWorkAction.CHECK -> tr("Check first")
                                BotWorkAction.CONTINUE -> tr("Continue")
                                else -> tr("Stop")
                            }
                            val style = when {
                                action == BotWorkAction.STOP -> AccentButtonStyle.DESTRUCTIVE
                                prominent -> AccentButtonStyle.PRIMARY
                                else -> AccentButtonStyle.TONAL
                            }
                            ConduitAccentButton(
                                label = label,
                                style = style,
                                enabled = canMutate,
                                onClick = {
                                    Haptics.tap(view)
                                    onAction(action, null, null)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (item.kind == BotWorkKind.WORKSTREAM && item.canAct(BotWorkAction.SEND)) {
                    WorkInlineReplyComposer(
                        ref = item.ref,
                        reply = reply,
                        onReplyChange = onReplyChange,
                        enabled = canMutate,
                        onSend = {
                            val trimmed = reply.trim()
                            if (trimmed.isNotEmpty()) {
                                Haptics.tap(view)
                                onSendReply(trimmed)
                            }
                        },
                    )
                }

                if (handOver != null) {
                    val isLeaveAlone = handOver == BotWorkManageAction.LEAVE_ALONE
                    val caption = if (isLeaveAlone) {
                        trf("%s won’t message or stop it. You still can.", botName)
                    } else {
                        trf("%s can message or stop it again.", botName)
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ConduitAccentButton(
                            label = if (isLeaveAlone) {
                                trf("Keep %s out of this", botName)
                            } else {
                                trf("Let %s coordinate this", botName)
                            },
                            icon = if (isLeaveAlone) Icons.Rounded.PanTool else Icons.Rounded.Hub,
                            style = AccentButtonStyle.TONAL,
                            enabled = canMutate,
                            onClick = {
                                Haptics.tap(view)
                                onManage(handOver)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = caption,
                            style = MaterialTheme.typography.labelMedium,
                            color = ConduitColors.TextSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkMetadataLine(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = ConduitColors.TextSecondary,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = ConduitColors.TextSecondary,
        )
    }
}

@Composable
private fun WorkChecklistProgressBar(
    doneCount: Int,
    totalCount: Int,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val label = trf("%s of %s", doneCount.toString(), totalCount.toString())
    val fraction = (doneCount.toFloat() / max(1, totalCount).toFloat()).coerceIn(0f, 1f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(CircleShape)
                .background(ConduitColors.overlay(0.10f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(tint),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
            color = ConduitColors.TextSecondary,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WorkBranchLine(
    branch: String,
    tint: Color,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var copyMenuOpen by remember { mutableStateOf(false) }
    val view = LocalView.current

    Box(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .combinedClickable(
                    onClick = {},
                    onLongClick = {
                        Haptics.longPress(view)
                        copyMenuOpen = true
                    },
                )
                .padding(vertical = 2.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = trf("Branch %s", branch)
                },
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.CallSplit,
                contentDescription = null,
                tint = tint,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(16.dp),
            )
            Text(
                text = branch,
                style = ConduitCodeTextStyle,
                color = ConduitColors.TextSecondary,
                modifier = Modifier.weight(1f),
            )
        }

        ConduitDropdownMenu(
            expanded = copyMenuOpen,
            onDismissRequest = { copyMenuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text(tr("Copy Branch")) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                colors = conduitMenuItemColors(),
                onClick = {
                    copyMenuOpen = false
                    onCopy()
                },
            )
        }
    }
}

@Composable
private fun WorkstreamScreenBox(
    item: BotWorkItem,
    enabled: Boolean,
    onOpenScreen: (() -> Unit)?,
    onDoneCarryOn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val statusText = when {
        item.screen == "controlling" -> tr("Using the bot's screen now")
        item.screen == "waiting" -> tr("Waiting for the bot's screen")
        else -> tr("Needs you on the bot's screen")
    }
    val statusColor = if (item.screenAsk.isEmpty()) ConduitColors.TextSecondary else WorkPalette.Orange

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.DesktopWindows,
                contentDescription = null,
                tint = statusColor,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = statusColor,
            )
        }

        val showDoneCarryOn = item.screenAsk.isNotEmpty() && item.canAct(BotWorkAction.SEND)
        if (onOpenScreen != null || showDoneCarryOn) {
            FittedRowOrStack(spacing = 8.dp) {
                if (onOpenScreen != null) {
                    ConduitAccentButton(
                        label = tr("Open Screen"),
                        icon = Icons.Rounded.DesktopWindows,
                        style = AccentButtonStyle.TONAL,
                        onClick = {
                            Haptics.tap(view)
                            onOpenScreen()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (showDoneCarryOn) {
                    ConduitAccentButton(
                        label = tr("Done, Carry On"),
                        style = AccentButtonStyle.PRIMARY,
                        enabled = enabled,
                        onClick = {
                            Haptics.tap(view)
                            onDoneCarryOn()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkInlineReplyComposer(
    ref: String,
    reply: String,
    onReplyChange: (String) -> Unit,
    enabled: Boolean,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val canSend = enabled && reply.trim().isNotEmpty()
    val shape = RoundedCornerShape(22.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ConduitColors.overlay(0.06f), shape)
            .border(1.dp, ConduitColors.overlay(0.12f), shape)
            .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 36.dp)
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (reply.isEmpty()) {
                Text(
                    text = trf("Reply to %s…", ref),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextSecondary,
                )
            }
            BasicTextField(
                value = reply,
                onValueChange = onReplyChange,
                enabled = enabled,
                minLines = 1,
                maxLines = 6,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                cursorBrush = SolidColor(ConduitColors.Accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Box(
            modifier = Modifier
                .padding(bottom = 2.dp)
                .size(36.dp)
                .clip(CircleShape)
                .background(
                    if (canSend) ConduitColors.Accent else ConduitColors.TextSecondary.copy(alpha = 0.25f),
                )
                .clickable(
                    enabled = canSend,
                    role = Role.Button,
                    onClick = onSend,
                )
                .semantics { contentDescription = trf("Send to %s", ref) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.ArrowUpward,
                contentDescription = null,
                tint = if (canSend) ConduitColors.OnAccent else ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}
