package app.conduit.android.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.compose.BackHandler
import app.conduit.android.computer.DesktopOffer
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.SettingsSubpageScaffold

/**
 * Settings > Conduit for desktop (iOS `ConduitDesktopSettingsDetail`): what it is, whether it has used this Hermes,
 * its download link, and Pair a Computer.
 */
@Composable
fun ConduitDesktopScreen(
    /** Whether it has used this Hermes; null when that can't be told. */
    readDesktopSeen: suspend () -> Boolean?,
    connected: Boolean,
    onPairComputer: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var seen by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(connected) { if (connected) seen = readDesktopSeen() }
    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Conduit for desktop"),
        onBack = onBack,
        anchorItemKeys = mapOf(
            tr("Conduit for desktop") to "desktop-about",
            tr("Pair a Computer") to "desktop-pair",
        ),
    ) {
        item(key = "desktop-about") {
            InfoSection(tr("Conduit for desktop")) {
                Footnote(tr("The same chats, bots and calls on your Windows PC, Mac or Linux computer, with a coding workspace."))
                seen?.let {
                    Footnote(if (it) tr("Conduit for desktop has used this Hermes.") else tr("Conduit for desktop hasn't used this Hermes yet."))
                }
                ShareDesktopLinkButton { shareDesktopLink(context) }
                LinkRow("hermesconduit.app/desktop", DesktopOffer.DOWNLOAD_URL)
            }
        }
        item(key = "desktop-pair") {
            InfoSection(tr("Pair a Computer")) {
                Footnote(tr("Once it's installed, choose Pair with your iPhone on the computer and scan its code from here. It signs in with this phone's sign-ins."))
                ActionButton(tr("Pair a Computer"), ConduitColors.Accent, onClick = onPairComputer)
            }
        }
    }
}

/** Whether Chats offers Conduit for desktop now, asked again on each return to the app, so a later day counts. */
@Composable
internal fun rememberDesktopOffer(connection: ConduitConnection, dashboardUrl: String, connected: Boolean): MutableState<Boolean> {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val offers = remember(dashboardUrl) { mutableStateOf(false) }
    LaunchedEffect(dashboardUrl, connected) {
        if (!connected) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            offers.value = DesktopOffer(context).shouldOffer(connection.currentDashboardRequest())
        }
    }
    return offers
}

/** Offers Conduit for desktop once, under the last chat ([DesktopOffer]); sharing its link or closing it ends the offer. */
@Composable
internal fun ConduitDesktopCard(onRetire: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    ConduitChatCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 6.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Conduit is on your computer too"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ConduitColors.TextPrimary,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                IconButton(onClick = onRetire) {
                    Icon(Icons.Rounded.Close, contentDescription = tr("Dismiss"), tint = ConduitColors.TextSecondary)
                }
            }
            Column(Modifier.padding(end = 10.dp)) {
                Footnote(tr("The same chats and bots on Windows, Mac or Linux. Once it's installed, pair it from Settings in a few seconds."))
                ShareDesktopLinkButton(Modifier.padding(top = 10.dp)) {
                    shareDesktopLink(context)
                    onRetire()
                }
            }
        }
    }
}

@Composable
private fun ShareDesktopLinkButton(modifier: Modifier = Modifier, onClick: () -> Unit) = ConduitAccentButton(
    label = tr("Send the Link to Your Computer"),
    onClick = onClick,
    icon = Icons.Rounded.Share,
    style = AccentButtonStyle.TONAL,
    modifier = modifier.fillMaxWidth(),
)

private fun shareDesktopLink(context: Context) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, DesktopOffer.DOWNLOAD_URL)
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
}
