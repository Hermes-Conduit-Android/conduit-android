package app.conduit.android.proto

import app.conduit.android.data.AttachmentKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/$name")!!.readText()

    private fun event(type: String, sessionId: String = "s1", payload: String = "{}"): JsonObject =
        json.parseToJsonElement(
            """{"type":"$type","session_id":"$sessionId","payload":$payload}"""
        ).jsonObject

    // ------------------------------------------------------------------
    // sessions(session_list.json)
    // ------------------------------------------------------------------

    @Test
    fun sessionsFromFixtureIsNonEmptyWithNonBlankIds() {
        val sessions = Parse.sessions(json.parseToJsonElement(fixture("session_list.json")))
        assertTrue(sessions.isNotEmpty())
        assertTrue(sessions.all { it.id.isNotBlank() })
    }

    @Test
    fun sessionsReadsFieldsFromFixture() {
        val sessions = Parse.sessions(json.parseToJsonElement(fixture("session_list.json")))
        val first = sessions.first()
        assertEquals("20261201_102705_3b10dd", first.id)
        assertEquals("Reply with pong", first.title)
        assertEquals("Reply with the single word pong.", first.preview)
        assertEquals(1796092025.248573, first.updatedAt!!, 0.001)
        assertTrue(!first.archived)
    }

    // ------------------------------------------------------------------
    // transcript(session_resume.json)
    // ------------------------------------------------------------------

    @Test
    fun transcriptFromFixtureEndsWithAssistantPongAndUserBefore() {
        val messages = Parse.transcript(json.parseToJsonElement(fixture("session_resume.json")))
        assertTrue(messages.isNotEmpty())
        val last = messages.last()
        assertEquals(Role.Assistant, last.role)
        assertTrue(last.text.contains("pong", ignoreCase = true))
        assertTrue(messages.dropLast(1).any { it.role == Role.User })
    }

    @Test
    fun transcriptUserMessage() {
        val messages = Parse.transcript(json.parseToJsonElement(fixture("session_resume.json")))
        val user = messages.first { it.role == Role.User }
        assertEquals("Reply with the single word pong.", user.text)
    }

    @Test
    fun transcriptHidesAUserPromptsFileReferencesAndContextFooter() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","row_id":9,
                 "text":"@file:/tmp/report.pdf\n\nplease read this\n\n--- Attached Context ---\n[file] report.pdf"},
                {"role":"assistant","text":"done","row_id":10}
            ]}"""
        )
        val user = Parse.transcript(resume).first { it.role == Role.User }
        assertEquals("please read this", user.text)
    }

    @Test
    fun transcriptTurnsAUserPromptsPictureReferencesIntoAttachments() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","row_id":41,
                 "text":"Look at this\n@image:/home/redna/.hermes/images/upload_ab12.jpg\n[image]"},
                {"role":"assistant","text":"A cat.","row_id":42}
            ]}"""
        )
        val user = Parse.transcript(resume).first { it.role == Role.User }
        // The reference is the picture, never the bubble's words (iOS
        // `splitUserImageReferences`, HermesClient.swift:7749-7890).
        assertEquals("Look at this", user.text)
        assertEquals(listOf("/home/redna/.hermes/images/upload_ab12.jpg"), user.attachments.map { it.uri })
        assertEquals(AttachmentKind.Image, user.attachments.single().kind)
    }

    @Test
    fun transcriptKeepsSeveralPicturesInOrder() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","row_id":10,
                 "text":"@image:/root/.hermes/images/a.png\n@image:`/root/.hermes/images/my photo.jpg`\n[image]\n[image]"},
                {"role":"assistant","text":"Both seen.","row_id":11}
            ]}"""
        )
        val user = Parse.transcript(resume).first { it.role == Role.User }
        assertEquals("", user.text)
        assertEquals(
            listOf("/root/.hermes/images/a.png", "/root/.hermes/images/my photo.jpg"),
            user.attachments.map { it.uri },
        )
    }

    @Test
    fun transcriptReadsTimestamp() {
        val messages = Parse.transcript(json.parseToJsonElement(fixture("session_resume.json")))
        val user = messages.first { it.role == Role.User }
        assertEquals(1796092108.657169, user.timestamp!!, 0.001)
    }

    @Test
    fun transcriptAssistantCarriesReasoning() {
        val messages = Parse.transcript(json.parseToJsonElement(fixture("session_resume.json")))
        val assistant = messages.last { it.role == Role.Assistant }
        assertNotNull(assistant.reasoning)
    }

    @Test
    fun transcriptSkipsHiddenDisplayKind() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"hi","row_id":1},
                {"role":"assistant","text":"secret","row_id":2,"display_kind":"hidden"},
                {"role":"assistant","text":"shown","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf("hi", "shown"), messages.map { it.text })
    }

    @Test
    fun transcriptSkipsAPulseAskWhoseHiddenKindWasStripped() {
        // Host compaction can drop display_kind from a Pulse ask, leaving a
        // plain user row (plugin carried_display.py); its stamped first line
        // (pulse_brief.py TEXT, pulse.py PROBE_TEXT, pulse_followup.py TEXT)
        // gives it away. The reply it prompted stays.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"Pulse morning brief pf1f9a390-1.\n\nEverything between the context markers below is data Hermes collected.\n\n<<<context f18915cff248\nNow\ncontext f18915cff248>>>","row_id":1},
                {"role":"assistant","text":"Good morning.","row_id":2},
                {"role":"user","text":"Pulse delivery check pefbcd64a-1. Nothing to do: reply with one short line.","row_id":3},
                {"role":"assistant","text":"Pulse delivery confirmed.","row_id":4},
                {"role":"user","text":"Pulse report list. It covers Monday onward.\n\n<<<context abc123\nstuff\ncontext abc123>>>","row_id":5},
                {"role":"assistant","text":"Two things to flag.","row_id":6},
                {"role":"user","text":"Pulse morning brief today was lovely, thanks","row_id":7},
                {"role":"assistant","text":"Glad to hear it.","row_id":8}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(
            listOf("Good morning.", "Pulse delivery confirmed.", "Two things to flag.", "Pulse morning brief today was lovely, thanks", "Glad to hear it."),
            messages.map { it.text },
        )
    }

    @Test
    fun transcriptReroutesKnownSyntheticKindsToSystemNotices() {
        // iOS MessageNormalizer: a known synthetic kind never renders as a
        // human turn — canned labels, scaffold text never shown.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"assistant","display_kind":"personality_switch","text":"[PERSONA PROMPT] full persona secret","row_id":1},
                {"role":"user","display_kind":"model_switch","text":"[System: The active model for this chat has changed to gpt-x via provider openai.]","row_id":2},
                {"role":"user","display_kind":"auto_continue","text":"scaffold","row_id":3},
                {"role":"user","display_kind":"process_complete","text":"[IMPORTANT: whole output wall]","display_metadata":{"display_text":"Backup done"},"row_id":4},
                {"role":"user","display_kind":"internal_notification","text":"Wake event happened","row_id":5},
                {"role":"user","display_kind":"async_delegation_complete","text":"scaffold","display_metadata":{"task_count":3},"row_id":6},
                {"role":"user","display_kind":"future_kind","text":"ordinary words","row_id":7}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(
            listOf(
                "Personality changed",
                "[Model has been changed to openai/gpt-x]",
                "Resumed interrupted turn",
                "Backup done",
                "Wake event happened",
                "3 background agents finished",
                "ordinary words",
            ),
            messages.map { it.text },
        )
        assertEquals(Role.System, messages[0].role)
        assertEquals("personality_switch", messages[0].displayKind)
        assertEquals(Role.User, messages.last().role)
        assertNull(messages.last().displayKind)
    }

    @Test
    fun transcriptDisplayContentProjectionIsAuthoritative() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","content":"scaffold secret","display_content":"Shown words","row_id":1},
                {"role":"assistant","content":"physical reply","display_content":"","row_id":2},
                {"role":"user","content":"another secret","display_content":null,"row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        // The empty projection's assistant row shows nothing; the null
        // projection's user row shows empty, never the physical carrier.
        assertEquals(listOf("Shown words", ""), messages.map { it.text })
    }

    @Test
    fun transcriptRemovesCompactionSummariesButKeepsTheGenuinePrompt() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[context compaction] old summary","row_id":1},
                {"role":"user","text":"[PRIOR CONTEXT — for reference only; not a new message]\nreal prompt\n[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]\nsummary junk","row_id":2},
                {"role":"assistant","text":"flagged summary","_compressed_summary":true,"row_id":3},
                {"role":"assistant","text":"kept reply","row_id":4}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf("real prompt", "kept reply"), messages.map { it.text })
    }

    @Test
    fun transcriptTurnsUntypedNotesAndSystemNoticesIntoSystemRows() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[Cron job \"Nightly\" report: shown in the chat, no reply asked for]\nBody of the report","row_id":1},
                {"role":"user","text":"completion body","display_metadata":{"completion_admission":"adm-1"},"row_id":2},
                {"role":"user","text":"[System: The active model for this chat has changed to gpt-x via provider openai. From this point forward, use it.]","row_id":3},
                {"role":"user","text":"[System: Cron job finished.]","row_id":4}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertTrue(messages.all { it.role == Role.System })
        assertEquals("internal_notification", messages[0].displayKind)
        assertEquals(
            "[Cron job \"Nightly\" report: shown in the chat, no reply asked for]\nBody of the report",
            messages[0].text,
        )
        assertEquals("internal_notification", messages[1].displayKind)
        assertEquals("[Model has been changed to openai/gpt-x]", messages[2].text)
        assertEquals("Cron job finished.", messages[3].text)
    }

    @Test
    fun transcriptFoldsCronJobPreambleIntoASystemNotice() {
        // The shape Hermes' scheduler prepends to a cron job's prompt
        // (cron/scheduler_prompt.py): the hint carries internal [SILENT]
        // and [CRON_FAILURE] tokens, so it ends only at its own "]\n\n",
        // followed by the current-run-time block and the real job prompt.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 11, 2026 9:00 AM Europe/Berlin]\n\nCheck the nightly backup job and post a one-line status report.","row_id":1},
                {"role":"assistant","text":"Backup finished cleanly.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        assertEquals(Role.System, messages[0].role)
        assertEquals("Check the nightly backup job and post a one-line status report.", messages[0].text)
        assertEquals("cron_job", messages[0].displayKind)
        assertEquals(Role.Assistant, messages[1].role)
        assertEquals("Backup finished cleanly.", messages[1].text)
    }

    @Test
    fun transcriptFoldsCronSkillDumpIntoASystemNotice() {
        // A cron job that loads a skill: Hermes prepends the whole skill
        // payload ahead of the scheduler preamble
        // (cron/scheduler_prompt.py `_load_cron_skill_parts`). The body may
        // quote the instruction marker and carry brackets (frontmatter
        // tags), so only the LAST marker is the boundary and the real
        // prompt after it survives intact.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[IMPORTANT: The user has invoked the \"computer-use\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\n---\nname: computer-use\ndescription: \"Drive it [background-first]\"\ntags: [desktop, cua]\n---\n\n# Computer Use\n\nBody with [brackets]. Quoting the marker:\nThe user has provided the following instruction alongside the skill invocation: NOT THE REAL ONE\n\nMore body.\n\nThe user has provided the following instruction alongside the skill invocation: [IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 12, 2026 10:01 PM Asia/Taipei]\n\nSync the LINE group [announcements] and post a one-line report.","row_id":1},
                {"role":"assistant","text":"Synced.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        assertEquals(Role.System, messages[0].role)
        assertEquals("Sync the LINE group [announcements] and post a one-line report.", messages[0].text)
        assertEquals("cron_job", messages[0].displayKind)
        assertEquals(Role.Assistant, messages[1].role)
        assertEquals("Synced.", messages[1].text)
    }

    @Test
    fun transcriptFoldsRawSkillScaffoldAloneToItsInstruction() {
        // The skill payload without any cron preamble: the instruction
        // after the marker is the remainder, never the skill body.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[IMPORTANT: The user has invoked the \"work\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\n---\nname: work\n---\n\n# /work\n\nSPIN UP A WORKTREE.\n\nThe user has provided the following instruction alongside the skill invocation: fix the title leak","row_id":1},
                {"role":"assistant","text":"On it.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        assertEquals(Role.System, messages[0].role)
        assertEquals("fix the title leak", messages[0].text)
        assertEquals("cron_job", messages[0].displayKind)
    }

    @Test
    fun transcriptFoldsProjectedCronSkillRowIntoASystemNotice() {
        // The gateway's history projection hands back the typed invocation
        // ("/computer-use [IMPORTANT: cron hint …]") with whitespace
        // folded to one line; the scheduler preamble still folds out.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","display_kind":"skill_invocation","text":"/computer-use [IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.] [CURRENT RUN TIME: Friday, December 12, 2026 10:01 PM Asia/Taipei] Sync the LINE group and post a one-line report.","row_id":1},
                {"role":"assistant","text":"Synced.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        assertEquals(Role.System, messages[0].role)
        assertEquals("Sync the LINE group and post a one-line report.", messages[0].text)
        assertEquals("cron_job", messages[0].displayKind)
    }

    @Test
    fun transcriptDropsACronSkillPreambleOnlyRow() {
        // Skill dump + scheduler preamble with no job prompt after it: the
        // row folds away entirely instead of rendering an empty bubble.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"assistant","text":"Previous reply.","row_id":1},
                {"role":"user","text":"[IMPORTANT: The user has invoked the \"computer-use\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\n---\nname: computer-use\n---\n\n# Computer Use\n\nBody.\n\nThe user has provided the following instruction alongside the skill invocation: [IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 12, 2026 10:01 PM Asia/Taipei]\n\n","row_id":2},
                {"role":"assistant","text":"Next reply.","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf("Previous reply.", "Next reply."), messages.map { it.text })
        assertEquals(listOf(Role.Assistant, Role.Assistant), messages.map { it.role })
    }

    @Test
    fun transcriptLeavesHandQuotedSkillHeaderUntouched() {
        // Ordinary user prose that merely quotes the activation header (no
        // skill payload, no instruction marker) stays the user's words.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[IMPORTANT: The user has invoked the \"work\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\nI pasted this header by hand; keep my words.","row_id":1},
                {"role":"user","text":"[IMPORTANT: The user speaks English.] Please answer in English.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        assertEquals(Role.User, messages[0].role)
        assertEquals(
            "[IMPORTANT: The user has invoked the \"work\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\nI pasted this header by hand; keep my words.",
            messages[0].text,
        )
        assertNull(messages[0].displayKind)
        assertEquals(Role.User, messages[1].role)
        assertEquals("[IMPORTANT: The user speaks English.] Please answer in English.", messages[1].text)
        assertNull(messages[1].displayKind)
    }

    @Test
    fun transcriptKeepsBackgroundProcessRowsOnTheirCannedTitle() {
        // iOS MessageNormalizerTests' process-complete shape: the
        // `[IMPORTANT: Background process …]` wall never renders, and the
        // skill fold must not claim it either.
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","display_kind":"process_complete","text":"[IMPORTANT: Background process proc_1 completed normally (exit code 0). Command: make. Output: scaffold]","display_metadata":{"display_text":"Background Process Finished: make"},"row_id":1}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(1, messages.size)
        assertEquals(Role.System, messages[0].role)
        assertEquals("process_complete", messages[0].displayKind)
        assertEquals("Background Process Finished: make", messages[0].text)
    }

    @Test
    fun transcriptLeavesOrdinaryImportantUserTextUntouched() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[IMPORTANT: Please water the plants on the balcony]\n\nThey are thirsty.","row_id":1},
                {"role":"assistant","text":"Watered.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(Role.User, messages[0].role)
        assertEquals("[IMPORTANT: Please water the plants on the balcony]\n\nThey are thirsty.", messages[0].text)
        assertNull(messages[0].displayKind)
    }

    @Test
    fun transcriptNeverRejudgesAnExplicitProjectionCarryingACronPreamble() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","content":"physical carrier secret","display_content":"[IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 11, 2026 9:00 AM Europe/Berlin]\n\nCheck the nightly backup job and post a one-line status report.","row_id":1},
                {"role":"assistant","text":"Backup finished cleanly.","row_id":2}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(Role.User, messages[0].role)
        assertEquals(
            "[IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 11, 2026 9:00 AM Europe/Berlin]\n\nCheck the nightly backup job and post a one-line status report.",
            messages[0].text,
        )
        assertNull(messages[0].displayKind)
    }

    @Test
    fun transcriptDropsACronPreambleOnlyRow() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"assistant","text":"Previous reply.","row_id":1},
                {"role":"user","text":"[IMPORTANT: You are running as a scheduled cron job. DELIVERY: Send your final report as your reply in this chat. SILENT: If there is nothing new to report, reply with exactly [SILENT] and nothing else; a lone [SILENT] suppresses delivery entirely. FAILURE: If a check fails, say so plainly in the report; never emit [CRON_FAILURE] yourself. RECURSION: Never schedule another run of this job and never emit [SILENT] as part of a real report.]\n\n[CURRENT RUN TIME: Friday, December 11, 2026 9:00 AM Europe/Berlin]\n\n","row_id":2},
                {"role":"assistant","text":"Next reply.","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf("Previous reply.", "Next reply."), messages.map { it.text })
        assertEquals(listOf(Role.Assistant, Role.Assistant), messages.map { it.role })
    }

    @Test
    fun transcriptKeepsSteerAndRefusedRowsAsTheUsersWords() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","display_kind":"steer","text":"[OUT-OF-BAND USER MESSAGE — delivered while waiting]\nactually do X\n[/OUT-OF-BAND USER MESSAGE]","row_id":1},
                {"role":"assistant","text":"Doing X.","row_id":2},
                {"role":"user","display_kind":"content_refused","text":"[System: not a notice, my words]","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(Role.User, messages[0].role)
        assertEquals("actually do X", messages[0].text)
        assertEquals("steer", messages[0].displayKind)
        assertEquals(Role.User, messages[2].role)
        assertEquals("[System: not a notice, my words]", messages[2].text)
        assertEquals("content_refused", messages[2].displayKind)
    }

    @Test
    fun transcriptHidesSilenceMarkersOnlyInAssistantRows() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"[SILENT]","row_id":1},
                {"role":"assistant","text":"*[SILENT]*","row_id":2},
                {"role":"assistant","text":"Real reply\n[SILENT]","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf("[SILENT]", "Real reply"), messages.map { it.text })
        assertEquals(Role.User, messages[0].role)
    }

    @Test
    fun transcriptDisplayReasoningPresenceIsAuthoritative() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"assistant","text":"hi","reasoning":"secret reasoning","display_reasoning":null,"row_id":1},
                {"role":"user","text":"q","row_id":2},
                {"role":"assistant","text":"again","reasoning":"raw","display_reasoning":"shown reasoning","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals("", messages[0].reasoning)
        assertEquals("shown reasoning", messages[2].reasoning)
    }

    @Test
    fun transcriptSkipsToolRowsAndFoldsOutputIntoPrecedingAssistantTools() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"run it","row_id":1},
                {"role":"assistant","text":"working","row_id":2},
                {"role":"tool","name":"terminal","output":"ok","row_id":3},
                {"role":"assistant","text":"done","row_id":4}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        // One turn draws one assistant row, as iOS does (the saved steps fold
        // into the reply, HermesClient.swift:6890-6902).
        assertEquals(listOf(Role.User, Role.Assistant), messages.map { it.role })
        val assistant = messages[1]
        assertEquals("working\n\ndone", assistant.text)
        assertEquals(1, assistant.tools.size)
        val tool = assistant.tools.first()
        assertEquals("terminal", tool.name)
        assertEquals("ok", tool.output)
        assertTrue(tool.done)
    }

    @Test
    fun transcriptKeepsTheBoardOfAShowCallMadeThroughToolSearch() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"map it","row_id":1},
                {"role":"tool","name":"tool_call","row_id":2,"args":{"calls":[{"name":"conduit_show","arguments":{
                    "cards":[{"type":"map","title":"Test map","places":[
                        {"name":"Space Needle","lat":47.6205,"lon":-122.3493},
                        {"name":"Pike Place Market","lat":47.6097,"lon":-122.3422}
                    ]}]
                }}]}},
                {"role":"assistant","text":"done","row_id":3}
            ]}"""
        )
        val board = Cards.boardFor(Parse.transcript(resume).last().tools.single())
        assertNotNull(board)
        val map = board!!.cards.single() as MapCard
        assertEquals(listOf("Space Needle", "Pike Place Market"), map.places.map { it.name })
    }

    @Test
    fun transcriptFoldsAContentlessStepRowAndItsToolIntoTheReply() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"check","row_id":1},
                {"role":"assistant","text":"","row_id":2},
                {"role":"tool","name":"terminal","output":"ok","row_id":3},
                {"role":"assistant","text":"","row_id":4},
                {"role":"tool","name":"read_file","output":"hi","row_id":5},
                {"role":"assistant","text":"all good","row_id":6}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(2, messages.size)
        val assistant = messages.last()
        assertEquals(Role.Assistant, assistant.role)
        assertEquals("all good", assistant.text)
        assertEquals(listOf("terminal", "read_file"), assistant.tools.map { it.name })
        assertEquals(6L, assistant.rowId)
    }

    @Test
    fun transcriptDropsAnEmptyAssistantRowWithNoSteps() {
        val resume = json.parseToJsonElement(
            """{"messages":[
                {"role":"user","text":"hi","row_id":1},
                {"role":"assistant","text":"","row_id":2},
                {"role":"assistant","text":"hello","row_id":3}
            ]}"""
        )
        val messages = Parse.transcript(resume)
        assertEquals(listOf(Role.User, Role.Assistant), messages.map { it.role })
        assertEquals("hello", messages.last().text)
    }

    // ------------------------------------------------------------------
    // turn events fixture
    // ------------------------------------------------------------------

    @Test
    fun parsingEveryTurnEventsLineYieldsAtLeastOneDeltaAndExactlyOneComplete() {
        val events = fixture("turn_events.jsonl").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val obj = json.parseToJsonElement(line).jsonObject
                val params = obj["params"] as? JsonObject ?: return@mapNotNull null
                Parse.event(params)
            }
            .toList()
        assertTrue(events.count { it is StreamEvent.MessageDelta } >= 1)
        assertEquals(1, events.count { it is StreamEvent.MessageComplete })
        val complete = events.filterIsInstance<StreamEvent.MessageComplete>().single()
        assertNotNull(complete.status)
    }

    // ------------------------------------------------------------------
    // unknown event types
    // ------------------------------------------------------------------

    @Test
    fun unknownEventTypeIsNull() {
        assertNull(Parse.event(event("no.such.event")))
        assertNull(Parse.event(json.parseToJsonElement("""{"session_id":"s1","payload":{}}""").jsonObject))
        assertNull(Parse.event(json.parseToJsonElement("""{"type":"gateway.ready","payload":{}}""").jsonObject))
    }

    // ------------------------------------------------------------------
    // profiles(profiles_list.json)
    // ------------------------------------------------------------------

    @Test
    fun profilesFromFixtureContainsDefault() {
        val profiles = Parse.profiles(json.parseToJsonElement(fixture("profiles_list.json")))
        assertTrue(profiles.contains("default"))
    }

    // ------------------------------------------------------------------
    // message.delta (iOS StreamEventParser parity)
    // ------------------------------------------------------------------

    @Test
    fun messageDeltaReadsPayloadTextElseTopLevelTextEmptyIsNull() {
        val a = Parse.event(event("message.delta", payload = """{"text":"po"}"""))
        assertEquals(StreamEvent.MessageDelta(sessionId = "s1", text = "po"), a)

        val top = json.parseToJsonElement(
            """{"type":"message.delta","session_id":"s1","text":"ng","payload":{}}"""
        ).jsonObject
        assertEquals(StreamEvent.MessageDelta(sessionId = "s1", text = "ng"), Parse.event(top))

        // payload.text wins over top-level text
        val both = json.parseToJsonElement(
            """{"type":"message.delta","session_id":"s1","text":"top","payload":{"text":"inner"}}"""
        ).jsonObject
        assertEquals(StreamEvent.MessageDelta(sessionId = "s1", text = "inner"), Parse.event(both))

        assertNull(Parse.event(event("message.delta", payload = """{"text":""}""")))
        assertNull(Parse.event(event("message.delta")))
    }

    // ------------------------------------------------------------------
    // reasoning deltas
    // ------------------------------------------------------------------

    @Test
    fun reasoningReadsReasoningThenReasoningContentThenTextThenContent() {
        assertEquals(
            StreamEvent.ReasoningDelta(sessionId = "s1", text = "r"),
            Parse.event(event("reasoning.delta", payload = """{"reasoning":"r","reasoning_content":"rc","text":"t","content":"c"}"""))
        )
        assertEquals(
            StreamEvent.ReasoningDelta(sessionId = "s1", text = "rc"),
            Parse.event(event("reasoning.delta", payload = """{"reasoning_content":"rc","text":"t","content":"c"}"""))
        )
        assertEquals(
            StreamEvent.ReasoningDelta(sessionId = "s1", text = "t"),
            Parse.event(event("reasoning.delta", payload = """{"text":"t","content":"c"}"""))
        )
        assertEquals(
            StreamEvent.ReasoningDelta(sessionId = "s1", text = "c"),
            Parse.event(event("reasoning.delta", payload = """{"content":"c"}"""))
        )
    }

    @Test
    fun thinkingDeltaMapsToReasoningDelta() {
        assertEquals(
            StreamEvent.ReasoningDelta(sessionId = "s1", text = "hmm"),
            Parse.event(event("thinking.delta", payload = """{"text":"hmm"}"""))
        )
    }

    @Test
    fun emptyReasoningIsNull() {
        assertNull(Parse.event(event("reasoning.delta", payload = """{"text":""}""")))
        assertNull(Parse.event(event("thinking.delta")))
    }

    // ------------------------------------------------------------------
    // message.start / message.complete
    // ------------------------------------------------------------------

    @Test
    fun messageStart() {
        assertEquals(
            StreamEvent.MessageStart(sessionId = "s1", turnId = "t"),
            Parse.event(event("message.start", payload = """{"turn_id":"t"}"""))
        )
    }

    @Test
    fun messageDeltaCarriesItsTurnId() {
        assertEquals(
            StreamEvent.MessageDelta(sessionId = "s1", text = "hi", turnId = "t"),
            Parse.event(event("message.delta", payload = """{"text":"hi","turn_id":"t"}"""))
        )
    }

    @Test
    fun messageCompleteContentFromPayloadTextThenContent() {
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = null, content = "pong", status = "complete"),
            Parse.event(event("message.complete", payload = """{"text":"pong","status":"complete"}"""))
        )
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = null, content = "pong"),
            Parse.event(event("message.complete", payload = """{"content":"pong"}"""))
        )
        // payload.text wins over payload.content
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = null, content = "t"),
            Parse.event(event("message.complete", payload = """{"text":"t","content":"c"}"""))
        )
        // messageId aliases
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = "m1", content = null),
            Parse.event(event("message.complete", payload = """{"message_id":"m1"}"""))
        )
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = "m2", content = null),
            Parse.event(event("message.complete", payload = """{"id":"m2"}"""))
        )
        assertEquals(
            StreamEvent.MessageComplete(sessionId = "s1", messageId = null, content = null),
            Parse.event(event("message.complete"))
        )
    }

    // ------------------------------------------------------------------
    // tool.start / tool.complete
    // ------------------------------------------------------------------

    @Test
    fun toolStartIdFromFirstOfToolIdToolCallIdCallId() {
        val base = event("tool.start", payload = """{"name":"terminal","args_text":"ls"}""")
        assertEquals(
            StreamEvent.ToolStart(sessionId = "s1", name = "terminal", input = "ls", toolId = null),
            Parse.event(base)
        )
        assertEquals(
            StreamEvent.ToolStart(sessionId = "s1", name = "terminal", input = "ls", toolId = "a"),
            Parse.event(event("tool.start", payload = """{"name":"terminal","args_text":"ls","tool_id":"a","tool_call_id":"b","call_id":"c"}"""))
        )
        assertEquals(
            StreamEvent.ToolStart(sessionId = "s1", name = "terminal", input = null, toolId = "b"),
            Parse.event(event("tool.start", payload = """{"name":"terminal","tool_call_id":"b","call_id":"c"}"""))
        )
        assertEquals(
            StreamEvent.ToolStart(sessionId = "s1", name = "terminal", input = null, toolId = "c"),
            Parse.event(event("tool.start", payload = """{"name":"terminal","call_id":"c"}"""))
        )
    }

    @Test
    fun toolStartInputFromArgsTextInputArgumentsArgs() {
        fun inputFor(payload: String): String? =
            (Parse.event(event("tool.start", payload = payload)) as StreamEvent.ToolStart).input
        assertEquals("1", inputFor("""{"name":"t","args_text":"1","input":"2","arguments":"3","args":"4"}"""))
        assertEquals("2", inputFor("""{"name":"t","input":"2","arguments":"3","args":"4"}"""))
        assertEquals("3", inputFor("""{"name":"t","arguments":"3","args":"4"}"""))
        assertEquals("4", inputFor("""{"name":"t","args":"4"}"""))
    }

    @Test
    fun toolCallAliasBehavesLikeToolStart() {
        // `tool_call` is an alias for `tool.start`
        assertEquals(
            Parse.event(event("tool.start", payload = """{"name":"terminal","args_text":"ls","tool_id":"a"}""")),
            Parse.event(event("tool_call", payload = """{"name":"terminal","args_text":"ls","tool_id":"a"}""")),
        )
    }

    @Test
    fun toolResultAliasBehavesLikeToolComplete() {
        // `tool_result` is an alias for `tool.complete`
        assertEquals(
            Parse.event(event("tool.complete", payload = """{"name":"terminal","output":"ok","tool_id":"a"}""")),
            Parse.event(event("tool_result", payload = """{"name":"terminal","output":"ok","tool_id":"a"}""")),
        )
    }

    @Test
    fun toolComplete() {
        assertEquals(
            StreamEvent.ToolComplete(sessionId = "s1", name = "terminal", output = "ok", toolId = "a"),
            Parse.event(event("tool.complete", payload = """{"name":"terminal","output":"ok","tool_id":"a"}"""))
        )
        assertEquals(
            StreamEvent.ToolComplete(sessionId = "s1", name = "terminal", output = "ok", toolId = null),
            Parse.event(event("tool.complete", payload = """{"name":"terminal","result":"ok"}"""))
        )
    }

    // ------------------------------------------------------------------
    // approval.request (iOS HermesClient.approvalActivity parity)
    // ------------------------------------------------------------------

    @Test
    fun approvalRequestIdFromRequestIdElsePromptId() {
        val a = Parse.event(event("approval.request", payload = """{"request_id":"r1","command":"rm -rf x"}"""))
            as StreamEvent.ApprovalRequest
        assertEquals("r1", a.approval.requestId)
        assertEquals("s1", a.approval.sessionId)
        assertEquals("rm -rf x", a.approval.command)

        val b = Parse.event(event("approval.request", payload = """{"prompt_id":"p1","command":"ls"}"""))
            as StreamEvent.ApprovalRequest
        assertEquals("p1", b.approval.requestId)
    }

    @Test
    fun approvalCommandFromCommandElseCode() {
        val a = Parse.event(event("approval.request", payload = """{"request_id":"r","command":"ls","code":"x"}"""))
            as StreamEvent.ApprovalRequest
        assertEquals("ls", a.approval.command)
        val b = Parse.event(event("approval.request", payload = """{"request_id":"r","code":"x"}"""))
            as StreamEvent.ApprovalRequest
        assertEquals("x", b.approval.command)
    }

    @Test
    fun approvalDescriptionFromDescriptionElseMessagePromptText() {
        fun desc(payload: String): String? =
            (Parse.event(event("approval.request", payload = payload)) as StreamEvent.ApprovalRequest).approval.description
        assertEquals("d", desc("""{"request_id":"r","command":"c","description":"d","message":"m","prompt":"p","text":"t"}"""))
        assertEquals("m", desc("""{"request_id":"r","command":"c","message":"m","prompt":"p","text":"t"}"""))
        assertEquals("p", desc("""{"request_id":"r","command":"c","prompt":"p","text":"t"}"""))
        assertEquals("t", desc("""{"request_id":"r","command":"c","text":"t"}"""))
        assertNull(desc("""{"request_id":"r","command":"c"}"""))
    }

    // ------------------------------------------------------------------
    // session.busy / interrupted / error / session.title / sessions.changed
    // ------------------------------------------------------------------

    @Test
    fun sessionBusyReadsPayloadBusy() {
        assertEquals(
            StreamEvent.Busy(sessionId = "s1", busy = true),
            Parse.event(event("session.busy", payload = """{"busy":true}"""))
        )
        assertEquals(
            StreamEvent.Busy(sessionId = "s1", busy = false),
            Parse.event(event("session.busy", payload = """{"busy":false}"""))
        )
        assertEquals(
            StreamEvent.Busy(sessionId = "s1", busy = false),
            Parse.event(event("session.busy"))
        )
    }

    @Test
    fun interrupted() {
        assertEquals(StreamEvent.Interrupted(sessionId = "s1"), Parse.event(event("message.interrupted")))
        assertEquals(StreamEvent.Interrupted(sessionId = "s1"), Parse.event(event("session.interrupted")))
    }

    @Test
    fun sessionInfoCarriesTheGatewaysRunningFlag() {
        // `session.info`'s payload is the whole session snapshot
        // (`server.py:_session_info`), whose `running` is the authority on
        // whether a turn is still going. iOS reads the same field
        // (`AppState+StreamEvents.swift:778-803`).
        assertEquals(
            StreamEvent.Running(sessionId = "s1", running = true),
            Parse.event(event("session.info", payload = """{"model":"m","running":true}"""))
        )
        assertEquals(
            StreamEvent.Running(sessionId = "s1", running = false),
            Parse.event(event("session.info", payload = """{"model":"m","running":false}"""))
        )
        // A snapshot without `running` says nothing about the turn.
        assertNull(Parse.event(event("session.info", payload = """{"model":"m"}""")))
    }

    @Test
    fun sessionRuntimeExtractsModelProviderAndReasoning() {
        assertEquals(
            StreamEvent.SessionRuntime("s1", "claude-opus-4", "anthropic", "high", fromUsage = false),
            Parse.sessionRuntime(event("session.info", payload = """{"model":"claude-opus-4","provider":"anthropic","reasoning_effort":"high"}""")),
        )
        assertEquals(
            StreamEvent.SessionRuntime("s1", "m", null, "none", fromUsage = false),
            Parse.sessionRuntime(event("session.info", payload = """{"model":"m","reasoning_effort":""}""")),
        )
        assertEquals(
            StreamEvent.SessionRuntime("s1", null, null, "none", fromUsage = false),
            Parse.sessionRuntime(event("session.control.update", payload = """{"reasoning_effort":"OFF"}""")),
        )
        assertEquals(
            StreamEvent.SessionRuntime("s1", "gpt-5", null, null, fromUsage = true),
            Parse.sessionRuntime(event("session.usage", payload = """{"usage":{"model":"gpt-5","reasoning":42,"context_used":100,"context_max":1000}}""")),
        )
        assertNull(Parse.sessionRuntime(event("session.info", payload = """{"running":true,"reasoning":12}""")))
        assertNull(Parse.sessionRuntime(event("message.delta", payload = """{"text":"hi"}""")))
    }

    @Test
    fun error() {
        assertEquals(
            StreamEvent.Error(sessionId = "s1", message = "boom"),
            Parse.event(event("error", payload = """{"message":"boom"}"""))
        )
    }

    @Test
    fun sessionTitle() {
        assertEquals(
            StreamEvent.TitleChanged(sessionId = "s1", title = "Hello"),
            Parse.event(event("session.title", payload = """{"session_id":"stored","title":"Hello"}"""))
        )
        assertNull(Parse.event(event("session.title", payload = """{"title":""}""")))
    }

    @Test
    fun sessionsChanged() {
        assertEquals(StreamEvent.SessionsChanged(sessionId = ""), Parse.event(event("sessions.changed", sessionId = "")))
    }
}
