package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role

/** Attach at most one format guide. Only the bubble strips it, never the stored turn. */
internal object ChatGuidance {
    const val MAX_LISTED = 8
    private const val APP = MiniAppSpec.FENCE_LANGUAGE
    private const val WIDGET = AgentWidgetSpec.FENCE_LANGUAGE
    private val WIDGET_WORD = Regex("""\bwidgets?\b""", RegexOption.IGNORE_CASE)
    private val APP_NAME = Regex("""\b(mini[\s-]?)?apps?\b""", RegexOption.IGNORE_CASE)
    private val WIDGET_EDIT = Regex(
        """^\s*(?:(?:can|could|would) you )?(?:please )?(show|include|replace|switch|move|put|hide|use|display)\b""",
        RegexOption.IGNORE_CASE,
    )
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

    private fun latest(messages: List<ChatMessage>): String? =
        messages.asReversed().firstNotNullOfOrNull { message ->
            if (message.role != Role.Assistant) return@firstNotNullOfOrNull null
            val app = message.text.lastIndexOf("```$APP", ignoreCase = true)
            val widget = message.text.lastIndexOf("```$WIDGET", ignoreCase = true)
            when {
                widget > app -> WIDGET
                app >= 0 -> APP
                else -> null
            }
        }

    fun middlewareAnnotation(
        text: String, dashboardId: String?, messages: List<ChatMessage>, chatHasMiniApp: Boolean = false,
    ): String? {
        if (text.contains(MiniAppGuidance.HEADER) || text.contains(AgentWidgetGuidance.HEADER) || text.contains(PhoneAccessGuidance.HEADER)) return null
        val own = BotMentions.withoutTagNames(BotMentions.strippingAnnotation(text)).lines()
            .filterNot { it.trimStart(' ', '\t').startsWith(">") }.joinToString("\n")
        if (own.contains("```$APP", true) || own.contains("```$WIDGET", true)) return null
        val create = CREATE_INTENT.containsMatchIn(own)
        val edit = EDIT_INTENT.containsMatchIn(own)
        val widgetEdit = WIDGET_EDIT.containsMatchIn(own)
        val wantsApp = create && APP_WORD.containsMatchIn(own)
        val target = if (!create && !edit && !widgetEdit) null else when {
            WIDGET_WORD.containsMatchIn(own) -> WIDGET
            APP_NAME.containsMatchIn(own) ->
                if (create || edit && (chatHasMiniApp || MiniAppGuidance.chatContainsMiniApp(messages))) APP else null
            edit -> latest(messages) ?: if (chatHasMiniApp || wantsApp) APP else null
            wantsApp -> APP
            widgetEdit && latest(messages) == WIDGET -> WIDGET
            else -> null
        }
        if (target == WIDGET) return text + AgentWidgetGuidance.guide(dashboardId)
        if (target == APP) {
            val apps = runCatching { MiniAppGuidance.savedApps?.invoke(dashboardId) }.getOrNull().orEmpty()
            return text + MiniAppGuidance.guide(apps)
        }
        if (!PhoneAccessGuidance.asksAboutPhone(own)) return null
        return PhoneAccessGuidance.annotation()?.let { text + it }
    }

    fun strippingAnnotation(text: String): String = when {
        text.endsWith(MiniAppGuidance.END) ->
            strip(text, MiniAppGuidance.HEADER, MiniAppGuidance.BODY_START, MiniAppGuidance.END)
        text.endsWith(AgentWidgetGuidance.END) ->
            strip(text, AgentWidgetGuidance.HEADER, AgentWidgetGuidance.BODY_START, AgentWidgetGuidance.END)
        text.endsWith(PhoneAccessGuidance.END) ->
            strip(text, PhoneAccessGuidance.HEADER, PhoneAccessGuidance.BODY_START, PhoneAccessGuidance.END)
        else -> text
    }

    private fun strip(text: String, header: String, start: String, end: String): String {
        val at = text.lastIndexOf(header)
        if (at < 0) return text
        val body = text.substring(at + header.length, text.length - end.length)
        if (!body.startsWith(start) || body.contains(end) || body.contains(header)) return text
        return text.substring(0, at)
    }

    /**
     * A saved title as it's listed in the guide: one line, no quotes and no
     * square brackets, so it can never close the guide's quote or forge its
     * `[[...]]` markers.
     */
    internal fun listedTitle(title: String): String =
        title.replace(Regex("""\s+"""), " ").replace('"', '\'').replace('[', '(').replace(']', ')').trim()
}
