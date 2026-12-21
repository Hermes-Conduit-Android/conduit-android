package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role

/**
 * Automatic, hidden prompt guidance for agent-built Android widgets.
 * Appended to outbound widget creation/edit messages and stripped from user
 * bubbles (live and on transcript reload) so the chat stays clean.
 */
object AgentWidgetGuidance {
    private const val ANNOTATION_HEADER = "\n\n[Conduit Android Widget Guide — hidden from user; follow silently]\n"
    private const val ANNOTATION_END = "[/Conduit Android Widget Guide]"
    private val WIDGET_WORD = Regex("""\bwidgets?\b""", RegexOption.IGNORE_CASE)
    private val CREATE_INTENT = Regex(
        """\b(make|create|build|design|want|give|add|generate|put|pin|show|set\s*up|update|edit|change|modify|customize|restyle|tweak|fix|turn|convert|homescreen|home[\s-]*screen|android|kwgt|transparent|clear|glass|frosted|monochrome|black\s*and\s*white|game|play)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FOLLOWUP_INTENT = Regex(
        """\b(transparent|clear|semi-?transparent|frosted|glass|black\s*and\s*white|monochrome|minimal|light|dark|theme|background|colou?r|font|border|corner|radius|padding|header|footer|refresh|button|counter|checklist|to-?do|progress|sparkline|chart|clock|canvas|game|flap|weather|email|homelab|add|remove|change|update|make\s+it|restyle|tweak|bigger|smaller|hide|show)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun middlewareAnnotation(
        text: String,
        existingWidgets: List<AgentWidgetRecord> = emptyList(),
        chatHasWidget: Boolean = false,
    ): String? {
        if (text.isBlank() || text.contains("```${AgentWidgetSpec.FENCE_LANGUAGE}", ignoreCase = true) || text.contains(ANNOTATION_HEADER)) {
            return null
        }
        val own = text.replace("\r\n", "\n").lines().filterNot { it.trimStart(' ', '\t').startsWith(">") }.joinToString("\n").trim()
        if (own.isEmpty() || !shouldAttach(own, chatHasWidget)) return null
        return text + buildGuide(existingWidgets)
    }

    fun strippingAnnotation(text: String): String {
        val start = text.indexOf(ANNOTATION_HEADER)
        if (start < 0) return text
        val end = text.indexOf(ANNOTATION_END, startIndex = start + ANNOTATION_HEADER.length)
        if (end < 0) return text
        return (text.substring(0, start) + text.substring(end + ANNOTATION_END.length)).trimEnd()
    }

    internal fun shouldAttach(ownWords: String, chatHasWidget: Boolean): Boolean {
        val mentionsWidget = WIDGET_WORD.containsMatchIn(ownWords)
        return (mentionsWidget && CREATE_INTENT.containsMatchIn(ownWords)) ||
            (chatHasWidget && (mentionsWidget || FOLLOWUP_INTENT.containsMatchIn(ownWords)))
    }

    fun buildGuide(existingWidgets: List<AgentWidgetRecord> = emptyList()): String = buildString {
        append(ANNOTATION_HEADER)
        append(
            """
            Reply with valid JSON inside a ```conduit-widget fence; Conduit draws a WYSIWYG card with one-tap "Add to home screen". Populate real live initial values first using your tools when helpful.

            Top-level: {id?, title(<=60), refresh_minutes(15..60), style?, refresh?, vars?, tick_ms(120..5000)?, on_tick?, events?, blocks[1..8]}
            - style: {theme:"dark|clear|clear_dark|glass|glass_light|bw|bw_light|light|terminal|minimal", background("#hex|transparent"), background_opacity(0..1), gradient:["#a","#b"], gradient_angle, text_color, muted_color, accent_color, surface_color, border_color, border_width(0..4), corner_radius(0..36), padding(0..24), font:"sans|serif|mono", text_shadow, show_header, show_footer}
            - refresh: {"kind":"url","url":"https://..."} (0 agent calls; blocks use binding {"kind":"json","path":"a.b[0]","format":"{value}°F"}) OR {"kind":"prompt","prompt":"... Return JSON mapping block ids to values."} (1 call updates all blocks).
            - Blocks (unique id; optional visible_if:"expr"; text/metric/button labels interpolate {{expr}}):
              • canvas: {type:"canvas", id, width:260, height:160, background?, corner_radius:14, on_tap?:"ev", tap_grid?:{cols:1..6,rows:1..6,event:"cell"}, shapes:[rect|circle|line|arc|text|repeat (dynamic exprs over vars,w,h + optional when)]}
              • text: {type:"text", id, value, label?, size:"xs|sm|md|lg|xl|hero|10..64", weight?, align?, font?, color?, max_lines?, binding?}
              • metric: {type:"metric", id, value, label?, subvalue?, size?, align?, color?, binding?}
              • clock: {type:"clock", id, format:"HH:mm"|"h:mm a"|"EEE, MMM d", timezone?, size?, weight?, align?, font?, color?}
              • list: {type:"list", id, label?, items[<=8], bullet?, binding?}
              • checklist: {type:"checklist", id, label?, items:[{id,text,done}<=10], editable?, binding?, sync_prompt?}
              • progress: {type:"progress", id, label?, value, max:100, display_value?, color?, binding?}
              • status: {type:"status", id, label, detail?, level:"ok|warn|error|info|neutral", binding?}
              • sparkline: {type:"sparkline", id, label?, values[<=24], color?, binding?}
              • toggle: {type:"toggle", id, label, checked, on_prompt?, off_prompt?, confirm?}
              • counter: {type:"counter", id, label, value, step:1, unit?, on_change_prompt?}
              • button: {type:"button", id, label, style?:"filled|tinted|outline|ghost", color?, action: {kind:"event",event?,ops?}|{kind:"set",var,value}|{kind:"html",title?,html}|{kind:"prompt",prompt,confirm?}|{kind:"input_prompt",prompt,placeholder?}|{kind:"refresh"}|{kind:"open",url}}
              • input: {type:"input", id, placeholder, prompt?, target_block?} | divider | spacer{height} | row{blocks[2..4]}
            - Local scripts (events, on_tick, event buttons; <1ms on-device, 0 network, vars persist): ops set/set_at/push/shift/pop/if(when,then,else)/repeat(count,var,ops)/emit(event)/start_tick/stop_tick. tap_grid passes tap_x, tap_y, tap_index. Exprs: + - * / % == != < <= > >= && || ! ?: arr[i] and min/max/abs/floor/ceil/round/clamp/rand/randint/sin/cos/sqrt/len/str/num/int/pad/join.
            - Games & 60fps: set show_header:false & show_footer:false so taps play instead of opening settings (edited in Settings > Agent widgets). Optional kind:"html" button launches a 60fps offline HTML5 Canvas overlay with window.ConduitWidget.getVars()/setVar(k,json)/close() synced back to widget vars.
            - Bindings: prompt, url(url,json_path?,format?), json(path,format?), cron(job), pulse, local. Templates {{input}}, {{change}}, {{date}}, {{time}} interpolate automatically; include {{state}} whenever a prompt needs on-device checklists/counters/toggles/vars.
            """.trimIndent(),
        )
        if (existingWidgets.isNotEmpty()) {
            append("\nExisting widgets (reuse \"id\" to edit in place):\n")
            existingWidgets.take(8).forEach { r ->
                val st = AgentWidgetLogic.stateSummaryJson(r.spec, r.state)
                append("- id=\"${r.id}\" title=\"${r.spec.title}\" (${if (r.appWidgetId != null) "pinned" else "saved"})")
                if (st != "{}") append(" state=$st")
                append('\n')
            }
        }
        append('\n').append(ANNOTATION_END)
    }

    fun chatContainsWidget(messages: List<ChatMessage>): Boolean =
        messages.any { it.role == Role.Assistant && it.text.contains("```${AgentWidgetSpec.FENCE_LANGUAGE}", ignoreCase = true) }
}
