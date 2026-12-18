package app.conduit.android.assistant

import android.app.assist.AssistStructure
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class AssistantScreenContext(val appLabel: String, val url: String?, val text: String, val truncated: Boolean) {
    val hasContent: Boolean get() = text.isNotBlank() || !url.isNullOrBlank()
}

/** Pure, testable node tree mirroring the fields [AssistContextExtractor] needs. */
data class AssistNode(
    val text: String? = null, val contentDescription: String? = null, val visible: Boolean = true,
    val sensitive: Boolean = false, val webUrl: String? = null, val children: List<AssistNode> = emptyList(),
)

/** Extracts visible, non-sensitive text and an http/https URL from an assist view tree. */
object AssistContextExtractor {
    const val MAX_TEXT_CHARS = 8_000
    const val MAX_URL_CHARS = 512
    // InputType constants inlined so the extractor unit-tests on the plain JVM.
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 0x1
    private const val TYPE_CLASS_NUMBER = 0x2
    private const val NUMBER_PASSWORD_VARIATION = 0x10
    private val PASSWORD_VARIATIONS = setOf(0x80, 0x90, 0xe0)
    private val SENSITIVE_AUTOFILL_HINTS = setOf(
        "password", "newpassword", "creditcardnumber", "creditcardsecuritycode",
        "creditcardexpirationdate", "creditcardexpirationday", "creditcardexpirationmonth",
        "creditcardexpirationyear", "2faappotp", "smsotpcode", "emailotpcode",
    )

    fun isSensitiveInputType(inputType: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        return (cls == TYPE_CLASS_NUMBER && variation == NUMBER_PASSWORD_VARIATION) || (cls == TYPE_CLASS_TEXT && variation in PASSWORD_VARIATIONS)
    }

    fun isSensitiveAutofillHints(hints: Array<out String>?): Boolean =
        hints?.any {
            val hint = it.trim().lowercase()
            hint in SENSITIVE_AUTOFILL_HINTS || hint.contains("password") || hint.contains("otp") || hint.contains("creditcard")
        } == true

    fun isSensitive(inputType: Int, autofillHints: Array<out String>?): Boolean =
        isSensitiveInputType(inputType) || isSensitiveAutofillHints(autofillHints)

    /** Accepts only http/https URLs; rejects javascript:, content:, file: and malformed values. */
    fun sanitizeUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (trimmed.length > MAX_URL_CHARS || (scheme != "http" && scheme != "https")) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        return trimmed.takeIf { it.substringAfter("://", "").isNotBlank() }
    }

    fun extract(root: AssistNode?, appLabel: String, extraUrl: String? = null): AssistantScreenContext {
        val lines = LinkedHashSet<String>()
        var total = 0
        var truncated = false
        var url = extraUrl?.let(::sanitizeUrl)
        fun add(value: String?) {
            if (value.isNullOrBlank() || truncated) return
            for (raw in value.split('\n')) {
                val line = raw.trim()
                if (line.isEmpty() || line in lines) continue
                val separator = if (lines.isEmpty()) 0 else 1
                val remaining = MAX_TEXT_CHARS - total - separator
                if (line.length > remaining) {
                    if (remaining > 0) { lines += line.substring(0, remaining); total += separator + remaining }
                    truncated = true
                    break
                }
                lines += line
                total += separator + line.length
            }
        }
        fun visit(node: AssistNode) {
            if (!node.visible || node.sensitive) return
            if (url == null) node.webUrl?.let(::sanitizeUrl)?.let { url = it }
            add(node.text)
            add(node.contentDescription)
            node.children.forEach(::visit)
        }
        visit(root ?: AssistNode())
        val label = appLabel.replace(Regex("\\s+"), " ").trim().ifEmpty { "Unknown app" }
        return AssistantScreenContext(label, url, lines.joinToString("\n"), truncated)
    }
}

/** Builds the outbound prompt when the person opts in to sending screen text. */
object ScreenContextPromptBuilder {
    fun build(screen: AssistantScreenContext, question: String): String = buildString {
        append("[Screen context — App: ").append(screen.appLabel)
        screen.url?.let { append(" | URL: ").append(it) }
        append("]")
        if (screen.text.isNotBlank()) append('\n').append(screen.text)
        if (question.isNotBlank()) append("\n\n").append(question)
    }
}

/** Extracts the visible assist tree into a pure [AssistantScreenContext]. */
fun extractScreenContext(context: Context, structure: AssistStructure?, extraUrl: String? = null): AssistantScreenContext? {
    val app = context.applicationContext
    val component = structure?.activityComponent
    if (component?.packageName == app.packageName && component.className == AssistantActivity::class.java.name) return null
    val label = component?.packageName?.let { pkg ->
        runCatching {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()
    }.orEmpty()
    val roots = structure?.let { s ->
        (0 until s.windowNodeCount).mapNotNull { index -> runCatching { s.getWindowNodeAt(index)?.rootViewNode?.toAssistNode() }.getOrNull() }
    }.orEmpty()
    val safeExtraUrl = AssistContextExtractor.sanitizeUrl(extraUrl)
    if (roots.isEmpty() && safeExtraUrl == null) return null
    return AssistContextExtractor.extract(roots.takeIf { it.isNotEmpty() }?.let { AssistNode(children = it) }, label, safeExtraUrl)
}

private fun AssistStructure.ViewNode.toAssistNode(): AssistNode {
    val domain = webDomain?.trim().orEmpty()
    // getWebScheme() arrived in API 28; older versions only expose the domain.
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) webScheme?.trim().orEmpty() else ""
    val url = if (domain.isNotEmpty() && scheme.isNotEmpty()) "$scheme://$domain" else null
    return AssistNode(
        text = text?.toString(), contentDescription = contentDescription?.toString(), visible = visibility == View.VISIBLE,
        sensitive = AssistContextExtractor.isSensitive(inputType, autofillHints), webUrl = url,
        children = (0 until childCount).mapNotNull { index -> runCatching { getChildAt(index)?.toAssistNode() }.getOrNull() },
    )
}

/** Immutable single-slot screen context handed from the session to the activity. */
data class AssistantContextSnapshot(
    val token: String, val expectAssist: Boolean, val expectScreenshot: Boolean,
    val screen: AssistantScreenContext? = null, val screenshot: Bitmap? = null,
    val assistDone: Boolean = false, val screenshotDone: Boolean = false,
    val expiresAtMs: Long = 0L,
) {
    val complete: Boolean get() = (!expectAssist || assistDone) && (!expectScreenshot || screenshotDone)
}

/**
 * One-slot, 30-second-expiring mailbox between the headless session and
 * [AssistantActivity]. Bitmaps stay in RAM and recycle on replacement, expiry and clear.
 */
class AssistantContextStore(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val recycle: (Bitmap) -> Unit = { it.recycle() },
) {
    private val lock = Any()
    private var snapshot: AssistantContextSnapshot? = null
    private val _state = MutableStateFlow<AssistantContextSnapshot?>(null)
    val state: StateFlow<AssistantContextSnapshot?> = _state.asStateFlow()
    private val _lockShown = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val lockShown: SharedFlow<Unit> = _lockShown.asSharedFlow()

    fun beginSession(token: String, expectAssist: Boolean, expectScreenshot: Boolean) = synchronized(lock) {
        dropLocked()
        val expiresAt = nowMs() + ttlMs
        snapshot = AssistantContextSnapshot(token, expectAssist, expectScreenshot, expiresAtMs = expiresAt)
        publishLocked()
    }

    fun current(): AssistantContextSnapshot? = forToken(null)

    fun forToken(token: String?): AssistantContextSnapshot? = synchronized(lock) {
        val current = validLocked() ?: return null
        current.takeIf { token == null || it.token == token }
    }

    fun deliverAssist(token: String, screen: AssistantScreenContext?, markDone: Boolean = true): Boolean = synchronized(lock) {
        val current = validLocked()?.takeIf { it.token == token } ?: return false
        val nextScreen = when {
            screen != null && screen.hasContent -> screen
            current.screen?.hasContent == true -> current.screen
            else -> screen ?: current.screen
        }
        snapshot = current.copy(screen = nextScreen, assistDone = current.assistDone || markDone)
        publishLocked()
        true
    }

    fun deliverScreenshot(token: String, screenshot: Bitmap?): Boolean = synchronized(lock) {
        val current = validLocked()?.takeIf { it.token == token }
        if (current == null) { screenshot?.let(recycle); return false }
        current.screenshot?.takeIf { it !== screenshot }?.let(recycle)
        snapshot = current.copy(screenshot = screenshot, screenshotDone = true)
        publishLocked()
        true
    }

    /** Extends the TTL while the overlay for [token] is actively open on screen. */
    fun extendSession(token: String, ttlMs: Long = ACTIVE_OVERLAY_TTL_MS): Boolean = synchronized(lock) {
        val current = validLocked()?.takeIf { it.token == token } ?: return false
        val extended = maxOf(current.expiresAtMs, nowMs() + ttlMs)
        if (extended == current.expiresAtMs) return true
        snapshot = current.copy(expiresAtMs = extended)
        publishLocked()
        true
    }

    /** Copies a held screenshot into software ARGB_8888 RAM under the lock so I/O never races recycle. */
    fun copyScreenshot(token: String): Bitmap? = synchronized(lock) {
        val current = validLocked()?.takeIf { it.token == token } ?: return null
        val source = current.screenshot ?: return null
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()?.let { return it }
        runCatching { source.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE) return null
        runCatching {
            val copy = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            Canvas(copy).drawBitmap(source, 0f, 0f, null)
            copy
        }.getOrNull()
    }

    fun isComplete(token: String): Boolean = forToken(token)?.complete == true

    fun clear() = synchronized(lock) { dropLocked(); publishLocked() }

    fun requestLockscreenShown() = _lockShown.tryEmit(Unit)

    private fun validLocked(): AssistantContextSnapshot? {
        val current = snapshot ?: return null
        if (nowMs() >= current.expiresAtMs) { dropLocked(); publishLocked(); return null }
        return current
    }

    private fun dropLocked() {
        snapshot?.screenshot?.let(recycle)
        snapshot = null
    }

    private fun publishLocked() { _state.value = snapshot }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
        const val ACTIVE_OVERLAY_TTL_MS = 5 * 60_000L
    }
}
