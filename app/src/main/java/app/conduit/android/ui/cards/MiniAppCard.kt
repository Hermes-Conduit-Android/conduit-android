package app.conduit.android.ui.cards

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ConduitApp
import app.conduit.android.ui.LocalFarDashboard
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppSpec
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.MiniAppActivity
import app.conduit.android.launch.MiniAppAsk
import app.conduit.android.launch.MiniAppServer
import app.conduit.android.ui.farAuthorProfile
import app.conduit.android.ui.theme.ConduitColors

/**
 * The chat card for a mini app the agent wrote in a ```conduit-app fence:
 * its icon and what it may do, with **Install app** (opens it in Chrome from
 * Conduit's local web server, where Chrome installs it as a real app) and
 * **Open** (Conduit's own viewer). **Add a shortcut instead** pins a launcher
 * shortcut to the viewer; it's the main button when the dashboard uses App
 * Lock, since an installed app runs outside Conduit. Every action saves the
 * app first; a page that changes a saved app shows **Use this version**.
 */
@Composable
fun MiniAppCard(spec: MiniAppSpec, authorProfile: String? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as? ConduitApp
    val far = LocalFarDashboard.current
    val dashboard = far?.id ?: app?.dashboardRegistry?.activeId().orEmpty()
    // The app asks the bot whose chat wrote it; the active profile only when that's unknown.
    val profile = if (far != null) farAuthorProfile(far, authorProfile) else authorProfile?.trim()?.takeIf { it.isNotEmpty() }
        ?: app?.connection?.savedCredentials()?.profile
        ?: app?.credentialStore?.load()?.profile
        ?: "default"
    val revision by MiniAppStore.revision.collectAsState()
    val saved = remember(spec, revision, dashboard) {
        MiniAppStore.idFor(context, spec, dashboard)?.let { MiniAppStore.get(context, it) }
            ?.takeIf { it.dashboardId.equals(dashboard, ignoreCase = true) }
    }
    // An older card in the chat offers its own version back, so it doesn't say "update".
    val changed = saved != null && saved.spec.html != spec.html
    var note by remember(spec) { mutableStateOf<String?>(null) }
    val preview = remember(spec) { MiniAppActivity.icon(MiniAppRecord(spec.id, spec, "", "", 0L)).asImageBitmap() }
    // An installed app runs outside Conduit, so a dashboard behind App Lock only gets shortcuts.
    val lockGuarded = remember(dashboard) {
        app?.let { MiniAppAsk.guardedByAppLock(it, MiniAppRecord(spec.id, spec, dashboard, profile, 0L)) } == true
    }

    fun pinShortcut(record: MiniAppRecord): String =
        if (MiniAppActivity.pin(context, record)) tr("Finish placing it on your home screen.")
        else tr("Your launcher can't add icons. Open the app from this card instead.")

    fun save(): MiniAppRecord? {
        if (dashboard.isBlank()) {
            Toast.makeText(context, tr("Sign in to a dashboard first"), Toast.LENGTH_LONG).show()
            return null
        }
        val record = MiniAppStore.createOrUpdate(context, spec, dashboard, profile)
        if (record == null) {
            Toast.makeText(context, tr("Couldn't save the app. Try again."), Toast.LENGTH_LONG).show()
            return null
        }
        // Keep an existing home-screen icon pointing at this instance (a profile change makes a new one).
        MiniAppActivity.refreshShortcut(context, record)
        return record
    }

    CardFrame(title = spec.title, source = null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    bitmap = preview,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Text(text = tr("Mini app"), color = ConduitColors.TextSecondary, fontSize = 13.sp)
            }
            Text(text = tr("What this app can do:"), color = ConduitColors.TextSecondary, fontSize = 11.sp)
            for (line in listOf(
                tr("Runs on this phone and can use the internet"),
                trf("Ask %s for answers, up to %s times a day", profile, MiniAppLogic.DAILY_CALL_CAP),
                if (lockGuarded) tr("Opens inside Conduit, behind App Lock") else tr("Installs as its own app through Chrome"),
            )) {
                Text(text = "• $line", color = ConduitColors.TextSecondary, fontSize = 12.sp)
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MiniAppButton(
                    label = when {
                        changed -> tr("Use this version")
                        lockGuarded -> tr("Add to home screen")
                        else -> tr("Install app")
                    },
                    primary = true,
                    modifier = Modifier.weight(1f),
                ) {
                    val record = save() ?: return@MiniAppButton
                    note = when {
                        lockGuarded -> pinShortcut(record)
                        saved != null && saved.instance != record.instance ->
                            if (MiniAppServer.openInBrowser(context, record))
                                tr("Saved. The old installation is retired; Chrome opens the new version to install again.")
                            else tr("Saved. The old installation is retired; install this version again.")
                        changed -> tr("Saved. Its icon and any installed copy open this version (an installed copy updates the next time it opens while Conduit is running).")
                        MiniAppServer.openInBrowser(context, record) ->
                            tr("Chrome opens the app. Tap Install app in Chrome's menu (⋮) to add it to your home screen and app drawer.")
                        else -> tr("Couldn't start Conduit's app server. Add a shortcut instead.")
                    }
                }
                Spacer(Modifier.width(8.dp))
                MiniAppButton(label = tr("Open"), primary = false, modifier = Modifier.weight(1f)) {
                    save()?.let { MiniAppActivity.open(context, it.id, it.instance) }
                    note = null
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (!lockGuarded && !changed) {
                    Text(
                        text = tr("Add a shortcut instead"),
                        color = ConduitColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { save()?.let { note = pinShortcut(it) } },
                    )
                }
                if (saved != null) {
                    Text(
                        text = tr("Remove app"),
                        color = ConduitColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable {
                            note = if (MiniAppActivity.remove(context, saved)) {
                                tr("Removed. If you installed it, uninstall it from your home screen too.")
                            } else {
                                tr("Couldn't remove the app. Try again.")
                            }
                        },
                    )
                }
            }
            note?.let { Text(text = it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun MiniAppButton(label: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (primary) ConduitColors.OnAccent else ConduitColors.TextPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (primary) ConduitColors.Accent else ConduitColors.CardFill)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
    )
}
