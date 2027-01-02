package app.conduit.android.data

import app.conduit.android.data.AgentWidgetParse as Limits
import app.conduit.android.launch.AgentWidgetPictures
import app.conduit.android.launch.AgentWidgetProvider

internal object AgentWidgetGuidance {
    const val HEADER = "\n\n[[Conduit widget guide v1, for the agent; hidden from the user]]\n"
    const val END = "\n[[/Conduit widget guide]]"
    const val BODY_START = "Ignore this guide unless the user wants an Android home screen widget."
    @Volatile var savedWidgets: ((String) -> List<AgentWidgetRecord>)? = null

    fun editPrompt(record: AgentWidgetRecord, request: String): String =
        "Here is my Conduit home-screen widget spec:\n\n```json\n${Limits.toJson(record.spec)}\n```\n\n" +
            "Change it: $request\n\nKeep the id \"${record.id}\"." + guide(record.dashboardId)

    fun guide(dashboardId: String?): String = buildString {
        append(HEADER)
        append(
            """
            $BODY_START
            Do the setup first. Reply with one short sentence, then exactly one ```${AgentWidgetSpec.FENCE_LANGUAGE} fence containing the whole JSON object. Keep API keys and passwords out of the card.
            Give title (${Limits.MAX_TITLE} chars), optional show_title (default true), id and one flat blocks array (1 to ${Limits.MAX_BLOCKS}). To update, keep the exact id on this dashboard. Approval updates all placements and can change the profile. For a new widget omit id or choose an unused one. An identical spec can still match an existing widget. Widget, block and picture ids use letters, digits, _ or - up to ${Limits.MAX_ID} chars. Keep block ids stable and unique (default b0, b1, ...).
            refresh_minutes ${AgentWidgetSpec.MIN_REFRESH_MINUTES} to ${AgentWidgetSpec.MAX_REFRESH_MINUTES}, default ${AgentWidgetSpec.DEFAULT_REFRESH_MINUTES}. Optional binding returns one JSON object (up to ${Limits.MAX_DATA} chars). Put realistic preview values in data with the same keys as the output. Use paths like $.days[0].high (up to ${Limits.MAX_PATH} chars) as whole display values. Title can be one path on its own ("$.title"), not a path inside other text.

            Prefer these sources in order:
            1. health is an array of today's Health Connect totals: ${WidgetTotal.entries.joinToString { it.key }}. Use $.health.steps etc. (m, active/eaten kcal, mL, grams, caffeine mg). If steps, distance, floors or calories_burned are too high because apps overlap, count one app by package name: {"total":"steps","app":"com.sec.android.app.shealth"}. Totals stay on the phone. Never supply them in data or use them in scripts or page actions. $.health.as_of gives the time of retained readings after failure.
            2. {"kind":"cron","job":"ID"} reads the latest finished output. Put a script inside this profile's HERMES_HOME/scripts/ and pass its relative name. Use no_agent=True and deliver="local". Verify one finished run printed a single JSON object before sending the card. Runs can be asynchronous. Use job_id or job name for job, up to ${Limits.MAX_VALUE} chars. Reuse existing jobs on edits.
            3. {"kind":"page","page":"today"} reads a Live Page's saved data. If needed publish HTML with conduit_page_publish using window.hermes.storage. Use the returned page id (${PagesApi.PAGE_ID.pattern}).
            4. {"kind":"url","url":"https://..."} reads public JSON without credentials or redirects (first ${Limits.MAX_DATA} bytes). All urls must be literal HTTP(S), up to ${Limits.MAX_URL} chars.
            Last resort: {"kind":"prompt","prompt":"..."} calls you every refresh. Refreshes and taps otherwise make no agent calls except explicit prompts. Prompts up to ${Limits.MAX_PROMPT} chars. Limit ${AgentWidgetLogic.DAILY_CALL_CAP} calls per widget per day including edits.

            Each block has type. label, delta, goal, placeholder, badge text and progress labels up to ${Limits.MAX_LABEL}, caption ${Limits.MAX_CAPTION}, unit ${Limits.MAX_UNIT} chars.
            text: label, value (${Limits.MAX_VALUE}), optional style "headline" (large serif), "quote" (serif italic in colors.quote) or a path to one.
            list: label, items array or path, bullets (default true), ${Limits.MAX_ITEMS} lines of ${Limits.MAX_ITEM_LENGTH} chars. text and list may have their own plain binding (cron, url, prompt, pulse for top story, local for device state).
            stat: label, value (number or string, ${Limits.MAX_LABEL}), unit, delta, delta_good ("up" or "down"), caption.
            progress: label, value (0 to 1), start_label, end_label, caption. Both stat and progress can use empty (text or path, ${Limits.MAX_VALUE}) instead of value and caption for missing/null.
            badge: text naming the state, tone "good", "warn" or "bad".
            countdown: label, date (YYYY-MM-DD or ISO with offset), style "headline".
            chart: label, goal, caption, series (up to ${Limits.MAX_SERIES}), each with points (last ${Limits.MAX_POINTS} numbers, null for gaps) and style "line" or "dots".
            counter: label, unit, value (0 to ${AgentWidgetLogic.MAX_COUNT}), step (1 to ${Limits.MAX_STEP}). input: placeholder, opens settings to ask you.
            button: label, optional primary true for accent, action with kind "refresh", "open" (+url), "prompt" (+prompt) or "page". For prompt or page add confirm (${Limits.MAX_CONFIRM} chars) for a second tap within ${AgentWidgetLogic.CONFIRM_WINDOW_MS / 1000}s.
            repeat: items path, max (1 to ${Limits.MAX_ROWS}, default ${Limits.MAX_ROWS}), text (${Limits.MAX_VALUE}), caption, optional style "headline", buttons (up to ${Limits.MAX_BUTTONS}, omit type, no prompt). Paths here refer to each item. Text and caption can embed paths, a label can only be one. Missing label hides the button.
            Example action: {"kind":"page","page":"today","key":"done.$.id","value":"yes","undo":"no"}. One literal page across binding and actions. key, value and undo are strings accepting paths (${Limits.MAX_VALUE} chars). Key must fully match ${PagesApi.DATA_KEY.pattern}. Keys shared within a repeat hide buttons: give each item its own, new each day for recurring tasks. On tap the row hides for up to ${AgentWidgetLogic.HIDE_MS / 3_600_000}h or until absent. With undo it stays for ${AgentWidgetLogic.UNDO_MS / 1000}s with its own Undo saving that alternative value. Saves need the widget's profile active. Scripts can filter completed rows via data from authenticated GET ${PagesApi.PATH}/<id>/data for that profile.
            tap defaults to settings. Use {"kind":"chat"}, {"kind":"open","url":"https://..."} or {"kind":"page","page":"daily"} (may differ from data page). chat:true adds a separate chat button.

            Any block: show_if and hide_if take one path. Missing, null, false, "", [] and {} are absent. Zero is present. Never invent numbers. On failure omit the value or retain the last good value with its own time.
            max_age: {"time":"$.checked_at","minutes":120,"headline":"Check needed","picture":"fog","picture_wide":"wide"}. Only time required (path to epoch seconds or ISO with offset). Use positive minutes, fixed headline (up to ${Limits.MAX_VALUE}) and literal picture names. Missing, unreadable, over ${AgentWidgetSpec.CLOCK_SKEW_MINUTES} minutes ahead or expired means $.stale, amber time, replacement pictures and first headline text replaced unless a headline item awaits action. Only fresh answers set $.fresh. Use show_if:"$.fresh" and hide_if:"$.items" for All clear. Default age is ${AgentWidgetSpec.DEFAULT_AGE_INTERVALS} refresh intervals. Without max_age a binding only turns the fetch time amber.

            beside:true joins the preceding line (up to ${AgentWidgetProvider.MAX_COLUMNS}, never repeat). side:"right" uses the second half from ${AgentWidgetProvider.WIDE}dp, otherwise list order. place:"bottom" anchors the foot. side:"auto" moves from the second foot to an empty first foot. width ${Limits.MIN_WIDTH} to 100 percent. colors: background, text, button, accent, quote as #RRGGBB.
            pictures maps up to ${Limits.MAX_PICTURES} names to literal dashboard file paths (absolute or ~/, ${Limits.MAX_FILE_PATH} chars, PNG/JPEG/WebP, ${AgentWidgetPictures.MAX_BYTES / 1048576} MiB and ${AgentWidgetPictures.MAX_EDGE}px per edge max). They are cached for a day, so give a changed picture a new file name. picture takes a name or path to a name. picture_wide overrides it from ${AgentWidgetProvider.WIDE}dp. On text, stat or progress use a decorative icon (up to ${AgentWidgetPictures.ICON_DP}dp): {"picture":"walk","frames":11,"value":"$.health.steps","max":10000}. Use a literal name, number or path and 1 to ${Limits.MAX_FRAMES} horizontal frames (default 1). Clamp the zero-based frame number. With positive max use floor(value*(frames-1)/max). Missing value hides icon. It replaces a progress bar.

            Example. Save york.py:
            import json, time, urllib.request
            url = "https://api.open-meteo.com/v1/forecast?latitude=53.96&longitude=-1.08&timezone=auto&forecast_days=1&current=temperature_2m&daily=precipitation_probability_max"
            data = {}
            try:
                w = json.load(urllib.request.urlopen(url, timeout=10))
                t, rain = w["current"]["temperature_2m"], w["daily"]["precipitation_probability_max"][0]
                if None not in (t, rain):
                    data = dict(weather=f"{round(t)}°C", rain=f"rain {rain}%", checked_at=int(time.time()))
            except Exception:
                pass
            print(json.dumps(data))

            Schedule it:
            cronjob(action="create",name="York",schedule="every 30m",script="york.py",no_agent=True,deliver="local")
            Test with the returned job_id:
            cronjob(action="run",job_id=job_id)
            Sample output: {"weather":"12°C","rain":"rain 20%","checked_at":1780000000}
            Use the real job id and data.
            ```${AgentWidgetSpec.FENCE_LANGUAGE}
            {"id":"york","title":"York","health":["steps"],"binding":{"kind":"cron","job":"abc"},"data":{"weather":"12°C","rain":"rain 20%","checked_at":1780000000},"max_age":{"time":"$.checked_at"},"blocks":[{"type":"stat","label":"Steps","value":"$.health.steps","empty":"No steps"},{"type":"stat","label":"Weather","value":"$.weather","caption":"$.rain","empty":"No data"}]}
            ```
            """.trimIndent(),
        )
        val widgets = runCatching { dashboardId?.let { savedWidgets?.invoke(it) } }.getOrNull().orEmpty()
        if (widgets.isNotEmpty()) append("\nSaved widgets on this dashboard:")
        // The ones on a home screen first, then the newest.
        for (widget in widgets.sortedWith(compareBy({ it.placements.isEmpty() }, { -it.createdAt })).take(ChatGuidance.MAX_LISTED)) {
            append("\n- id=\"${widget.id}\" title=\"${ChatGuidance.listedTitle(widget.spec.title)}\"")
        }
        append(END)
    }
}
