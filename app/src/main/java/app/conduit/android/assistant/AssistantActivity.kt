package app.conduit.android.assistant

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.StageResult
import app.conduit.android.data.tr
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.proto.Role
import app.conduit.android.push.VisibleChat
import app.conduit.android.ui.AppLanguageController
import app.conduit.android.ui.BiometricAuth
import app.conduit.android.ui.ChatViewModel
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.SessionsViewModel
import app.conduit.android.ui.VoiceLaunch
import app.conduit.android.ui.resolveLinkedBotChat
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AssistantMode { Voice, Keyboard }

sealed interface AssistantGate {
    data object Checking : AssistantGate
    data object SignedOut : AssistantGate
    data object Locked : AssistantGate
    data object Ready : AssistantGate
}

data class AssistantSession(val chat: ChatViewModel, val profile: String)

private const val MAX_SCREENSHOT_EDGE = 1920
private const val SCREENSHOT_QUALITY = 85
private const val NEW_CHAT_URI = "conduit://new"
private val PROFILE_TOKEN = Regex("[A-Za-z0-9_.:-]{1,128}")

/** Test seam; production leaves everything null and uses the real ConduitApp. */
internal object AssistantActivityTestHooks {
    @Volatile var signedIn: Boolean? = null
    @Volatile var locked: Boolean? = null
    @Volatile var appLockEnabled: Boolean? = null
    @Volatile var keyguardLocked: Boolean? = null
    @Volatile var contextStore: AssistantContextStore? = null
    @Volatile var biometric: (suspend (FragmentActivity, String) -> Boolean)? = null
    @Volatile var onVisibleChat: ((profile: String, sessionIds: Set<String>) -> Unit)? = null
    @Volatile var onVisibleChatCleared: (() -> Unit)? = null

    fun reset() {
        signedIn = null; locked = null; appLockEnabled = null; keyguardLocked = null
        contextStore = null; biometric = null; onVisibleChat = null; onVisibleChatCleared = null
    }
}

/**
 * Translucent assistant overlay over the current app. Enforces sign-in, App Lock and
 * Keyguard policy before creating a [ChatViewModel], then shares its connection and voice stack.
 */
class AssistantActivity : FragmentActivity() {
    private val app get() = application as? ConduitApp
    private val keyguard get() = getSystemService(KeyguardManager::class.java)
    internal val assistantPrefs: AssistantPrefs by lazy { app?.assistantPrefs ?: AssistantPrefs(applicationContext) }
    internal val contextStore: AssistantContextStore? get() = AssistantActivityTestHooks.contextStore ?: app?.assistantContext

    internal var gate: AssistantGate by mutableStateOf(AssistantGate.Checking)
    private var _session by mutableStateOf<AssistantSession?>(null)
    internal var session: AssistantSession?
        get() = _session
        set(value) {
            _session = value
            syncVisibleChat()
        }
    internal var loadingConversation: Boolean by mutableStateOf(false)
    internal var errorMessage: String? by mutableStateOf(null)
    internal var profiles: List<String> by mutableStateOf(emptyList())
    internal var lockScreenMode: Boolean by mutableStateOf(false)
    internal var unlocking: Boolean by mutableStateOf(false)
    internal var sendingPrompt: Boolean by mutableStateOf(false)
    internal var token: String? by mutableStateOf(null)
    internal var launchGeneration: Int by mutableIntStateOf(0)

    private var prepareJob: Job? = null
    private var visibleOwner: ChatViewModel? = null
    private var visibleChatJob: Job? = null
    private var visibleChatStarted = false
    private var voiceHeld = false
    private var receiverRegistered = false
    private var launchId: String = UUID.randomUUID().toString()
    @Volatile internal var activeDictation: AssistantDictationController? = null

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) handleLockscreenOrScreenOff()
        }
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguageController.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        token = savedInstanceState?.getString(EXTRA_TOKEN) ?: intent?.getStringExtra(EXTRA_TOKEN)
        launchId = savedInstanceState?.getString(EXTRA_LAUNCH_ID) ?: launchId
        setContent { ConduitTheme { AssistantOverlay(this) } }
        lifecycleScope.launch { contextStore?.lockShown?.collect { handleLockscreenOrScreenOff() } }
        registerScreenOffReceiver(); beginLaunch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        val newToken = intent.getStringExtra(EXTRA_TOKEN)
        token = newToken
        if (newToken == null) contextStore?.clear()
        launchId = UUID.randomUUID().toString()
        launchGeneration++
        activeDictation?.close(); setVoiceActive(false); clearVisibleChat(); session = null
        errorMessage = null; beginLaunch()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        token?.let { outState.putString(EXTRA_TOKEN, it) }
        outState.putString(EXTRA_LAUNCH_ID, launchId)
    }

    override fun onStart() {
        super.onStart()
        visibleChatStarted = true
        syncVisibleChat()
    }

    override fun onResume() { super.onResume(); app?.connection?.foregrounded() }

    override fun onStop() {
        visibleChatStarted = false
        visibleChatJob?.cancel()
        visibleChatJob = null
        clearVisibleChat()
        super.onStop()
        app?.takeIf { !it.hasForegroundActivity() }?.connection?.enteredBackground()
    }

    override fun onDestroy() {
        visibleChatJob?.cancel()
        visibleChatJob = null
        clearVisibleChat()
        prepareJob?.cancel()
        if (receiverRegistered) { runCatching { unregisterReceiver(screenOffReceiver) }; receiverRegistered = false }
        activeDictation = null
        if (voiceHeld) { voiceHeld = false; app?.wake?.microphoneHeld = false }
        if (isFinishing) contextStore?.clear()
        super.onDestroy()
    }

    private fun isSignedInLive() = AssistantActivityTestHooks.signedIn ?: (savedCredentials() != null)

    private fun beginLaunch() {
        if (isFinishing) return
        val locked = AssistantActivityTestHooks.keyguardLocked ?: (keyguard?.isKeyguardLocked == true)
        lockScreenMode = locked && assistantPrefs.lockScreenAllowed(appLockEnabled())
        setOverLockscreen(lockScreenMode)
        when {
            lockScreenMode -> proceedAfterGate()
            locked -> { gate = AssistantGate.Checking; dismissKeyguardThen { proceedAfterGate() } }
            else -> proceedAfterGate()
        }
    }

    private fun dismissKeyguardThen(onCancelled: () -> Unit = ::closeOverlay, onDismissed: () -> Unit) {
        val manager = keyguard ?: return onCancelled()
        runCatching {
            manager.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { if (!isFinishing && !isDestroyed) onDismissed() }
                override fun onDismissCancelled() = onCancelled()
                override fun onDismissError() = onCancelled()
            })
        }.onFailure { onCancelled() }
    }

    @Suppress("DEPRECATION")
    private fun setOverLockscreen(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(enabled)
        } else if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
    }

    private fun proceedAfterGate() {
        if (isFinishing || isDestroyed) return
        val locked = AssistantActivityTestHooks.locked
            ?: (app?.appLock?.locked?.value == true || app?.appLock?.needsUnlock(savedCredentials()) == true)
        if (!isSignedInLive()) { session = null; gate = AssistantGate.SignedOut; return }
        if (locked) { session = null; gate = AssistantGate.Locked; return }
        gate = AssistantGate.Ready
        token?.let { contextStore?.extendSession(it) }
        prepareSession()
    }

    internal fun unlock() {
        if (unlocking || gate != AssistantGate.Locked) return
        unlocking = true
        lifecycleScope.launch {
            try {
                val ok = AssistantActivityTestHooks.biometric?.invoke(this@AssistantActivity, tr("Unlock Conduit"))
                    ?: BiometricAuth.authenticate(this@AssistantActivity, tr("Unlock Conduit"))
                if (ok) {
                    app?.let { conduit ->
                        conduit.appLock.unlocked()
                        conduit.credentialStore.load()?.let { saved ->
                            conduit.connection.resumeSaved(saved); conduit.phoneSyncController.onAppOpened()
                        }
                    }
                    proceedAfterGate()
                }
            } finally { unlocking = false }
        }
    }

    private fun appLockEnabled(): Boolean =
        AssistantActivityTestHooks.appLockEnabled ?: (savedCredentials()?.requireBiometric == true)

    private fun savedCredentials() = app?.credentialStore?.load() ?: app?.connection?.savedCredentials()

    private fun activeProfile(): String =
        savedCredentials()?.profile?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    private fun prepareSession() {
        if (gate != AssistantGate.Ready) return
        val app = app ?: return
        prepareJob?.cancel()
        loadingConversation = true
        errorMessage = null
        prepareJob = lifecycleScope.launch {
            try {
                val current = activeProfile()
                val profile = if (lockScreenMode) current else ensureProfile(app, assistantPrefs.conversationProfile ?: current)
                val built = buildSession(app, profile)
                if (isFinishing || isDestroyed) return@launch
                session = built
                profiles = loadProfiles(app, built.profile)
                loadingConversation = false
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingConversation = false
                errorMessage = t.message ?: tr("Conduit couldn't open the assistant chat.")
            }
        }
    }

    private suspend fun switchProfile(app: ConduitApp, target: String): Boolean {
        val credentials = app.connection.savedCredentials() ?: app.credentialStore.load() ?: return false
        if (credentials.profile.equals(target, ignoreCase = true)) return true
        val switched = credentials.copy(profile = target)
        return runCatchingDashboard {
            app.connection.switchProfile(switched)
            app.credentialStore.save(switched)
        }.isSuccess
    }

    private suspend fun ensureProfile(app: ConduitApp, requested: String): String {
        val current = activeProfile()
        if (requested.isBlank() || requested.equals(current, ignoreCase = true)) return current
        return if (switchProfile(app, requested)) requested else current
    }

    private suspend fun buildSession(app: ConduitApp, profile: String): AssistantSession {
        val connection = app.conduitConnection
        if (assistantPrefs.conversationTarget == AssistantConversationTarget.BotChat && !lockScreenMode) {
            resolveLinkedBotChat(connection, profile)?.let { (stored, botProfile) ->
                val chat = viewModel("assistant-bot-$botProfile-$stored-$launchId") {
                    ChatViewModel.forStored(
                        connection, stored, app.chatCache, profile = botProfile,
                        dashboardIdProvider = { app.dashboardRegistry.activeId() }, hermesInboxStore = app.hermesInboxStore,
                    )
                }
                return AssistantSession(chat, botProfile)
            }
        }
        val chat = viewModel("assistant-new-$profile-$launchId") {
            ChatViewModel.forNew(
                connection, cache = app.chatCache, profile = profile,
                dashboardIdProvider = { app.dashboardRegistry.activeId() }, hermesInboxStore = app.hermesInboxStore,
            )
        }
        return AssistantSession(chat, profile)
    }

    private suspend fun loadProfiles(app: ConduitApp, profile: String): List<String> = SessionsViewModel.orderProfiles(
        runCatchingDashboard { app.conduitConnection.profiles() }.getOrDefault(emptyList()) + profile,
        fallback = listOf(profile),
    )

    private fun viewModel(key: String, create: () -> ChatViewModel): ChatViewModel =
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = create() as T
        }).get(key, ChatViewModel::class.java)

    internal fun selectProfile(picked: String) {
        if (lockScreenMode || gate != AssistantGate.Ready || loadingConversation) return
        val current = session ?: return
        val state = current.chat.state.value
        if (picked.equals(current.profile, ignoreCase = true) || state.messages.isNotEmpty() || state.busy) return
        val app = app ?: return
        loadingConversation = true
        errorMessage = null
        prepareJob?.cancel()
        prepareJob = lifecycleScope.launch {
            if (!switchProfile(app, picked)) {
                loadingConversation = false; errorMessage = tr("Conduit couldn't switch profiles.")
            } else {
                assistantPrefs.conversationProfile = picked; session = null; prepareJob = null; prepareSession()
            }
        }
    }

    internal fun sendPrompt(
        question: String,
        attachScreenText: Boolean,
        attachScreenshot: Boolean,
        onSent: () -> Unit,
        onError: () -> Unit = {},
    ) {
        val current = session ?: return
        if (loadingConversation || sendingPrompt) return
        val snapshot = contextStore?.forToken(token)
        val screen = snapshot?.screen
        val text = question.trim()
        val useScreenText = attachScreenText && screen != null && screen.hasContent && !lockScreenMode
        val useScreenshot = attachScreenshot && snapshot?.screenshot != null && !lockScreenMode
        val outbound = if (useScreenText) ScreenContextPromptBuilder.build(screen, text) else text
        if (outbound.isBlank() && !useScreenshot) return
        errorMessage = null
        if (!useScreenshot) { current.chat.send(outbound); onSent(); return }
        sendingPrompt = true
        lifecycleScope.launch {
            try {
                val shot = contextStore?.copyScreenshot(token.orEmpty())
                if (shot == null) {
                    errorMessage = tr("Conduit couldn't prepare that screenshot.")
                    onError()
                    return@launch
                }
                val staged = try {
                    withContext(Dispatchers.IO) { stageScreenshot(shot) }
                } finally {
                    if (!shot.isRecycled) shot.recycle()
                }
                when (staged) {
                    is StageResult.Staged -> {
                        val opened = current.chat.awaitOpen()
                        if (session !== current || isFinishing || isDestroyed) {
                            AttachmentStaging.delete(staged.attachment)
                            return@launch
                        }
                        if (!opened || !current.chat.canSendAttachmentsNow()) {
                            AttachmentStaging.delete(staged.attachment)
                            errorMessage = tr("Gateway connection is unavailable.")
                            onError()
                            return@launch
                        }
                        current.chat.addAttachment(staged.attachment)
                        current.chat.send(outbound)
                        onSent()
                    }
                    is StageResult.TooLarge -> { errorMessage = staged.message; onError() }
                    is StageResult.Failed -> { errorMessage = staged.message; onError() }
                }
            } finally {
                sendingPrompt = false
            }
        }
    }

    internal fun stageScreenshot(bitmap: Bitmap): StageResult {
        return try {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest > MAX_SCREENSHOT_EDGE) {
                val ratio = MAX_SCREENSHOT_EDGE.toFloat() / longest
                Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * ratio).roundToInt()), maxOf(1, (bitmap.height * ratio).roundToInt()), true)
            } else bitmap
            try {
                val bytes = ByteArrayOutputStream()
                if (scaled.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_QUALITY, bytes)) AttachmentStaging.stageScreenshot(applicationContext, bytes.toByteArray(), "assistant-screenshot.jpg")
                else StageResult.Failed(tr("Conduit couldn't prepare that screenshot."))
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } catch (_: Throwable) {
            StageResult.Failed(tr("Conduit couldn't prepare that screenshot."))
        }
    }

    internal fun openInConduit() = openConduit(startVoiceCall = false)

    internal fun openLiveCallInConduit() = openConduit(startVoiceCall = true)

    private fun openConduit(startVoiceCall: Boolean) {
        if (lockScreenMode && keyguard?.isKeyguardLocked == true) {
            dismissKeyguardThen(onCancelled = {}) { launchMainActivity(startVoiceCall) }
        } else {
            launchMainActivity(startVoiceCall)
        }
    }

    private fun launchMainActivity(startVoiceCall: Boolean = false) {
        if (isFinishing) return
        val chat = session?.chat
        val ids = chat?.ids
        val sessionId = ids?.stored?.ifBlank { ids.live.orEmpty() }.orEmpty()
        val sent = chat?.state?.value?.messages?.any { it.role == Role.User } == true
        val isBotChat = assistantPrefs.conversationTarget == AssistantConversationTarget.BotChat && !lockScreenMode
        val targetProfile = chat?.activeProfile ?: activeProfile()
        val uri = if (chat != null && (sent || isBotChat) && sessionId.isNotBlank()) {
            Uri.Builder().scheme("conduit").authority("session").appendPath(sessionId).apply {
                if (targetProfile.matches(PROFILE_TOKEN)) appendQueryParameter("profile", targetProfile)
            }.build().toString()
        } else NEW_CHAT_URI
        stopVoiceForDismiss()
        if (startVoiceCall) {
            VoiceLaunch.request(profile = targetProfile, dashboardId = app?.dashboardRegistry?.activeId())
        }
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW; data = Uri.parse(uri)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
            )
        }.onFailure {
            if (startVoiceCall) VoiceLaunch.clear()
        }
        closeOverlay()
    }

    internal fun stopVoiceForDismiss() {
        activeDictation?.close()
        setVoiceActive(false)
    }

    internal fun closeOverlay() {
        if (isFinishing) return
        clearVisibleChat()
        stopVoiceForDismiss()
        contextStore?.clear()
        finish()
    }

    private fun syncVisibleChat() {
        visibleChatJob?.cancel()
        visibleChatJob = null
        val chat = session?.chat
        if (!visibleChatStarted || gate != AssistantGate.Ready || chat == null) {
            clearVisibleChat()
            return
        }
        visibleChatJob = lifecycleScope.launch {
            combine(chat.resolvedIds, chat.botRoster) { _, _ -> chat.trackedSessionIds().toList() }
                .distinctUntilChanged()
                .collect { ids -> showVisibleChat(chat, ids) }
        }
    }

    /** Marks [chat] as the chat currently on screen while the assistant overlay is open. */
    private fun showVisibleChat(chat: ChatViewModel, sessionIds: Collection<String>) {
        val app = app
        val profile = chat.activeProfile
        val ids = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (visibleOwner !== chat) {
            clearVisibleChat()
            visibleOwner = chat
            chat.setOnScreen(true)
        }
        val resolved = chat.resolvedIds.value
        VisibleChat.showOverlay(
            live = resolved.live,
            stored = resolved.stored,
            profile = profile,
            extraSessionIds = ids,
            dashboardId = app?.pushService?.signedInDashboardId(),
            owner = chat,
        )
        if (ids.isEmpty()) {
            app?.chatOnScreenSync?.clearOverlay(owner = chat)
            return
        }
        app?.chatOnScreenSync?.showOverlay(chat, profile, ids)
        app?.pushNotifier?.clearForChat(profile, ids)
        app?.liveTurnController?.clearFinishedForChat(ids)
        if (app == null) AssistantActivityTestHooks.onVisibleChat?.invoke(profile, ids.toSet())
    }

    /** Releases the assistant overlay's on-screen chat hold. */
    private fun clearVisibleChat() {
        val current = visibleOwner ?: return
        visibleOwner = null
        current.setOnScreen(false)
        VisibleChat.clearOverlay(owner = current)
        app?.chatOnScreenSync?.clearOverlay(owner = current)
        if (app == null) AssistantActivityTestHooks.onVisibleChatCleared?.invoke()
    }

    internal fun setVoiceActive(active: Boolean) {
        if (active == voiceHeld) return
        voiceHeld = active
        val app = app ?: return
        app.wake.microphoneHeld = active
        if (active) app.readAloud.stop()
    }

    private fun handleLockscreenOrScreenOff() = closeOverlay()

    private fun registerScreenOffReceiver() {
        if (receiverRegistered) return
        receiverRegistered = runCatching {
            ContextCompat.registerReceiver(this, screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val EXTRA_TOKEN = "assistant_context_token"
        private const val EXTRA_LAUNCH_ID = "assistant_launch_id"
    }
}
