package app.conduit.android.ui

import app.conduit.android.data.Credentials
import app.conduit.android.launch.WidgetConversationReference
import app.conduit.android.launch.WidgetLaunchAction
import app.conduit.android.launch.WidgetLaunchLink
import kotlinx.coroutines.CancellationException

/** What AppNav should do after resolving a pending widget or shortcut launch link. */
internal sealed interface WidgetLaunchOutcome {
    data object Ignore : WidgetLaunchOutcome
    data object AwaitingUnlock : WidgetLaunchOutcome
    data object VoiceInCurrentChat : WidgetLaunchOutcome
    data class OpenStoredChat(val reference: WidgetConversationReference) : WidgetLaunchOutcome
    data class OpenNewChat(val requestVoice: Boolean, val voiceProfile: String? = null, val voiceDashboardId: String? = null) : WidgetLaunchOutcome
}

/**
 * Resolves a `WidgetLaunchBus` link, switching to its saved dashboard and
 * profile when needed without bypassing the biometric lock or landing on a
 * wrong dashboard (iOS `WidgetLaunchCoordinator` / `AppState+WidgetLaunch`).
 */
internal suspend fun resolveWidgetLaunch(
    link: WidgetLaunchLink,
    currentRoute: String?,
    activeDashboardId: String?,
    credentialsForDashboard: (String) -> Credentials?,
    currentCredentials: () -> Credentials?,
    needsUnlock: (Credentials) -> Boolean,
    requestUnlock: (Credentials) -> Unit,
    switchDashboard: suspend (String, Credentials) -> Unit,
    switchProfile: suspend (Credentials) -> Unit,
    saveCredentials: (Credentials) -> Unit,
    currentChatProfile: String? = null,
): WidgetLaunchOutcome {
    val onChat = currentRoute != null && (currentRoute.startsWith("chat") || currentRoute.startsWith("project-chat"))
    return when (link.action) {
        WidgetLaunchAction.Open -> WidgetLaunchOutcome.Ignore
        WidgetLaunchAction.Resume -> link.reference?.let(WidgetLaunchOutcome::OpenStoredChat) ?: WidgetLaunchOutcome.Ignore
        WidgetLaunchAction.NewChat, WidgetLaunchAction.Talk -> {
            val talk = link.action == WidgetLaunchAction.Talk
            val ws = link.workspace ?: return if (talk && onChat) WidgetLaunchOutcome.VoiceInCurrentChat
            else WidgetLaunchOutcome.OpenNewChat(requestVoice = talk)
            val switchDash = ws.dashboardId != activeDashboardId
            val base = (if (switchDash) credentialsForDashboard(ws.dashboardId) else currentCredentials())
                ?: return WidgetLaunchOutcome.Ignore
            if (needsUnlock(base)) {
                requestUnlock(base)
                return WidgetLaunchOutcome.AwaitingUnlock
            }
            val switchProf = ws.profile != base.profile
            val target = if (switchProf) base.copy(profile = ws.profile) else base
            try {
                if (switchDash) {
                    switchDashboard(ws.dashboardId, target)
                } else if (switchProf) {
                    switchProfile(target)
                    saveCredentials(target)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return WidgetLaunchOutcome.Ignore
            }
            val sameChatProfile = currentChatProfile == null || currentChatProfile == ws.profile
            when {
                talk && !switchDash && !switchProf && onChat && sameChatProfile -> WidgetLaunchOutcome.VoiceInCurrentChat
                talk -> WidgetLaunchOutcome.OpenNewChat(true, ws.profile, ws.dashboardId)
                else -> WidgetLaunchOutcome.OpenNewChat(false)
            }
        }
    }
}
