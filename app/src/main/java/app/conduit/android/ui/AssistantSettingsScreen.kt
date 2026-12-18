package app.conduit.android.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.conduit.android.ConduitApp
import app.conduit.android.assistant.AssistantActivity
import app.conduit.android.assistant.AssistantConversationTarget
import app.conduit.android.assistant.AssistantPrefs
import app.conduit.android.assistant.AssistantRole
import app.conduit.android.assistant.AssistantStart
import app.conduit.android.data.tr
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.proto.BotProfile
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsBadgeRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import app.conduit.android.ui.theme.conduitMenuItemColors

/** Settings > Voice > Digital assistant. */
@Composable
fun AssistantSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val prefs = remember(context) { app?.assistantPrefs ?: AssistantPrefs(context) }
    var held by remember { mutableStateOf(AssistantRole.isHeld(context)) }
    val roleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        held = AssistantRole.isHeld(context)
    }
    var appLockEnabled by remember { mutableStateOf(app?.connection?.savedCredentials()?.requireBiometric == true) }
    var systemScreenAccess by remember { mutableStateOf(AssistantRole.systemScreenAccess(context)) }
    LifecycleResumeEffect(Unit) {
        held = AssistantRole.isHeld(context)
        appLockEnabled = app?.connection?.savedCredentials()?.requireBiometric == true
        systemScreenAccess = AssistantRole.systemScreenAccess(context)
        onPauseOrDispose {}
    }
    val activeProfile = remember(app) { app?.connection?.savedCredentials()?.profile?.trim()?.takeIf { it.isNotEmpty() } ?: "default" }
    var startWith by remember { mutableStateOf(prefs.startWith) }
    var target by remember { mutableStateOf(prefs.conversationTarget) }
    var selectedProfile by remember { mutableStateOf(prefs.conversationProfile ?: activeProfile) }
    var menuOpen by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var roster by remember { mutableStateOf<Map<String, BotProfile>>(emptyMap()) }
    var speakReplies by remember { mutableStateOf(prefs.speakTypedReplies) }
    var offerScreenContext by remember { mutableStateOf(prefs.offerScreenContext) }
    var allowOnLockScreen by remember { mutableStateOf(prefs.allowOnLockScreen) }
    LaunchedEffect(app) {
        val conduit = app ?: return@LaunchedEffect
        profiles = runCatchingDashboard { conduit.conduitConnection.profiles() }.getOrDefault(emptyList())
        roster = runCatchingDashboard { conduit.conduitConnection.botRoster()?.bots.orEmpty() }.getOrDefault(emptyList()).associateBy { it.name }
    }
    val profileChoices = remember(profiles, selectedProfile, activeProfile) {
        SessionsViewModel.orderProfiles(profiles + selectedProfile + activeProfile, fallback = listOf(activeProfile))
    }

    SettingsSubpageScaffold(title = tr("Digital assistant"), onBack = onBack) {
        item(key = "assistant-status") {
            ConduitSectionHeader(tr("Default assistant"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(tr("Default assistant"), style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
                            Text(if (held) tr("Conduit is your phone's assistant.") else tr("Not set as your phone's assistant yet."), style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
                        }
                        SettingsStatusPill(if (held) tr("Active") else tr("Not set"), if (held) ConduitColors.Success else ConduitColors.TextSecondary)
                    }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ConduitAccentButton(
                            if (held) tr("Open assistant settings") else tr("Set as default assistant"),
                            {
                                if (held) AssistantRole.openSettings(context) else {
                                    val role = AssistantRole.roleRequestIntent(context)
                                    if (role != null) runCatching { roleLauncher.launch(role) }.onFailure { AssistantRole.openSettings(context) }
                                    else AssistantRole.openSettings(context)
                                }
                            },
                            Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        )
                        if (!held) {
                            ConduitAccentButton(
                                tr("Open assistant settings"), { AssistantRole.openSettings(context) },
                                Modifier.fillMaxWidth().heightIn(min = 44.dp), style = AccentButtonStyle.TONAL,
                            )
                        }
                        Footnote(tr("Android's Digital assistant app setting controls which assistant opens from the power button, Home long press, or gesture. On some phones it is under Settings > Apps > Default apps."))
                    }
                }
            }
        }
        item(key = "assistant-behavior") {
            ConduitSectionHeader(tr("Behavior"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    SegmentedSetting(tr("Start with"), AssistantStart.entries, startWith, { tr(it.title) }) { startWith = it; prefs.startWith = it }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    SegmentedSetting(tr("Conversation"), AssistantConversationTarget.entries, target, { tr(it.title) }) { target = it; prefs.conversationTarget = it }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    Box(Modifier.fillMaxWidth()) {
                        SettingsBadgeRow(
                            title = tr("Bot / Profile"),
                            subtitle = if (target == AssistantConversationTarget.BotChat) tr("The bot whose Bot Chat the assistant opens.") else tr("The profile new assistant chats use."),
                            icon = Icons.Rounded.SmartToy, iconTint = ConduitColors.Voice,
                            trailingValue = profileDisplayName(selectedProfile, roster),
                            onClick = { menuOpen = true },
                        )
                        ProfileDropdownMenu(menuOpen, selectedProfile, profileChoices, roster, { menuOpen = false }) {
                            selectedProfile = it; prefs.conversationProfile = it; menuOpen = false
                        }
                    }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    SettingsToggleRow(
                        title = tr("Speak typed replies"),
                        subtitle = tr("Read replies aloud in the assistant overlay when you ask with the keyboard."),
                        icon = Icons.AutoMirrored.Rounded.VolumeUp, iconTint = ConduitColors.Voice,
                        checked = speakReplies, onCheckedChange = { speakReplies = it; prefs.speakTypedReplies = it },
                    )
                }
            }
        }
        item(key = "assistant-screen-context") {
            ConduitSectionHeader(tr("Screen context & lock screen"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = tr("Offer screen context"),
                        subtitle = tr("Offer the current screen's text or a screenshot in the assistant overlay. Nothing is sent unless you turn it on for that turn; passwords, OTP fields and hidden views are skipped."),
                        icon = Icons.Rounded.PhotoCamera, iconTint = ConduitColors.Accent,
                        checked = offerScreenContext, onCheckedChange = { offerScreenContext = it; prefs.offerScreenContext = it },
                    )
                    if (offerScreenContext && systemScreenAccess.anyDisabled) {
                        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val notice = when {
                                systemScreenAccess.allDisabled -> tr("Android's screen text and screenshot access are off for Conduit. Turn them on in Digital assistant settings.")
                                systemScreenAccess.textEnabled == false -> tr("Android's on-screen text access is off for Conduit. Turn it on in Digital assistant settings.")
                                else -> tr("Android's screenshot access is off for Conduit. Turn it on in Digital assistant settings.")
                            }
                            SettingsNoticeBanner(message = notice)
                            ConduitAccentButton(
                                tr("Open assistant settings"), { AssistantRole.openSettings(context) },
                                Modifier.fillMaxWidth().heightIn(min = 44.dp), style = AccentButtonStyle.TONAL,
                            )
                        }
                    }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    SettingsToggleRow(
                        title = tr("Allow on lock screen"),
                        subtitle = if (appLockEnabled) tr("Disabled while App Lock is on.") else tr("Open the assistant from the lock screen without unlocking. Voice-only new chat, no history and no screen context."),
                        icon = Icons.Rounded.Lock, iconTint = ConduitColors.Accent,
                        checked = allowOnLockScreen && !appLockEnabled, enabled = !appLockEnabled,
                        onCheckedChange = { allowOnLockScreen = it; prefs.allowOnLockScreen = it },
                    )
                }
            }
        }
        item(key = "assistant-preview") {
            ConduitSectionHeader(tr("Preview"), horizontalPadding = 0.dp)
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                SettingsBadgeRow(
                    title = tr("Try assistant overlay"), subtitle = tr("Open the assistant over this screen."),
                    icon = Icons.Rounded.AutoAwesome, iconTint = ConduitColors.Accent,
                    onClick = {
                        val intent = Intent(context, AssistantActivity::class.java).apply { action = Intent.ACTION_ASSIST }
                        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent) }
                    },
                )
            }
        }
    }
}

@Composable
private fun <T> SegmentedSetting(title: String, options: List<T>, selected: T, labelOf: (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = ConduitColors.TextPrimary)
        SettingsSegmentedBar(options, selected, labelOf, onSelect)
    }
}

/** Frosted profile / bot picker shared by the assistant overlay header and Settings. */
@Composable
internal fun ProfileDropdownMenu(
    expanded: Boolean, current: String, profiles: List<String>,
    rosterByName: Map<String, BotProfile>, onDismiss: () -> Unit, onPick: (String) -> Unit,
) {
    ConduitDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        profiles.forEach { profile ->
            val isSelected = profile.equals(current, ignoreCase = true)
            DropdownMenuItem(
                text = { Text(profileDisplayName(profile, rosterByName), color = if (isSelected) ConduitColors.Accent else ConduitColors.TextPrimary, fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal) },
                trailingIcon = if (isSelected) { { Icon(Icons.Rounded.Check, contentDescription = tr("Selected"), tint = ConduitColors.Accent) } } else null,
                onClick = { onPick(profile) },
                colors = conduitMenuItemColors(),
            )
        }
    }
}
