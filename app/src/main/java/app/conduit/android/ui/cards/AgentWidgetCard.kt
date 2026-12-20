package app.conduit.android.ui.cards

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.launch.AgentWidgetProvider
import app.conduit.android.ui.theme.ConduitColors

/**
 * The chat card for an agent-built widget (#365): a preview of the spec the
 * agent returned in a ```conduit-widget fence, with "Add to home screen"
 * (Android's pin-widget flow) or "Update widget" when the spec edits an
 * existing one. The card is drawn by the same rules the home-screen widget
 * uses, so what you see here is what gets pinned.
 */
@Composable
fun AgentWidgetCard(spec: AgentWidgetSpec) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    var record by remember(spec) {
        mutableStateOf(spec.id?.let { AgentWidgetStore.get(context, it) })
    }
    var pinned by remember(spec) { mutableStateOf(false) }
    CardFrame(title = spec.title, source = null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AgentWidgetBlocks(spec, record)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WidgetCardButton(
                    label = if (record != null) tr("Update widget") else tr("Add to home screen"),
                    primary = true,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val dashboardId = app?.dashboardRegistry?.activeId().orEmpty()
                        val profile = app?.connection?.savedCredentials()?.profile
                            ?: app?.credentialStore?.load()?.profile
                            ?: "default"
                        val saved = AgentWidgetStore.createOrUpdate(context, spec, dashboardId, profile)
                        record = saved
                        val manager = AppWidgetManager.getInstance(context)
                        val provider = ComponentName(context, AgentWidgetProvider::class.java)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.isRequestPinAppWidgetSupported) {
                            val requested = manager.requestPinAppWidget(
                                provider,
                                null,
                                AgentWidgetProvider.pinCallback(context, saved.id),
                            )
                            pinned = requested
                            if (!requested) {
                                Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
                            }
                        } else {
                            Toast.makeText(context, tr("Pin the Conduit widget from your launcher"), Toast.LENGTH_LONG).show()
                        }
                        AgentWidgetProvider.refreshRecord(context, saved.id)
                    },
                )
                if (record != null) {
                    Spacer(Modifier.width(8.dp))
                    WidgetCardButton(
                        label = tr("Open"),
                        primary = false,
                        modifier = Modifier.weight(1f),
                        onClick = { AgentWidgetProvider.openWidgetPage(context, record!!.id) },
                    )
                }
            }
            if (pinned) {
                Text(
                    text = tr("Pinned. Tap the title on the widget to edit it."),
                    color = ConduitColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
internal fun AgentWidgetBlocks(spec: AgentWidgetSpec, record: AgentWidgetRecord?) {
    val state = record?.state
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in spec.blocks) {
            when (block) {
                is AgentWidgetBlock.Text -> PreviewText(
                    label = block.label,
                    value = state?.let { AgentWidgetLogic.textValue(block, it) } ?: block.value.ifBlank { "…" },
                )
                is AgentWidgetBlock.ListBlock -> PreviewText(
                    label = block.label,
                    value = (state?.let { AgentWidgetLogic.listItems(block, it) } ?: block.items)
                        .joinToString("\n") { "• $it" }
                        .ifBlank { "…" },
                )
                is AgentWidgetBlock.Counter -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = block.label,
                        color = ConduitColors.TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    val value = state?.let { AgentWidgetLogic.counterValue(block, it) } ?: block.value
                    Text(
                        text = block.unit?.let { "$value $it" } ?: value.toString(),
                        color = ConduitColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                is AgentWidgetBlock.Button -> Text(
                    text = block.label,
                    color = ConduitColors.Accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ConduitColors.CardFill)
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                )
                is AgentWidgetBlock.Input -> Text(
                    text = block.placeholder,
                    color = ConduitColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ConduitColors.CardFill)
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun PreviewText(label: String?, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (label != null) {
            Text(text = label, color = ConduitColors.TextSecondary, fontSize = 11.sp)
        }
        Text(text = value, color = ConduitColors.TextPrimary, fontSize = 14.sp)
    }
}

@Composable
private fun WidgetCardButton(
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Text(
        text = label,
        color = if (primary) ConduitColors.OnAccent else ConduitColors.TextPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
            .clip(shape)
            .background(if (primary) ConduitColors.Accent else ConduitColors.CardFill)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}
