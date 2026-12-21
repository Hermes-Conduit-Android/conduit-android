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
import app.conduit.android.MainActivity
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors

/** Floating home-screen quick-input overlay for checklist `+` add, `input` blocks, and `input_prompt` buttons. */
class AgentWidgetInputActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AgentWidgetProvider.isLocked(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish(); return
        }
        val widgetId = intent.getStringExtra(AgentWidgetProvider.EXTRA_WIDGET_ID).orEmpty()
        val blockId = intent.getStringExtra(AgentWidgetProvider.EXTRA_BLOCK_ID).orEmpty()
        val mode = intent.getStringExtra(EXTRA_INPUT_MODE).orEmpty()
        val record = AgentWidgetStore.get(this, widgetId)
        val block = record?.spec?.findBlock(blockId) ?: run { finish(); return }
        val isAdd = mode == MODE_CHECKLIST_ADD || (block is AgentWidgetBlock.Input && block.targetBlock != null)
        val placeholder = when {
            mode == MODE_CHECKLIST_ADD && block is AgentWidgetBlock.Checklist -> tr("Add an item…")
            block is AgentWidgetBlock.Input -> block.placeholder
            block is AgentWidgetBlock.Button && block.action is AgentWidgetAction.InputPrompt -> block.action.placeholder
            else -> tr("Type a message…")
        }

        setContent {
            ConduitTheme {
                var draft by remember { mutableStateOf("") }
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                fun submit() {
                    val text = draft.trim().ifEmpty { return }
                    handleSubmit(record.id, blockId, mode, text)
                    finish()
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
                        Text(record.spec.title, color = ConduitColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = draft, onValueChange = { if (it.length <= 500) draft = it },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            placeholder = { Text(placeholder) }, singleLine = isAdd, maxLines = 4,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submit() }),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            ConduitAccentButton(tr("Cancel"), onClick = { finish() }, style = AccentButtonStyle.TONAL)
                            Spacer(Modifier.width(8.dp))
                            ConduitAccentButton(if (isAdd) tr("Add") else tr("Send"), enabled = draft.isNotBlank(), onClick = ::submit)
                        }
                    }
                }
            }
        }
    }

    private fun handleSubmit(widgetId: String, blockId: String, mode: String, text: String) {
        val record = AgentWidgetStore.get(this, widgetId) ?: return
        val block = record.spec.findBlock(blockId) ?: return
        val targetChecklist = when {
            mode == MODE_CHECKLIST_ADD && block is AgentWidgetBlock.Checklist -> block
            block is AgentWidgetBlock.Input && block.targetBlock != null -> record.spec.findBlock(block.targetBlock) as? AgentWidgetBlock.Checklist
            else -> null
        }
        if (targetChecklist != null) {
            val updated = AgentWidgetStore.updateState(this, widgetId, record.nonce) { AgentWidgetLogic.addChecklistItem(targetChecklist, it, text) }
            AgentWidgetProvider.refreshRecord(this, widgetId)
            if (updated != null && !targetChecklist.syncPrompt.isNullOrBlank()) {
                AgentWidgetJobService.runStateSync(this, updated, targetChecklist.id, "Added item: $text")
            }
        } else if ((block is AgentWidgetBlock.Input && !block.prompt.isNullOrBlank()) ||
            (block is AgentWidgetBlock.Button && block.action is AgentWidgetAction.InputPrompt)
        ) {
            AgentWidgetJobService.runInputPrompt(this, record, blockId, text)
        }
    }

    companion object {
        const val EXTRA_INPUT_MODE = "app.conduit.android.extra.AGENT_WIDGET_INPUT_MODE"
        const val MODE_CHECKLIST_ADD = "checklist_add"
        const val MODE_PROMPT = "prompt"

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
