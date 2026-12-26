package app.conduit.android.assistant

import android.app.assist.AssistStructure
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import app.conduit.android.launch.ShareDraftLimits
import kotlinx.coroutines.flow.*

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
    /** As much as a share carries. Hermes takes any length, but a whole book of screen text would fill its context. */
    const val MAX_TEXT_CHARS = ShareDraftLimits.MAXIMUM_TEXT_CHARACTERS
    /** The length every server should take (RFC 9110). A longer URL is left out, since a cut one opens another page. */
    const val MAX_URL_CHARS = 8_000
    // InputType values inlined so the extractor unit-tests on the plain JVM.
    private const val TYPE_CLASS_TEXT = 0x00000001
    private const val TYPE_CLASS_NUMBER = 0x00000002
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010
    private const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x00000090
    private const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x000000e0
    private val PASSWORD_VARIATIONS = setOf(
        TYPE_TEXT_VARIATION_PASSWORD,
        TYPE_TEXT_VARIATION_WEB_PASSWORD,
        TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
    )
    private val SENSITIVE_HINTS = setOf(
        "password", "newpassword", "creditcardnumber", "creditcardsecuritycode",
        "creditcardexpirationdate", "creditcardexpirationday", "creditcardexpirationmonth",
        "creditcardexpirationyear", "2faappotp", "smsotpcode", "emailotpcode",
    )

    fun isSensitiveInputType(inputType: Int): Boolean {
        val cls = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        return (cls == TYPE_CLASS_NUMBER && variation == TYPE_NUMBER_VARIATION_PASSWORD) ||
            (cls == TYPE_CLASS_TEXT && variation in PASSWORD_VARIATIONS)
    }

    fun isSensitiveAutofillHints(hints: Array<out String>?): Boolean = hints?.any { raw ->
        val h = raw.trim().lowercase()
        h in SENSITIVE_HINTS || "password" in h || "otp" in h || "creditcard" in h
    } == true

    fun isSensitive(inputType: Int, autofillHints: Array<out String>?): Boolean =
        isSensitiveInputType(inputType) || isSensitiveAutofillHints(autofillHints)

    /** Accepts only http/https URLs; rejects javascript:, content:, file: and malformed values. */
    fun sanitizeUrl(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        val scheme = s.substringBefore("://", "").lowercase()
        if (s.length > MAX_URL_CHARS || (scheme != "http" && scheme != "https") || s.any { it.isWhitespace() || it.isISOControl() }) return null
        return s.takeIf { it.substringAfter("://", "").isNotBlank() }
    }

    fun extract(root: AssistNode?, appLabel: String, extraUrl: String? = null): AssistantScreenContext {
        val lines = LinkedHashSet<String>()
        var total = 0; var truncated = false; var url = extraUrl?.let(::sanitizeUrl)
        fun add(value: String?) {
            if (value.isNullOrBlank() || truncated) return
            for (raw in value.split('\n')) {
                val line = raw.trim()
                if (line.isEmpty() || line in lines) continue
                val sep = if (lines.isEmpty()) 0 else 1
                val rem = MAX_TEXT_CHARS - total - sep
                val length = line.codePointCount(0, line.length)
                if (length > rem) {
                    if (rem > 0) { lines += ShareDraftLimits.truncated(line, rem); total += sep + rem }
                    truncated = true; break
                }
                lines += line; total += sep + length
            }
        }
        fun visit(node: AssistNode) {
            if (!node.visible || node.sensitive) return
            if (url == null) node.webUrl?.let(::sanitizeUrl)?.let { url = it }
            add(node.text); add(node.contentDescription)
            node.children.forEach(::visit)
        }
        visit(root ?: AssistNode())
        return AssistantScreenContext(appLabel.replace(Regex("\\s+"), " ").trim().ifEmpty { "Unknown app" }, url, lines.joinToString("\n"), truncated)
    }
}

/** Builds the outbound prompt when the person opts in to sending screen text. */
object ScreenContextPromptBuilder {
    fun build(screen: AssistantScreenContext, question: String): String = buildString {
        append("[Screen context — App: ").append(screen.appLabel)
        screen.url?.let { append(" | URL: ").append(it) }
        append(']')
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
        runCatching { app.packageManager.let { it.getApplicationLabel(it.getApplicationInfo(pkg, 0)).toString() } }.getOrNull()
    }.orEmpty()
    val roots = structure?.let { s ->
        (0 until s.windowNodeCount).mapNotNull { runCatching { s.getWindowNodeAt(it)?.rootViewNode?.toAssistNode() }.getOrNull() }
    }.orEmpty()
    val safeUrl = AssistContextExtractor.sanitizeUrl(extraUrl)
    if (roots.isEmpty() && safeUrl == null) return null
    return AssistContextExtractor.extract(roots.takeIf { it.isNotEmpty() }?.let { AssistNode(children = it) }, label, safeUrl)
}

private fun AssistStructure.ViewNode.toAssistNode(): AssistNode {
    val domain = webDomain?.trim().orEmpty()
    // getWebScheme() arrived in API 28; older versions only expose the domain.
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) webScheme?.trim().orEmpty() else ""
    return AssistNode(
        text = text?.toString(), contentDescription = contentDescription?.toString(),
        visible = visibility == View.VISIBLE, sensitive = AssistContextExtractor.isSensitive(inputType, autofillHints),
        webUrl = if (domain.isNotEmpty() && scheme.isNotEmpty()) "$scheme://$domain" else null,
        children = (0 until childCount).mapNotNull { runCatching { getChildAt(it)?.toAssistNode() }.getOrNull() },
    )
}

/** Immutable single-slot screen context handed from the session to the activity. */
data class AssistantContextSnapshot(
    val token: String, val expectAssist: Boolean, val expectScreenshot: Boolean,
    val screen: AssistantScreenContext? = null, val screenshot: Bitmap? = null,
    val assistDone: Boolean = false, val screenshotDone: Boolean = false, val expiresAtMs: Long = 0L,
) {
    val complete: Boolean get() = (!expectAssist || assistDone) && (!expectScreenshot || screenshotDone)
}

/** One-slot, 30s-expiring RAM mailbox between the headless session and [AssistantActivity]; recycles held bitmaps. */
class AssistantContextStore(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val recycle: (Bitmap) -> Unit = { it.recycle() },
) {
    private val lock = Any()
    private var snapshot: AssistantContextSnapshot? = null
    private val _state = MutableStateFlow<AssistantContextSnapshot?>(null)
    val state = _state.asStateFlow()
    private val _lockShown = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val lockShown = _lockShown.asSharedFlow()

    fun beginSession(token: String, expectAssist: Boolean, expectScreenshot: Boolean) = synchronized(lock) {
        dropLocked()
        snapshot = AssistantContextSnapshot(token, expectAssist, expectScreenshot, expiresAtMs = nowMs() + ttlMs)
        _state.value = snapshot
    }

    fun current(): AssistantContextSnapshot? = forToken(null)
    fun forToken(token: String?): AssistantContextSnapshot? = synchronized(lock) { validLocked()?.takeIf { token == null || it.token == token } }

    fun deliverAssist(token: String, screen: AssistantScreenContext?, markDone: Boolean = true): Boolean = synchronized(lock) {
        val current = validFor(token) ?: return false
        val next = when {
            screen?.hasContent == true -> screen
            current.screen?.hasContent == true -> current.screen
            else -> screen ?: current.screen
        }
        snapshot = current.copy(screen = next, assistDone = current.assistDone || markDone); _state.value = snapshot; true
    }

    fun deliverScreenshot(token: String, screenshot: Bitmap?): Boolean = synchronized(lock) {
        val current = validFor(token)
        if (current == null) { screenshot?.let(recycle); return false }
        current.screenshot?.takeIf { it !== screenshot }?.let(recycle)
        snapshot = current.copy(screenshot = screenshot, screenshotDone = true); _state.value = snapshot; true
    }

    /** Extends the TTL while the overlay for [token] is actively open on screen. */
    fun extendSession(token: String, ttlMs: Long = ACTIVE_OVERLAY_TTL_MS): Boolean = synchronized(lock) {
        val current = validFor(token) ?: return false
        val extended = maxOf(current.expiresAtMs, nowMs() + ttlMs)
        if (extended != current.expiresAtMs) { snapshot = current.copy(expiresAtMs = extended); _state.value = snapshot }
        true
    }

    /** Copies a held screenshot into software ARGB_8888 RAM under the lock so I/O never races recycle. */
    fun copyScreenshot(token: String): Bitmap? = synchronized(lock) {
        val src = validFor(token)?.screenshot ?: return null
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()?.let { return it }
        runCatching { src.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE) return null
        runCatching { Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(src, 0f, 0f, null) } }.getOrNull()
    }

    fun isComplete(token: String): Boolean = forToken(token)?.complete == true
    fun clear() = synchronized(lock) { dropLocked(); _state.value = null }
    fun requestLockscreenShown() = _lockShown.tryEmit(Unit)

    private fun validFor(token: String) = validLocked()?.takeIf { it.token == token }
    private fun validLocked(): AssistantContextSnapshot? {
        val current = snapshot ?: return null
        if (nowMs() >= current.expiresAtMs) { dropLocked(); _state.value = null; return null }
        return current
    }
    private fun dropLocked() { snapshot?.screenshot?.let(recycle); snapshot = null }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
        const val ACTIVE_OVERLAY_TTL_MS = 5 * 60_000L
    }
}
