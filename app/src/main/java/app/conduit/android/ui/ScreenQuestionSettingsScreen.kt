package app.conduit.android.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.text.format.DateUtils
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.AskScreenIntent
import app.conduit.android.launch.AskScreenTileService
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold

/**
 * Settings > Ask Hermes About Screen: Quick Settings tile setup, automation
 * entry details, relative Last used timestamp, and how screenshots behave in
 * voice and chat. Matches iOS `ScreenQuestionSettingsSection` and
 * `ScreenQuestionHowItWorksSection`.
 */
@Composable
fun ScreenQuestionSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lastUsed = (context.applicationContext as? ConduitApp)?.screenQuestions?.lastUsedAtMs?.collectAsStateWithLifecycle()?.value
    var resumeTick by remember { mutableIntStateOf(0) }
    var tileNotice by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var addingTile by remember { mutableStateOf(false) }

    // Refresh the relative "Last used" label when returning from running the tile or intent.
    LifecycleResumeEffect(Unit) {
        resumeTick++
        onPauseOrDispose {}
    }

    SettingsSubpageScaffold(
        title = tr("Ask Hermes About Screen"),
        onBack = onBack,
        anchorItemKeys = mapOf(tr("Setup") to "setup", tr("How it works") to "how-it-works"),
    ) {
        item(key = "setup") {
            ConduitSectionHeader(title = tr("Setup"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(ConduitSpacing.ScreenHorizontal),
                    verticalArrangement = Arrangement.spacedBy(ConduitSpacing.MD),
                ) {
                    Text(
                        text = tr("Tap the Quick Settings tile in any app and Conduit captures the screen, ready for your question."),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                    )

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        ConduitAccentButton(
                            label = tr("Add Quick Settings tile"),
                            icon = Icons.Rounded.Add,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !addingTile,
                            onClick = {
                                addingTile = true
                                requestAddAskScreenTile(context) { notice ->
                                    addingTile = false
                                    tileNotice = notice
                                }
                            },
                        )
                        tileNotice?.let { (message, isError) ->
                            SettingsNoticeBanner(message = message, isError = isError, isPositive = !isError)
                        }
                    }

                    ScreenQuestionSubheading(tr("Add 'Ask about screen' to Quick Settings"))
                    Text(
                        text = tr("Swipe down twice from the top of your screen, tap Edit, and drag Ask about screen into Quick Settings."),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                    )

                    ScreenQuestionSubheading(tr("Other ways to run it"))
                    ScreenQuestionBullet(
                        Icons.Rounded.PhotoCamera,
                        tr("Quick Settings: pull down the shade and tap Ask about screen."),
                    )
                    ScreenQuestionBullet(
                        Icons.Rounded.Bolt,
                        trf("Automation apps: launch %s with an optional image URI.", AskScreenIntent.ACTION_ASK_ABOUT_SCREEN),
                    )

                    val lastUsedLabel = tr("Last used")
                    val notRunYet = tr("Not run yet. Once it runs, it shows here.")
                    val statusText = if (lastUsed != null) {
                        val relative = remember(lastUsed, resumeTick) {
                            DateUtils.getRelativeTimeSpanString(
                                lastUsed, maxOf(lastUsed, System.currentTimeMillis()), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
                            ).toString()
                        }
                        "$lastUsedLabel $relative"
                    } else {
                        notRunYet
                    }
                    Text(statusText, style = MaterialTheme.typography.bodySmall.tabularNumbers(), color = ConduitColors.TextSecondary)
                }
            }
        }

        item(key = "how-it-works") {
            ConduitSectionHeader(title = tr("How it works"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(ConduitSpacing.ScreenHorizontal),
                    verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
                ) {
                    ScreenQuestionBullet(
                        Icons.Rounded.GraphicEq,
                        tr("The screenshot opens in your voice mode. Close voice to type instead; the screenshot stays attached."),
                    )
                    ScreenQuestionBullet(
                        Icons.Rounded.EditNote,
                        tr("It joins the chat you used in the last 5 minutes, or a new chat. Tap New Chat beside the screenshot to move it to a fresh one."),
                    )
                    ScreenQuestionBullet(
                        Icons.Rounded.Shield,
                        tr("Windows that mark themselves private appear blank in captures; Conduit respects Android's screen privacy boundary."),
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreenQuestionSubheading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = ConduitColors.TextPrimary,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun ScreenQuestionBullet(icon: ImageVector, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ConduitSpacing.SM),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.padding(top = 2.dp).size(16.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, modifier = Modifier.weight(1f))
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun requestAddAskScreenTile(context: Context, onResult: (Pair<String, Boolean>?) -> Unit) {
    val fallback = tr("Couldn't open the Quick Settings prompt. Add the tile from the Quick Settings editor instead.")
    val manager = context.getSystemService(StatusBarManager::class.java) ?: return onResult(fallback to true)
    runCatching {
        manager.requestAddTileService(
            ComponentName(context, AskScreenTileService::class.java),
            tr("Ask about screen"),
            Icon.createWithResource(context, R.drawable.ic_qs_ask_screen),
            context.mainExecutor,
        ) { result ->
            onResult(
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                        tr("Added Ask about screen to Quick Settings.") to false
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        tr("Ask about screen is already in Quick Settings.") to false
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                    else -> tr("Couldn't add the tile automatically. Add it from the Quick Settings editor instead.") to true
                },
            )
        }
    }.onFailure { onResult(fallback to true) }
}
