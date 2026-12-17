package app.conduit.android.launch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.conduit.android.ConduitApp
import app.conduit.android.data.AttachmentCopy
import app.conduit.android.data.AttachmentSizeLimit
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.CopyOutcome
import app.conduit.android.data.StageResult
import app.conduit.android.data.tr
import app.conduit.android.ui.AppLanguageController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Sanitized intent payload for [ScreenCaptureActivity] and `ASK_ABOUT_SCREEN`.
 *
 * Untrusted external callers never auto-submit [question], never open the microphone
 * ([preferVoice] is forced false and [trustedInternal] is false), never switch active
 * profiles, and may only supply external `content://` URIs (preventing local `file://`
 * or own-FileProvider disclosure).
 */
data class ParsedAskScreenIntent(
    val imageUri: Uri?,
    val rejectedUri: Boolean,
    val question: String?,
    val preferVoice: Boolean,
    val startsNewChat: Boolean,
    val trustedInternal: Boolean,
)

/** Action, extras, and security-guarded intent parser for Ask Hermes About Screen. */
object AskScreenIntent {
    const val ACTION_ASK_ABOUT_SCREEN = "app.conduit.android.action.ASK_ABOUT_SCREEN"
    const val EXTRA_QUESTION = "extra_question"
    const val EXTRA_START_WITH = "extra_start_with"
    const val EXTRA_PROFILE = "extra_profile"
    const val EXTRA_CHAT = "extra_chat"

    const val START_VOICE = "voice"
    const val START_KEYBOARD = "keyboard"
    const val CHAT_NEW = "new"

    internal const val MAX_QUESTION_CHARS = 4_000
    private const val EXTRA_INTERNAL_TOKEN = "app.conduit.android.internal.capture_token"
    private val internalCaptureToken = UUID.randomUUID().toString()

    fun captureIntent(context: Context, startsNewChat: Boolean = false, startWith: String? = null): Intent =
        Intent(context, ScreenCaptureActivity::class.java).apply {
            action = ACTION_ASK_ABOUT_SCREEN
            putExtra(EXTRA_INTERNAL_TOKEN, internalCaptureToken)
            if (startsNewChat) putExtra(EXTRA_CHAT, CHAT_NEW)
            if (startWith != null) putExtra(EXTRA_START_WITH, startWith)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
        }

    fun isTrustedInternal(intent: Intent?): Boolean =
        runCatching { intent?.getStringExtra(EXTRA_INTERNAL_TOKEN) }.getOrNull() == internalCaptureToken

    fun parse(intent: Intent?): ParsedAskScreenIntent {
        val trusted = isTrustedInternal(intent)
        val rawUri = extractRawUri(intent)
        val validUri = rawUri?.takeIf { it.scheme.equals("content", ignoreCase = true) }
        val startWith = readString(intent, EXTRA_START_WITH, 32)?.lowercase()
        return ParsedAskScreenIntent(
            imageUri = validUri,
            rejectedUri = rawUri != null && validUri == null,
            question = readString(intent, EXTRA_QUESTION, MAX_QUESTION_CHARS),
            preferVoice = trusted && startWith != START_KEYBOARD,
            startsNewChat = readString(intent, EXTRA_CHAT, 32)?.equals(CHAT_NEW, ignoreCase = true) == true,
            trustedInternal = trusted,
        )
    }

    internal fun unreadableImageMessage(): String =
        tr("Conduit couldn't read that image. Ask Hermes About Screen needs a screenshot or another image.")

    /** Copies an external `content://` image URI under the composer byte limit and stages it via [AttachmentStaging.stageScreenshot]. */
    internal fun stageContentUri(
        context: Context,
        uri: Uri,
        limitMegabytes: Int = ChatDeviceSettings.attachmentLimitMegabytes(),
    ): StageResult {
        // Reject Conduit's own FileProvider authority so external callers cannot spoof-read private cache files.
        val ownAuthority = "${context.packageName}.fileprovider"
        if (uri.authority?.equals(ownAuthority, ignoreCase = true) == true) {
            return StageResult.Failed(unreadableImageMessage())
        }
        val resolver = context.contentResolver
        var displayName: String? = null
        var reportedSize: Long? = null
        try {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { displayName = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { reportedSize = c.getLong(it) }
                }
            }
        } catch (_: Throwable) {
            // Provider without metadata columns: the bounded stream copy enforces the cap.
        }
        val label = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: "screenshot.png"
        val limitBytes = AttachmentSizeLimit.byteLimit(limitMegabytes)
        if (reportedSize != null && reportedSize > limitBytes) {
            return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(label), limitMegabytes))
        }
        val tempFile = File(context.cacheDir.apply { mkdirs() }, "ask-screen-${UUID.randomUUID()}.tmp")
        return try {
            val outcome = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    tempFile.outputStream().use { out -> AttachmentCopy.copyBounded(input, out, limitBytes) }
                } ?: CopyOutcome.Failed
            }.getOrDefault(CopyOutcome.Failed)
            when (outcome) {
                CopyOutcome.Copied -> AttachmentStaging.stageScreenshot(context, tempFile, displayName, limitMegabytes)
                CopyOutcome.TooLarge -> StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(label), limitMegabytes))
                CopyOutcome.Failed -> StageResult.Failed(unreadableImageMessage())
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun extractRawUri(intent: Intent?): Uri? {
        if (intent == null) return null
        runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()?.let { return it }
        val clip = runCatching { intent.clipData }.getOrNull()
        if (clip != null) (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it)?.uri }?.let { return it }
        return intent.data
    }

    private fun readString(intent: Intent?, key: String, maxChars: Int): String? =
        runCatching { intent?.getStringExtra(key) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(maxChars)
}

/**
 * Transparent trampoline activity for Ask Hermes About Screen:
 * stages an external `content://` image URI on `Dispatchers.IO`, or requests one-shot
 * `MediaProjection` consent and hands the result to [ScreenCaptureService].
 */
class ScreenCaptureActivity : ComponentActivity() {

    private var consentLaunched = false

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    ScreenCaptureService.startIntent(this, result.resultCode, data, AskScreenIntent.parse(intent)),
                )
            }
        }
        finishNoAnimation()
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguageController.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consentLaunched = savedInstanceState?.getBoolean(STATE_CONSENT_LAUNCHED) == true

        val app = application as? ConduitApp
        val signedIn = signedInOverride ?: (app != null && (app.connection.savedCredentials() != null || app.credentialStore.load() != null))
        if (!signedIn) {
            Toast.makeText(applicationContext, tr("Conduit isn't signed in. Sign in to Conduit first, then try again."), Toast.LENGTH_LONG).show()
            return finishNoAnimation()
        }

        val parsed = AskScreenIntent.parse(intent)
        if (parsed.rejectedUri) {
            Toast.makeText(applicationContext, AskScreenIntent.unreadableImageMessage(), Toast.LENGTH_LONG).show()
            return finishNoAnimation()
        }

        val uri = parsed.imageUri
        if (uri != null) {
            val appCtx = applicationContext
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { AskScreenIntent.stageContentUri(appCtx, uri) }
                if (!isActive) {
                    if (result is StageResult.Staged) AttachmentStaging.delete(result.attachment)
                    return@launch
                }
                when (result) {
                    is StageResult.Staged -> ScreenCaptureService.enqueueAndOpenConduit(
                        appCtx,
                        result.attachment,
                        ScreenCaptureService.CaptureOptions(
                            preferVoice = false,
                            startsNewChat = parsed.startsNewChat,
                            question = parsed.question,
                            untrustedExternal = true,
                        ),
                    )
                    is StageResult.TooLarge -> Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                    is StageResult.Failed -> Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
                }
                finishNoAnimation()
            }
            return
        }

        if (consentLaunched) return
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return finishNoAnimation()
        consentLaunched = true
        runCatching { captureLauncher.launch(manager.createScreenCaptureIntent()) }
            .onFailure { finishNoAnimation() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONSENT_LAUNCHED, consentLaunched)
    }

    private fun finishNoAnimation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            finish()
        } else {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val STATE_CONSENT_LAUNCHED = "consent_launched"

        @Volatile
        internal var signedInOverride: Boolean? = null
    }
}
