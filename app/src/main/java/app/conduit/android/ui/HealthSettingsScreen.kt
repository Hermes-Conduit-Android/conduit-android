package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.MonitorWeight
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.ConduitApp
import app.conduit.android.data.PhonePermissionCopy
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.health.HealthAvailability
import app.conduit.android.health.HealthCategory
import app.conduit.android.health.HealthConnectSource
import app.conduit.android.health.HealthHistoryDepth
import app.conduit.android.location.SyncPause
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import java.text.DateFormat
import java.util.Date

/** The words Settings > Health uses, from iOS `HealthCategory` and `HealthHistoryDepth`. */
internal object HealthSettingsText {
    fun title(c: HealthCategory) = when (c) {
        HealthCategory.ACTIVITY -> tr("Activity")
        HealthCategory.HEART -> tr("Heart")
        HealthCategory.SLEEP -> tr("Sleep")
        HealthCategory.WORKOUTS -> tr("Workouts")
        HealthCategory.BODY -> tr("Body measurements")
        HealthCategory.VITALS -> tr("Vitals")
        HealthCategory.FITNESS -> tr("Fitness")
        HealthCategory.MOBILITY -> tr("Mobility")
        HealthCategory.CYCLE -> tr("Cycle tracking")
        HealthCategory.SYMPTOMS -> tr("Symptoms")
        HealthCategory.HEARING -> tr("Hearing")
        HealthCategory.NUTRITION -> tr("Nutrition")
        HealthCategory.OTHER -> tr("Other data")
    }

    /** What Android can send for the group: shorter than iOS' list, which names what only HealthKit keeps. */
    fun detail(c: HealthCategory) = when (c) {
        HealthCategory.ACTIVITY -> tr("Steps, distance, active energy, flights climbed")
        HealthCategory.HEART -> tr("Heart rate, resting heart rate, heart rate variability")
        HealthCategory.SLEEP -> tr("Time asleep and in bed, sleep stages")
        HealthCategory.WORKOUTS -> tr("Each workout: type, time, duration, energy, distance, heart rate")
        HealthCategory.BODY -> tr("Weight, body fat, height, lean body mass")
        HealthCategory.VITALS -> tr("Blood oxygen, respiratory rate, blood pressure, body temperature")
        HealthCategory.FITNESS -> tr("Cardio fitness (VO2 max)")
        HealthCategory.CYCLE -> tr("Basal body temperature")
        HealthCategory.NUTRITION -> tr("What you log: energy, water, caffeine, protein, carbohydrates, fat")
        HealthCategory.OTHER -> tr("Blood glucose")
        else -> ""
    }

    /** The groups Health Connect has something for. */
    val shown: List<HealthCategory> = listOf(
        HealthCategory.ACTIVITY, HealthCategory.HEART, HealthCategory.SLEEP, HealthCategory.WORKOUTS, HealthCategory.BODY,
        HealthCategory.VITALS, HealthCategory.FITNESS, HealthCategory.CYCLE, HealthCategory.NUTRITION, HealthCategory.OTHER,
    )

    fun depth(d: HealthHistoryDepth) = when (d) {
        HealthHistoryDepth.DAYS_30 -> tr("30 days")
        HealthHistoryDepth.DAYS_90 -> tr("90 days")
        HealthHistoryDepth.YEAR -> tr("1 year")
        HealthHistoryDepth.ALL -> tr("All history")
    }

    fun pause(p: SyncPause): String = when (p) {
        SyncPause.SignInRequired -> tr("Paused: sign in to this dashboard again. Health data is sent again once you open Conduit.")
        SyncPause.PluginMissing -> tr("Update the Conduit plugin on your Hermes host to share health data.")
        is SyncPause.PluginOff -> trf("Paused: %s", p.remedy)
        is SyncPause.Refused -> trf("Paused: the host refused health data (%s).", p.detail)
    }

    fun consent(profile: String, host: String) =
        trf("Conduit sends the health data you chose to the %s profile on %s, sealed end to end. It never goes through Conduit's notification relay, and Conduit's developer can't see it.", profile, host)
}

/**
 * Settings > Health: share what Health Connect holds with Hermes, by group, with a history depth.
 * Preserves Play prominent disclosure consent (`HealthSettingsText.consent`) and Health Connect
 * permission flow untouched.
 */
@Composable
fun HealthSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ConduitApp
    val controller = remember { app.healthController }
    val ui by controller.state.collectAsState()
    val prefs = ui.preferences

    LaunchedEffect(Unit) { controller.refreshEnvironment() }

    var draft by remember(prefs.categories) { mutableStateOf(prefs.categories) }
    var consent by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }

    // Health Connect's own permission screen: what the groups need, in one ask.
    val permissions = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        controller.refreshEnvironment()
        if (HealthConnectSource.hasAnyCategoryReadPermission(granted)) {
            if (prefs.isOn) controller.setCategories(draft) else controller.turnOn(draft)
        }
    }
    val backgroundPermission = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        controller.refreshEnvironment()
    }
    fun askAndApply() = permissions.launch(
        HealthConnectSource.permissionsFor(draft, includeBackground = ui.backgroundSupported == true),
    )

    val destination = prefs.destination ?: ui.destination
    val profile = destination?.profile ?: "default"
    val host = destination?.host.orEmpty()

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Health data for Hermes"),
        subtitle = if (prefs.isOn) trf("Sharing with %s", profile) else tr("Off by default"),
        onBack = onBack,
        anchorItemKeys = mapOf(
            tr("Sharing") to "health-sharing-status",
            tr("What to share") to "health-categories",
            tr("History") to "health-history",
            tr("Other profiles") to "health-other-profiles",
        ),
        actions = {
            SettingsStatusPill(
                label = if (prefs.isOn) tr("Sharing") else tr("Off"),
                color = if (prefs.isOn) ConduitColors.Success else ConduitColors.TextSecondary,
            )
        },
    ) {
        // E2EE privacy summary banner
        item(key = "health-e2ee") {
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(ConduitColors.Accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VerifiedUser,
                            contentDescription = null,
                            tint = ConduitColors.Accent,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = tr("Sealed end to end"),
                            style = MaterialTheme.typography.titleSmall,
                            color = ConduitColors.TextPrimary,
                        )
                        Text(
                            text = HealthSettingsText.consent(profile, host.ifBlank { tr("your Hermes host") }),
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                        )
                    }
                }
            }
        }

        if (ui.availability != HealthAvailability.AVAILABLE) {
            item(key = "health-unavailable") {
                SettingsNoticeBanner(
                    message = if (ui.availability == HealthAvailability.NEEDS_INSTALL_OR_UPDATE) {
                        tr("Install or update Health Connect from Google Play to share health data.")
                    } else {
                        tr("Health Connect isn't available on this phone.")
                    },
                )
            }
        }

        if (prefs.isOn) {
            item(key = "health-sharing-status") {
                ConduitSectionHeader(title = tr("Sharing"), horizontalPadding = 0.dp)
                ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsInfoRow(
                            label = tr("Destination"),
                            value = trf("%s on %s", profile, host.ifBlank { "—" }),
                        )
                        ui.sync.lastSyncMillis?.let {
                            ConduitHairlineDivider(insetStart = 14.dp)
                            SettingsInfoRow(
                                label = tr("Last synced"),
                                value = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)),
                            )
                        }
                        val bgStatus = if (ui.availability != HealthAvailability.AVAILABLE) null else when {
                            ui.backgroundSupported == false -> tr("Unavailable")
                            ui.backgroundSupported == true && ui.granted != null -> if (ui.backgroundSyncActive) tr("On") else tr("Off")
                            else -> null
                        }
                        bgStatus?.let { status ->
                            ConduitHairlineDivider(insetStart = 14.dp)
                            SettingsInfoRow(label = tr("Background sync"), value = status)
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ui.pause?.let {
                                SettingsNoticeBanner(message = HealthSettingsText.pause(it))
                            }
                            ui.lastError?.let {
                                SettingsNoticeBanner(message = it, isError = true)
                            }
                            val missingGroups = ui.availability == HealthAvailability.AVAILABLE && ui.granted != null &&
                                !ui.granted.orEmpty().containsAll(HealthConnectSource.categoryReadPermissionsFor(prefs.categories))
                            if (missingGroups) {
                                SettingsNoticeBanner(message = PhonePermissionCopy.health(), isError = true)
                            }
                            if (ui.availability == HealthAvailability.AVAILABLE && ui.backgroundSupported == true && ui.granted != null && !ui.hasBackgroundPermission) {
                                ConduitAccentButton(
                                    label = tr("Allow background sync"),
                                    icon = Icons.Rounded.VerifiedUser,
                                    style = AccentButtonStyle.TONAL,
                                    onClick = { backgroundPermission.launch(setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            ui.sync.backfillCursorMillis?.let { cursor ->
                                val target = ui.sync.historyStartMillis
                                if (target != null && cursor > target) {
                                    Footnote(
                                        trf(
                                            "Bringing in history: back to %s so far.",
                                            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(cursor)),
                                        ),
                                    )
                                }
                            }
                            ConduitAccentButton(
                                label = if (ui.syncing) tr("Syncing…") else tr("Sync now"),
                                icon = Icons.Rounded.Sync,
                                style = AccentButtonStyle.TONAL,
                                enabled = !ui.syncing,
                                onClick = { controller.sync(force = true) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }

        item(key = "health-categories") {
            ConduitSectionHeader(
                title = tr("What to share"),
                count = draft.size,
                horizontalPadding = 0.dp,
            )
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HealthSettingsText.shown.forEachIndexed { index, category ->
                        if (index > 0) ConduitHairlineDivider()
                        SettingsToggleRow(
                            title = HealthSettingsText.title(category),
                            subtitle = HealthSettingsText.detail(category),
                            icon = healthCategoryIcon(category),
                            iconTint = ConduitColors.Accent,
                            checked = category in draft,
                            enabled = ui.availability == HealthAvailability.AVAILABLE,
                            onCheckedChange = { on ->
                                draft = if (on) draft + category else draft - category
                                // Already sharing: a change applies at once (turning every group off stops sharing).
                                if (prefs.isOn) {
                                    if (draft.isEmpty()) controller.setCategories(draft) else askAndApply()
                                }
                            },
                        )
                    }
                    ConduitHairlineDivider(insetStart = 14.dp)
                    Box(modifier = Modifier.padding(14.dp)) {
                        Footnote(tr("Health Connect has no mobility, symptom or hearing data, and sends no detailed readings, so those groups from the iPhone app aren't here."))
                    }
                }
            }
        }

        item(key = "health-history") {
            ConduitSectionHeader(title = tr("History"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SettingsSegmentedBar(
                        options = HealthHistoryDepth.entries,
                        selectedOption = prefs.history,
                        labelOf = { depth ->
                            when (depth) {
                                HealthHistoryDepth.DAYS_30 -> tr("30d")
                                HealthHistoryDepth.DAYS_90 -> tr("90d")
                                HealthHistoryDepth.YEAR -> tr("1y")
                                HealthHistoryDepth.ALL -> tr("All")
                            }
                        },
                        descriptionOf = { HealthSettingsText.depth(it) },
                        onSelect = { controller.setHistory(it) },
                    )
                    Footnote(tr("How far back Conduit sends. Older than 30 days needs Health Connect's history permission."))
                }
            }
        }

        if (prefs.isOn) {
            item(key = "health-other-profiles") {
                ConduitSectionHeader(title = tr("Other profiles"), horizontalPadding = 0.dp)
                ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                    SettingsToggleRow(
                        title = tr("Other profiles"),
                        subtitle = trf(
                            "When this is on, other Hermes profiles on %s that are paired with this phone can read your health data.",
                            host.ifBlank { tr("this host") },
                        ),
                        icon = Icons.Rounded.Group,
                        iconTint = ConduitColors.AuraText,
                        checked = prefs.otherProfiles,
                        onCheckedChange = { controller.setOtherProfiles(it) },
                    )
                }
            }
        }

        item(key = "health-toggle-action") {
            if (!prefs.isOn) {
                ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ConduitAccentButton(
                            label = tr("Turn on sharing"),
                            icon = Icons.Rounded.Favorite,
                            style = AccentButtonStyle.PRIMARY,
                            enabled = draft.isNotEmpty() && ui.availability == HealthAvailability.AVAILABLE && destination != null,
                            onClick = { consent = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (ui.deletePending) {
                            Footnote(tr("Sharing is off. The host couldn't be reached, so Conduit deletes the data there the next time it connects."))
                        } else {
                            Footnote(tr("Sharing is off."))
                        }
                    }
                }
            } else {
                ConduitAccentButton(
                    label = tr("Turn off sharing"),
                    icon = Icons.Rounded.Close,
                    style = AccentButtonStyle.DESTRUCTIVE,
                    onClick = { confirmOff = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (consent) {
        AlertDialog(
            onDismissRequest = { consent = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = tr("Health data for Hermes"),
                    style = MaterialTheme.typography.titleMedium,
                    color = ConduitColors.TextPrimary,
                )
            },
            text = {
                Text(
                    text = HealthSettingsText.consent(profile, host.ifBlank { tr("your Hermes host") }),
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { consent = false; askAndApply() }) {
                    Text(tr("Turn on"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { consent = false }) {
                    Text(tr("Not now"), color = ConduitColors.TextSecondary)
                }
            },
        )
    }

    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = tr("Turn off sharing"),
                    style = MaterialTheme.typography.titleMedium,
                    color = ConduitColors.TextPrimary,
                )
            },
            text = {
                Text(
                    text = tr("Conduit stops sending health data. Delete what the host already has too?"),
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmOff = false; controller.turnOff(deleteFromHost = true) }) {
                    Text(tr("Turn off and delete"), color = ConduitColors.Destructive, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { confirmOff = false; controller.turnOff(deleteFromHost = false) }) {
                        Text(tr("Turn off, keep it"), color = ConduitColors.Accent)
                    }
                    TextButton(onClick = { confirmOff = false }) {
                        Text(tr("Cancel"), color = ConduitColors.TextSecondary)
                    }
                }
            },
        )
    }
}

private fun healthCategoryIcon(category: HealthCategory): ImageVector = when (category) {
    HealthCategory.ACTIVITY -> Icons.AutoMirrored.Rounded.DirectionsRun
    HealthCategory.HEART -> Icons.Rounded.Favorite
    HealthCategory.SLEEP -> Icons.Rounded.Bedtime
    HealthCategory.WORKOUTS -> Icons.Rounded.FitnessCenter
    HealthCategory.BODY -> Icons.Rounded.MonitorWeight
    HealthCategory.VITALS -> Icons.Rounded.MonitorHeart
    HealthCategory.FITNESS -> Icons.Rounded.Speed
    HealthCategory.CYCLE -> Icons.Rounded.CalendarMonth
    HealthCategory.NUTRITION -> Icons.Rounded.Restaurant
    else -> Icons.Rounded.Science
}
