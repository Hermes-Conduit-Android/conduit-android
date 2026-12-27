package app.conduit.android.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.health.HealthAvailability
import app.conduit.android.health.HealthConnectSource
import app.conduit.android.health.HealthController
import app.conduit.android.launch.AgentWidgetRefresh

internal fun AgentWidgetSpec.healthDisclosure() = trf(
    "Reads %s from Health Connect on this phone. The widget never sends these totals anywhere.",
    health.joinToString { it.label() },
)

internal fun healthNotice(context: Context): String? = when (HealthController.readAvailability(context)) {
    HealthAvailability.NEEDS_INSTALL_OR_UPDATE -> tr("Install or update Health Connect to show these totals.")
    HealthAvailability.UNAVAILABLE -> tr("Health Connect is unavailable on this phone.")
    HealthAvailability.AVAILABLE -> null
}

@Composable
internal fun AgentWidgetHealthDialog(record: AgentWidgetRecord, done: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val totals = record.spec.health
    val requested = remember(totals) { totals.map { HealthConnectSource.readPermission(it.metric) }.toSet() }
    val background = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    val supported = remember { HealthController.readBackgroundSupported(context) == true }
    var granted by remember { mutableStateOf(emptySet<String>()) }
    var revision by remember { mutableStateOf(0) }
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { revision++ }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(record.nonce, totals, revision) {
        loading = true
        val permissions = AgentWidgetRefresh.healthPermissions(context)
        granted = permissions.orEmpty()
        if (app?.appLock?.locked?.value != true) {
            val health = AgentWidgetRefresh.readHealth(context, record, foreground = true, permissions = permissions)
            if (app?.appLock?.locked?.value != true) AgentWidgetRefresh.saveHealth(context, record, health)
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr("Widget health access")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(record.spec.healthDisclosure())
                if (!granted.containsAll(requested)) {
                    TextButton(enabled = !loading, onClick = { ask.launch(requested - granted) }) {
                        Text(tr("Allow reading totals"))
                    }
                }
                if (requested.any { it in granted } && supported && background !in granted) {
                    Text(tr("Optional. Let the widget update while Conduit is closed."))
                    TextButton(enabled = !loading, onClick = { ask.launch(setOf(background)) }) {
                        Text(tr("Allow background reading"))
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !loading, onClick = done) { Text(tr("Done")) } },
    )
}
