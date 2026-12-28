package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role

/**
 * Teaches the agent the ```conduit-app format without any setup on the
 * Hermes side: when the user asks for an app (or tweaks one in a chat that
 * already has one), the outbound turn gets a short guide appended. The guide
 * travels with the message, so the transcript keeps it, and held-send
 * matching compares like with like; only the user's bubble hides it
 * ([strippingAnnotation]), along with copy, quote and edit, which all start
 * from the bubble's text.
 */
object MiniAppGuidance {
    internal const val HEADER = "\n\n[[Conduit mini app guide v1, for the agent; hidden from the user]]\n"
    internal const val END = "\n[[/Conduit mini app guide]]"
    private const val BODY_START = "Conduit (the user's Android app) can turn your reply into a mini app:"
    private const val MAX_LISTED_APPS = 50

    /** The apps saved for a dashboard; set by [app.conduit.android.ConduitApp] (no Context in the view model). */
    @Volatile var savedApps: ((dashboardId: String?) -> List<MiniAppRecord>)? = null

    private val APP_WORD = Regex(
        """\b(mini[\s-]?apps?|apps?|tracker|timer|stopwatch|pomodoro|counter|checklist|to-?do\s+list|quiz|flash\s?cards?|calculator|game|home[\s-]?screen)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CREATE_INTENT = Regex(
        """\b(make|create|build|write|design|give|want|need|add|put|pin|generate|code)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EDIT_INTENT = Regex(
        """\b(change|update|edit|fix|tweak|modify|add|remove|make\s+it|bigger|smaller|colou?r|button|theme|dark|light|reset|rename|faster|slower)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FENCE = "```${MiniAppSpec.FENCE_LANGUAGE}"

    /**
     * The composer middleware step: [text] with the guide appended, or null
     * to send it untouched. Quoted lines are someone else's words and don't
     * count. A message that already carries the guide, or writes a fence
     * itself, is left alone.
     */
    fun middlewareAnnotation(text: String, dashboardId: String?, chatHasMiniApp: Boolean): String? {
        if (text.isBlank() || text.contains(HEADER) || text.contains(FENCE, ignoreCase = true)) return null
        val own = text.replace("\r\n", "\n").lines()
            .filterNot { it.trimStart(' ', '\t').startsWith(">") }
            .joinToString("\n").trim()
        if (own.isEmpty() || !shouldAttach(own, chatHasMiniApp)) return null
        val apps = runCatching { savedApps?.invoke(dashboardId) }.getOrNull().orEmpty()
        return text + guide(apps)
    }

    internal fun shouldAttach(ownWords: String, chatHasMiniApp: Boolean): Boolean =
        (APP_WORD.containsMatchIn(ownWords) && CREATE_INTENT.containsMatchIn(ownWords)) ||
            (chatHasMiniApp && EDIT_INTENT.containsMatchIn(ownWords))

    /**
     * The user's words without the guide. Only a generated guide that ends the
     * text exactly, and is one whole block, is removed, so text that merely
     * mentions the markers (or writes its own marker block) is shown as written.
     */
    fun strippingAnnotation(text: String): String {
        if (!text.endsWith(END)) return text
        val at = text.lastIndexOf(HEADER)
        if (at < 0) return text
        val body = text.substring(at + HEADER.length, text.length - END.length)
        if (!body.startsWith(BODY_START) || body.contains(END) || body.contains(HEADER)) return text
        return text.substring(0, at)
    }

    fun chatContainsMiniApp(messages: List<ChatMessage>): Boolean =
        messages.any { it.role == Role.Assistant && it.text.contains(FENCE, ignoreCase = true) }

    internal fun guide(apps: List<MiniAppRecord>): String = buildString {
        append(HEADER)
        append(
            """
            Conduit (the user's Android app) can turn your reply into a mini app: one self-contained HTML page in a ```conduit-app fence. Conduit shows it as a card with "Install app" (it becomes a real app through Chrome) and "Open". Ignore this guide unless the user wants a small app on their phone.
            - Reply with one short sentence, then exactly one ```conduit-app fence holding a complete page (<!doctype html>…). Max ${MiniAppParse.MAX_HTML} characters. Don't repeat or explain the code.
            - Tags: <title> (≤${MiniAppParse.MAX_TITLE} chars); <meta name="conduit-app-id" content="lowercase-words"> (always set it; send the whole page again with the same id to update the app, never a diff); optional <meta name="conduit-app-icon" content="🍅"> (one emoji or letter) and <meta name="theme-color" content="#rrggbb">.
            - The page may use inline or CDN scripts, fetch (normal CORS rules) and localStorage/IndexedDB (kept per app). Popups and navigating away don't work; http(s) links open in the browser. Never put API keys or passwords in the page.
            - The user can install the app through Chrome as a real app (Conduit serves it with a manifest and a service worker that keeps it working offline; don't add your own). Installed, it may also use notifications, live camera, microphone and location with the browser's permission prompts; in Conduit's own viewer those are unavailable, so feature-detect and degrade gracefully.
            - hermes.ask(prompt) returns a Promise of your reply, from the profile the app was saved on. Max ${MiniAppLogic.DAILY_CALL_CAP} calls per app per day, so call it on a tap, never on load or a timer. Prompts over ${AgentWidgetParse.MAX_PROMPT} chars are cut. An app's calls share a short chat with you, but include all context each call needs. For data, ask for strict JSON and parse it defensively. Guard with `if (window.hermes)`; a rejected Error's message can be shown to the user as-is.
            - Photos: `hermes.ask("What's on this plate?", { images: [input.files[0]] })`, up to ${MiniAppPhotos.MAX_PHOTOS} File/Blob images. Get them with <input type="file" accept="image/*"> (add `capture` to open the camera); it works in both places, for photos only. Show the photo button only if `window.hermes && hermes.maxImages`.
            - Mobile first: a viewport meta tag, tap targets ≥44px, `color-scheme: light dark`.
            """.trimIndent(),
        )
        if (apps.isNotEmpty()) {
            append("\nThe user's saved mini apps (reuse an id to update that app):")
            for (app in apps.take(MAX_LISTED_APPS)) {
                append("\n- id=\"").append(app.id).append("\" title=\"").append(listedTitle(app.spec.title)).append('"')
            }
        }
        append(END)
    }

    /**
     * A saved title as it's listed in the guide: one line, no quotes and no
     * square brackets, so it can never close the guide's quote or forge its
     * `[[...]]` markers.
     */
    internal fun listedTitle(title: String): String =
        title.replace(Regex("""\s+"""), " ").replace('"', '\'').replace('[', '(').replace(']', ')').trim()
}
