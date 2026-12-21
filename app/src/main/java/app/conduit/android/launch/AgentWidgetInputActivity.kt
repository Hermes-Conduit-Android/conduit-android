package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.delay

/** Floating home-screen quick-input overlay for checklist `+` add, `input` blocks, and `input_prompt` buttons. */
class AgentWidgetInputActivity : ComponentActivity() {
    private data class Target(
        val record: AgentWidgetRecord,
        val blockId: String,
        val block: AgentWidgetBlock,
        val mode: String,
        val isAdd: Boolean,
        val placeholder: String,
        val confirm: String?,
        val actionKey: String?,
        val checklistKey: String?,
        val seq: Int,
    )

    private var target by mutableStateOf<Target?>(null)
    private var launchSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!applyIntent(intent)) return
        setContent {
            ConduitTheme {
                LaunchedEffect(Unit) {
                    (application as? ConduitApp)?.appLock?.locked?.collect { if (it) finish() }
                }
                val cur = target ?: return@ConduitTheme
                var draft by remember(cur.seq) { mutableStateOf("") }
                var error by remember(cur.seq) { mutableStateOf<String?>(null) }
                var confirmArmed by remember(cur.seq) { mutableStateOf(false) }
                val focus = remember(cur.seq) { FocusRequester() }
                LaunchedEffect(cur.seq) { focus.requestFocus() }
                LaunchedEffect(cur.seq, confirmArmed) {
                    if (confirmArmed) {
                        delay(AgentWidgetLogic.CONFIRM_WINDOW_MS)
                        confirmArmed = false
                    }
                }
                fun submit() {
                    val text = draft.trim().ifEmpty { return }
                    if (cur.confirm != null && !confirmArmed) {
                        confirmArmed = true
                        return
                    }
                    val failure = handleSubmit(cur, text)
                    if (failure != null) {
                        error = failure
                        confirmArmed = false
                    } else {
                        finish()
                    }
                }
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.52f))
                        .clickable(remember { MutableInteractionSource() }, null) { finish() }
                        .imePadding().padding(20.dp),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(ConduitColors.ComposerSurface)
                            .clickable(remember { MutableInteractionSource() }, null) {}
                            .padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(cur.record.spec.title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = draft,
                            onValueChange = {
                                if (it.length <= 500) {
                                    draft = it
                                    error = null
                                    confirmArmed = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            placeholder = { Text(cur.placeholder) }, singleLine = cur.isAdd, maxLines = 4,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submit() }),
                        )
                        if (confirmArmed && cur.confirm != null) {
                            Text(cur.confirm, color = ConduitColors.Attention, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                        error?.let { Text(it, color = ConduitColors.Destructive, fontSize = 13.sp) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            ConduitAccentButton(tr("Cancel"), onClick = { finish() }, style = AccentButtonStyle.TONAL)
                            Spacer(Modifier.width(8.dp))
                            val actionLabel = when {
                                confirmArmed && cur.confirm != null -> tr("Confirm")
                                cur.isAdd -> tr("Add")
                                else -> tr("Send")
                            }
                            ConduitAccentButton(actionLabel, enabled = draft.isNotBlank(), onClick = ::submit)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AgentWidgetProvider.isLocked(this)) finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent): Boolean {
        if (AgentWidgetProvider.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return false
        }
        val widgetId = intent.getStringExtra(AgentWidgetProvider.EXTRA_WIDGET_ID).orEmpty()
        val blockId = intent.getStringExtra(AgentWidgetProvider.EXTRA_BLOCK_ID).orEmpty()
        val mode = intent.getStringExtra(EXTRA_INPUT_MODE).orEmpty()
        val record = AgentWidgetStore.get(this, widgetId)
        val block = record?.spec?.findBlock(blockId) ?: run { finish(); return false }
        val isAdd = mode == MODE_CHECKLIST_ADD || (block is AgentWidgetBlock.Input && block.targetBlock != null)
        val checklistTarget = if (isAdd) resolveChecklistTarget(record.spec, block, mode) else null
        if (isAdd && checklistTarget == null) {
            finish()
            return false
        }
        val placeholder = when {
            mode == MODE_CHECKLIST_ADD && block is AgentWidgetBlock.Checklist -> tr("Add an item…")
            block is AgentWidgetBlock.Input -> block.placeholder
            block is AgentWidgetBlock.Button && block.action is AgentWidgetAction.InputPrompt -> block.action.placeholder
            else -> tr("Type a message…")
        }
        val promptPair = if (isAdd) null else AgentWidgetJobService.inputPromptPair(block)
        val confirm = promptPair?.second
        val actionKey = promptPair?.let { AgentWidgetLogic.actionKey(it.first, it.second) }
        val checklistKey = checklistTarget?.let(AgentWidgetLogic::checklistTargetKey)
        target = Target(record, blockId, block, mode, isAdd, placeholder, confirm, actionKey, checklistKey, ++launchSeq)
        return true
    }

    private fun handleSubmit(cur: Target, text: String): String? {
        if (AgentWidgetProvider.isLocked(this)) {
            finish()
            return tr("Locked — tap to open Conduit")
        }
        if (cur.isAdd) {
            var targetChecklist: AgentWidgetBlock.Checklist? = null
            var changed = false
            var added = false
            val updated = AgentWidgetStore.update(this, cur.record.id, cur.record.nonce) { latest ->
                val block = latest.spec.findBlock(cur.blockId)
                val target = block?.let { resolveChecklistTarget(latest.spec, it, cur.mode) }
                    ?.takeIf { AgentWidgetLogic.checklistTargetKey(it) == cur.checklistKey }
                if (target == null) {
                    changed = true
                    latest
                } else {
                    targetChecklist = target
                    if (!AgentWidgetLogic.canAddChecklistItem(target, latest.state)) latest
                    else {
                        added = true
                        latest.copy(state = AgentWidgetLogic.addChecklistItem(target, latest.state, text))
                    }
                }
            }
            if (updated == null || changed) return tr("Changed — tap again")
            if (!added) {
                return trf("Checklist is full (%s items max). Clear completed items first.", AgentWidgetParse.MAX_CHECKLIST_ITEMS)
            }
            AgentWidgetProvider.refreshRecord(this, cur.record.id)
            val synced = targetChecklist
            if (synced != null && !synced.syncPrompt.isNullOrBlank()) {
                AgentWidgetJobService.runStateSync(this, updated, synced.id, "Added item: $text")
            }
            return null
        }
        val record = AgentWidgetStore.get(this, cur.record.id)?.takeIf { it.nonce == cur.record.nonce }
            ?: return tr("Changed — tap again")
        val block = record.spec.findBlock(cur.blockId) ?: return tr("Changed — tap again")
        val currentKey = AgentWidgetJobService.inputPromptPair(block)?.let { AgentWidgetLogic.actionKey(it.first, it.second) }
        if (cur.actionKey == null || currentKey != cur.actionKey) {
            return tr("Changed — tap again")
        }
        AgentWidgetJobService.runInputPrompt(this, record, cur.blockId, cur.actionKey, text)
        return null
    }

    companion object {
        const val EXTRA_INPUT_MODE = "app.conduit.android.extra.AGENT_WIDGET_INPUT_MODE"
        const val MODE_CHECKLIST_ADD = "checklist_add"
        const val MODE_PROMPT = "prompt"

        internal fun resolveChecklistTarget(
            spec: app.conduit.android.data.AgentWidgetSpec,
            block: AgentWidgetBlock,
            mode: String,
        ): AgentWidgetBlock.Checklist? = when {
            mode == MODE_CHECKLIST_ADD && block is AgentWidgetBlock.Checklist -> block
            block is AgentWidgetBlock.Input && block.targetBlock != null -> spec.findBlock(block.targetBlock) as? AgentWidgetBlock.Checklist
            else -> null
        }

        fun launch(context: Context, widgetId: String, blockId: String, mode: String) {
            runCatching {
                context.startActivity(Intent(context, AgentWidgetInputActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
                    putExtra(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                    putExtra(EXTRA_INPUT_MODE, mode)
                })
            }
        }
    }
}
