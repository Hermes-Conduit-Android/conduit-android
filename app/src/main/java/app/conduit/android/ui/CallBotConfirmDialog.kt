package app.conduit.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.conduit.android.data.tr
import app.conduit.android.launch.CallBotAction
import app.conduit.android.launch.CallBotPlan
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner

/**
 * Confirmation prompt shown before an external Call a Bot intent switches profiles or opens the
 * microphone, matching the Send to Hermes confirmation card style.
 */
@Composable
internal fun CallBotConfirmDialog(
    plan: CallBotPlan,
    starting: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val fill = Modifier.fillMaxWidth()
    val switchNotice = CallBotAction.profileSwitchNotice(plan)
    Dialog(
        onDismissRequest = { if (!starting) onCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = ConduitSpacing.ScreenHorizontal)
                .widthIn(max = ConduitReadableWidth.BANNER_MAX)
                .fillMaxWidth(),
            shape = RoundedCornerShape(ConduitRadius.Sheet),
            color = ConduitColors.Background,
            contentColor = ConduitColors.TextPrimary,
            border = BorderStroke(0.5.dp, ConduitColors.CardStroke),
        ) {
            Column(
                modifier = fill
                    .verticalScroll(rememberScrollState())
                    .padding(ConduitSpacing.LG),
                verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
            ) {
                Text(
                    text = CallBotAction.title(),
                    style = MaterialTheme.typography.titleLarge,
                    color = ConduitColors.TextPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = tr("Confirm you want to start a voice call."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextSecondary,
                )
                ConduitSettingsCard(modifier = fill) {
                    Column(fill) {
                        SettingsInfoRow(tr("Bot"), plan.botName)
                        if (plan.botName != plan.profile || plan.switchedProfile) {
                            ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                            SettingsInfoRow(tr("Profile"), plan.profile)
                        }
                    }
                }
                if (switchNotice != null) {
                    SettingsNoticeBanner(message = switchNotice)
                }
                Column(fill, verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                    ConduitAccentButton(
                        label = tr("Start voice call"),
                        onClick = onConfirm,
                        modifier = fill,
                        enabled = !starting,
                    )
                    ConduitAccentButton(
                        label = tr("Cancel"),
                        onClick = onCancel,
                        modifier = fill,
                        style = AccentButtonStyle.TONAL,
                        enabled = !starting,
                    )
                }
            }
        }
    }
}
