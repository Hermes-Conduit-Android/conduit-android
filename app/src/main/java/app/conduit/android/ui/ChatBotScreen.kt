package app.conduit.android.ui

import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.conduit.android.data.BotScreenSupport
import app.conduit.android.data.BotWorkStore
import app.conduit.android.proto.BotProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * The chat menu's "Bot's Screen" (iOS `V2ConversationMenu`,
 * V2ConversationScreen.swift:1339-1358): shown only once the chat's bot's
 * host said it can have a screen, and opening that screen full-screen.
 */
@Composable
internal fun rememberChatBotScreenSupport(
    connection: ConduitConnection,
    bot: BotProfile?,
    connected: Boolean,
): Boolean {
    val api = remember(connection) { connection.botScreenApi() }
    var supported by remember(api, bot?.name) { mutableStateOf(false) }
    LaunchedEffect(api, bot?.name, connected) {
        val profile = bot?.name ?: return@LaunchedEffect
        if (api == null || !connected || supported) return@LaunchedEffect
        // iOS `BotScreenSupport.check`: a failed read is tried again a few
        // times, 15 seconds apart, while still on this server.
        repeat(MAX_RETRIES + 1) { attempt ->
            val outcome = try {
                BotScreenSupport.of(api.status(profile))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                BotScreenSupport.of(e)
            }
            when (outcome) {
                is BotScreenSupport.Outcome.Answered -> { supported = outcome.supported; return@LaunchedEffect }
                BotScreenSupport.Outcome.Unreadable -> return@LaunchedEffect
                BotScreenSupport.Outcome.Retryable -> if (attempt < MAX_RETRIES) delay(RETRY_DELAY_MS)
            }
        }
    }
    return supported
}

/** The bot's screen full-screen, as the Bots tab opens it (`SessionsScreen`). */
@Composable
internal fun ChatBotScreenDialog(
    connection: ConduitConnection,
    bot: BotProfile,
    onDismiss: () -> Unit,
    botWorkStore: BotWorkStore? = null,
    chatSessionIds: Set<String> = emptySet(),
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            (view.parent as? DialogWindowProvider)?.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            onDispose {}
        }
        BotScreenScreen(
            connection = connection,
            bot = bot,
            onBack = onDismiss,
            botWorkStore = botWorkStore,
            chatSessionIds = chatSessionIds,
        )
    }
}

private const val MAX_RETRIES = 3
private const val RETRY_DELAY_MS = 15_000L
