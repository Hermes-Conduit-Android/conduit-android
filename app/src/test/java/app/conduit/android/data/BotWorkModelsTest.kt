package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Port of iOS `BotWorkstreamsTests.swift` model, snapshot, coordination, screen-use,
 * approval, refresh, and look tests.
 */
class BotWorkModelsTest {
    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw) as JsonObject

    private fun baseWorkJson(): String = """
        {
          "ok": true,
          "policy": "strict",
          "bot": "Furina",
          "bot_chat": "botchat",
          "counts": {"working": 1, "needs_you": 1, "ready": 0, "waiting": 1},
          "work": [
            {
              "ref": "W1", "kind": "workstream", "status": "running", "title": "Login bug",
              "session_id": "20261101_w1", "updated_at": 1800000000.0, "closed": false,
              "checklist": [
                {"step": "Read the logs", "state": "done"},
                {"step": "Time DNS", "state": "doing"}
              ],
              "step": "terminal: command: dig", "uncertain": false,
              "actions": ["send", "stop"]
            },
            {
              "ref": "W2", "kind": "workstream", "status": "interrupted", "title": "Deploy",
              "session_id": "20261101_w2", "error": "stopped by a restart during terminal: ./deploy.sh",
              "uncertain": true, "actions": ["check", "continue", "stop", "send"]
            },
            {
              "ref": "A1", "kind": "ask_out", "status": "waiting", "title": "Calendar",
              "bot": "Nahida", "actions": []
            },
            {
              "ref": "W3", "kind": "workstream", "status": "done", "title": "Disk", "closed": true,
              "session_id": "20261101_w3", "result": "12% free", "actions": ["send"]
            },
            {"ref": "", "kind": "workstream"}
          ]
        }
    """.trimIndent()

    @Test
    fun `work panel reads the bot's work and orders active needsYou first`() {
        val snapshot = BotWorkSnapshot.parse(obj(baseWorkJson()), profile = "furina")!!
        assertTrue(snapshot.isOn)
        assertEquals("Furina", snapshot.botName)
        assertEquals(BotWorkPolicy.STRICT, snapshot.policyEnum)
        assertEquals(listOf("W1", "W2", "A1", "W3"), snapshot.items.map { it.ref })
        assertEquals(listOf("W2", "W1", "A1"), snapshot.active.map { it.ref })
        assertEquals(listOf("W3"), snapshot.recent.map { it.ref })
        assertEquals(setOf("20261101_w1", "20261101_w2", "20261101_w3"), snapshot.sessionIds)

        val running = snapshot.items[0]
        assertEquals("Time DNS", running.doing)
        assertEquals(1, running.doneCount)
        assertEquals(listOf(BotWorkAction.SEND, BotWorkAction.STOP), running.actions)
        assertTrue(running.canAct(BotWorkAction.STOP))
        assertFalse(running.canAct(BotWorkAction.CHECK))

        val plan = running.checklistPlan!!
        assertEquals(2, plan.items.size)
        assertEquals(BotWorkPlanItem("work-0", "Read the logs", BotWorkPlanItem.Status.COMPLETED), plan.items[0])
        assertEquals(BotWorkPlanItem("work-1", "Time DNS", BotWorkPlanItem.Status.IN_PROGRESS), plan.items[1])

        val cutOff = snapshot.items[1]
        assertTrue(cutOff.needsYou && cutOff.isUncertain)
        assertEquals(
            listOf(BotWorkAction.CHECK, BotWorkAction.CONTINUE, BotWorkAction.STOP, BotWorkAction.SEND),
            cutOff.actions,
        )
        assertEquals(BotWorkKind.ASK_OUT, snapshot.items[2].kind)
        assertEquals("Nahida", snapshot.items[2].otherBot)
        assertEquals("W2", snapshot.item(setOf("20261101_w2"))?.ref)
        assertEquals("1 working · 1 needs you", snapshot.stripText)
    }

    @Test
    fun `closed item checklist plan renders doing steps as pending`() {
        val closed = BotWorkItem.parse(
            obj("""{"ref":"W1","kind":"workstream","status":"done","closed":true,"checklist":[{"step":"A","state":"done"},{"step":"B","state":"doing"},{"step":"","state":"todo"}]}"""),
        )!!
        val plan = closed.checklistPlan!!
        assertEquals(2, plan.items.size)
        assertEquals(BotWorkPlanItem.Status.COMPLETED, plan.items[0].status)
        assertEquals(BotWorkPlanItem.Status.PENDING, plan.items[1].status)
    }

    @Test
    fun `work panel refuses non-list answers and handles off policy`() {
        assertNull(BotWorkSnapshot.parse(obj("""{"ok":false}"""), profile = "furina"))
        assertNull(BotWorkSnapshot.parse(obj("""{"ok":true}"""), profile = "furina"))
        val off = BotWorkSnapshot.parse(obj("""{"ok":true,"policy":"off","work":[]}"""), profile = "furina")!!
        assertFalse(off.isOn)
        assertEquals("furina", off.botName)
        assertNull(off.stripText)
    }

    @Test
    fun `replacing a row moves counts immediately and ignores unknown ref`() {
        val snapshot = BotWorkSnapshot.parse(obj(baseWorkJson()), profile = "furina")!!
        val stopped = BotWorkItem.parse(
            obj("""{"ref":"W1","kind":"workstream","status":"stopped","session_id":"20261101_w1","actions":["continue","send"]}"""),
        )!!
        val after = snapshot.replacing(stopped)
        assertEquals(0, after.workingCount)
        assertEquals(1, after.needsYouCount)
        assertEquals("stopped", after.items.first().status)

        val unknown = BotWorkItem.parse(obj("""{"ref":"W9","kind":"workstream"}"""))!!
        assertEquals(snapshot, snapshot.replacing(unknown))
    }

    @Test
    fun `workstream waiting for delegate agents says so`() {
        val waiting = BotWorkItem.parse(
            obj("""{"ref":"W1","kind":"workstream","status":"running","agents":2,"checklist":[{"step":"Find the cause","state":"doing"}]}"""),
        )!!
        assertEquals(2, waiting.awaitedAgentCount)
        assertTrue(waiting.isWorking)
        assertEquals("Waiting for 2 background agents", waiting.doing)

        val working = BotWorkItem.parse(
            obj("""{"ref":"W2","kind":"workstream","status":"running","checklist":[{"step":"Find the cause","state":"doing"}]}"""),
        )!!
        assertEquals(0, working.awaitedAgentCount)
        assertEquals("Find the cause", working.doing)

        val done = BotWorkItem.parse(obj("""{"ref":"W3","kind":"workstream","status":"done","agents":1}"""))!!
        assertNull(done.doing)

        val ask = BotWorkItem.parse(obj("""{"ref":"A1","kind":"ask_out","agents":3}"""))!!
        assertEquals(0, ask.awaitedAgentCount)
    }

    @Test
    fun `workstream carries explicit model and ignores reasoning-only or ask models`() {
        val named = BotWorkItem.parse(
            obj("""{"ref":"W1","kind":"workstream","status":"running","model":{"model":"claude-opus-5-5","provider":"anthropic","reasoning_effort":"xhigh"}}"""),
        )!!
        assertEquals(
            BotWorkModelSpec(model = "claude-opus-5-5", provider = "anthropic", reasoningEffort = "xhigh"),
            named.model,
        )
        assertNull(BotWorkItem.parse(obj("""{"ref":"W2","kind":"workstream","model":null}"""))!!.model)
        assertNull(BotWorkItem.parse(obj("""{"ref":"W3","kind":"workstream"}"""))!!.model)
        assertNull(BotWorkItem.parse(obj("""{"ref":"W4","kind":"workstream","model":{"reasoning_effort":"high"}}"""))!!.model)
        assertNull(BotWorkItem.parse(obj("""{"ref":"A1","kind":"ask_out","model":{"model":"gpt-5.5"}}"""))!!.model)
    }

    @Test
    fun `BotWorkLook assigns distinct tones, icons, orb flag, and subtitle priority`() {
        fun item(status: String, extra: String = ""): BotWorkItem =
            BotWorkItem.parse(obj("""{"ref":"W1","kind":"workstream","status":"$status"$extra}"""))!!

        assertEquals(BotWorkLook.Tone.BLUE, BotWorkLook.tone(item("running")))
        assertEquals(BotWorkLook.Tone.BLUE, BotWorkLook.tone(item("starting")))
        assertEquals(BotWorkLook.Tone.GREEN, BotWorkLook.tone(item("ready")))
        assertEquals(BotWorkLook.Tone.RED, BotWorkLook.tone(item("failed")))
        assertEquals(BotWorkLook.Tone.ORANGE, BotWorkLook.tone(item("needs_you")))
        assertEquals(BotWorkLook.Tone.SECONDARY, BotWorkLook.tone(item("done")))
        assertEquals(BotWorkLook.Tone.BLUE, BotWorkLook.tone(item("waiting")))
        assertEquals(BotWorkLook.Tone.ORANGE, BotWorkLook.tone(item("interrupted")))
        assertEquals(BotWorkLook.Tone.SECONDARY, BotWorkLook.tone(item("stopped")))

        assertTrue(BotWorkLook.drawsOrb(item("running")))
        assertTrue(BotWorkLook.drawsOrb(item("starting")))
        assertFalse(BotWorkLook.drawsOrb(item("ready")))

        val resolvedUnfinished = item("interrupted", ""","closed":true,"resolved_by":"user"""")
        assertTrue(resolvedUnfinished.isResolvedUnfinished)
        assertEquals(BotWorkLook.Tone.SECONDARY, BotWorkLook.tone(resolvedUnfinished))
        assertEquals(BotWorkLook.Icon.ARCHIVE, BotWorkLook.icon(resolvedUnfinished))
        assertEquals("Resolved", BotWorkLook.subtitle(resolvedUnfinished, "Furina"))

        val resolvedByBot = item("done", ""","closed":true,"resolved_by":"bot"""")
        assertEquals("Done · resolved by Furina", BotWorkLook.subtitle(resolvedByBot, "Furina"))

        val resolvedByUser = item("done", ""","closed":true,"resolved_by":"user"""")
        assertEquals("Done · resolved by you", BotWorkLook.subtitle(resolvedByUser, "Furina"))

        val screenAsk = item("done", ""","screen_ask":"Sign in to GitHub"""")
        assertEquals(BotWorkLook.Tone.ORANGE, BotWorkLook.tone(screenAsk))
        assertEquals(BotWorkLook.Icon.DISPLAY, BotWorkLook.icon(screenAsk))
        assertEquals("Needs you on the screen · Sign in to GitHub", BotWorkLook.subtitle(screenAsk, "Furina"))

        val needsWithStep = item("needs_you", ""","step":"terminal: rm -rf"""")
        assertEquals("Needs you · terminal: rm -rf", BotWorkLook.subtitle(needsWithStep, "Furina"))

        val needsWithError = item("needs_you", ""","error":"approval timed out"""")
        assertEquals("Needs you · approval timed out", BotWorkLook.subtitle(needsWithError, "Furina"))

        val failedWithError = item("failed", ""","error":"exit code 1"""")
        assertEquals("Failed · exit code 1", BotWorkLook.subtitle(failedWithError, "Furina"))

        val doneWithError = item("done", ""","error":"ignored"""")
        assertEquals("Done", BotWorkLook.subtitle(doneWithError, "Furina"))
    }

    @Test
    fun `worktree branch, group room, and voice call flags match iOS`() {
        val branched = BotWorkItem.parse(
            obj("""{"ref":"W3","kind":"workstream","status":"done","branch":" hermes-subagent/w3 "}"""),
        )!!
        assertEquals("hermes-subagent/w3", branched.branch)
        assertEquals("", BotWorkItem.parse(obj("""{"ref":"W4","kind":"workstream"}"""))!!.branch)

        val fromRoom = BotWorkItem.parse(obj("""{"ref":"W9","kind":"workstream","room":" room-1 "}"""))!!
        assertEquals("room-1", fromRoom.room)
        assertEquals("", BotWorkItem.parse(obj("""{"ref":"A1","kind":"ask_out","room":"room-1"}"""))!!.room)

        val watchJob = BotWorkItem.parse(obj("""{"ref":"W5","kind":"workstream","from_call":"watch"}"""))!!
        assertEquals("watch", watchJob.fromCall)
        assertEquals("watch", watchJob.call)
        assertTrue(watchJob.isVoiceCallJob)

        val unknownCall = BotWorkItem.parse(obj("""{"ref":"W6","kind":"workstream","from_call":"car"}"""))!!
        assertEquals("", unknownCall.fromCall)
        assertFalse(unknownCall.isVoiceCallJob)

        val startedInCall = BotWorkItem.parse(obj("""{"ref":"W8","kind":"workstream","call":"phone"}"""))!!
        assertEquals("phone", startedInCall.startedInCall)
        assertEquals("", startedInCall.fromCall)
        assertEquals("phone", startedInCall.call)
        assertFalse(startedInCall.isVoiceCallJob)

        // Voice call jobs are excluded from sessionIds and item(forSession:)
        val snap = BotWorkSnapshot.parse(
            obj("""{"ok":true,"policy":"strict","work":[{"ref":"W1","kind":"workstream","status":"running","session_id":"s1","from_call":"phone"}]}"""),
            profile = "furina",
        )!!
        assertNull(snap.item(setOf("s1")))
        assertFalse("s1" in snap.sessionIds)
    }

    @Test
    fun `filing work moves items between pinned, active, and resolved`() {
        val snap = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict", "bot": "Furina", "resolved_count": 4,
                  "workstream_sessions": ["20261101_w1", "20261031_old"],
                  "counts": {"working": 1, "needs_you": 1, "ready": 0},
                  "work": [
                    {"ref": "W1", "kind": "workstream", "status": "running", "pinned": true, "session_id": "20261101_w1", "manage": ["unpin"]},
                    {"ref": "W2", "kind": "workstream", "status": "interrupted", "session_id": "20261101_w2", "manage": ["pin", "resolve"]},
                    {"ref": "A1", "kind": "ask_out", "status": "waiting", "bot": "Nahida"}
                  ]
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        assertEquals(listOf("W1"), snap.pinned.map { it.ref })
        assertEquals(listOf("W2", "A1"), snap.active.map { it.ref })
        assertEquals(listOf(BotWorkManageAction.UNPIN), snap.items[0].manage)
        assertTrue(snap.items[0].canManage(BotWorkManageAction.UNPIN))
        assertEquals(4, snap.resolvedCount)
        assertTrue("20261031_old" in snap.sessionIds)

        val resolved = BotWorkItem.parse(
            obj("""{"ref":"W2","kind":"workstream","status":"interrupted","closed":true,"closed_at":1800000100.0,"resolved_by":"user","manage":["reopen"]}"""),
        )!!
        val after = snap.replacing(resolved)
        assertFalse(after.items.any { it.ref == "W2" })
        assertEquals(0, after.needsYouCount)
        assertEquals(5, after.resolvedCount)
        assertEquals("user", resolved.resolvedBy)
        assertEquals(1800000100.0, resolved.closedAt)
        assertTrue(resolved.isResolvedUnfinished)
        assertEquals("Resolved", resolved.statusText)

        val reopened = BotWorkItem.parse(
            obj("""{"ref":"W2","kind":"workstream","status":"interrupted","session_id":"20261101_w2","manage":["pin","resolve"],"actions":["continue","stop","send"]}"""),
        )!!
        val back = after.reopening(reopened)
        assertEquals("W2", back.items.first().ref)
        assertEquals(1, back.needsYouCount)
        assertEquals(4, back.resolvedCount)

        // Only resolved work still shows "Work" strip
        val onlyResolved = BotWorkSnapshot.parse(
            obj("""{"ok":true,"policy":"strict","work":[],"resolved_count":2}"""),
            profile = "furina",
        )!!
        assertEquals("Work", onlyResolved.stripText)
    }

    @Test
    fun `approval card parses request and enforces approvable and non-blank command`() {
        val asked = BotWorkItem.parse(
            obj("""{"ref":"W46","kind":"workstream","status":"needs_you","actions":["send","stop"],"approval":{"request_id":"appr-2","command":"rm -f /tmp/x","description":"delete a file"}}"""),
        )!!
        assertEquals(
            BotWorkApproval("appr-2", "rm -f /tmp/x", "delete a file", approvable = true),
            asked.approval,
        )
        assertTrue(asked.approval!!.isApprovable)
        assertEquals(listOf(BotWorkAction.SEND, BotWorkAction.STOP), asked.actions)

        val requestless = BotWorkItem.parse(
            obj("""{"ref":"W47","kind":"workstream","status":"needs_you","approval":{"command":"rm x"}}"""),
        )!!
        assertNull(requestless.approval)

        val cut = BotWorkItem.parse(
            obj("""{"ref":"W48","kind":"workstream","status":"needs_you","approval":{"request_id":"appr-3","command":"x…","approvable":false}}"""),
        )!!
        assertFalse(cut.approval!!.isApprovable)

        val empty = BotWorkItem.parse(
            obj("""{"ref":"W49","kind":"workstream","status":"needs_you","approval":{"request_id":"appr-4","command":" \n","approvable":true}}"""),
        )!!
        assertFalse(empty.approval!!.isApprovable)
    }

    @Test
    fun `background processes count shows strip even with no work items`() {
        val before = BotWorkSnapshot.parse(obj(baseWorkJson()), profile = "furina")!!
        assertEquals(0, before.backgroundCount)
        assertEquals(listOf(0, 0, 0, 0), before.items.map { it.processCount })

        val withProcs = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict",
                  "counts": {"working": 1, "needs_you": 0, "ready": 0, "background": 3},
                  "work": [
                    {"ref": "W1", "kind": "workstream", "status": "running", "processes": 1},
                    {"ref": "A1", "kind": "ask_out", "status": "waiting", "processes": 4},
                    {"ref": "W3", "kind": "workstream", "status": "done", "closed": true, "processes": 2}
                  ]
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        assertEquals(3, withProcs.backgroundCount)
        assertEquals(listOf(1, 0, 2), withProcs.items.map { it.processCount })

        val procsAlone = BotWorkSnapshot.parse(
            obj("""{"ok":true,"policy":"strict","counts":{"background":1},"work":[],"resolved_count":0}"""),
            profile = "furina",
        )!!
        assertEquals("Work", procsAlone.stripText)

        val none = BotWorkSnapshot.parse(
            obj("""{"ok":true,"policy":"strict","counts":{"background":0},"work":[],"resolved_count":0}"""),
            profile = "furina",
        )!!
        assertNull(none.stripText)
    }

    @Test
    fun `coordination questions with choices, answersInWords, and dismiss match iOS`() {
        val snap = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict",
                  "counts": {"working": 1, "needs_you": 1, "ready": 0, "questions": 2},
                  "coordination": {
                    "mode": "auto",
                    "items": [
                      {
                        "id": "P4", "kind": "proposal", "ref": "", "title": "", "at": 1800000400.0,
                        "text": "Roll back the deploy?", "status": "open", "answer": "", "why": [],
                        "actions": ["answer"], "choices": ["Roll back", "Keep diagnosing", "Roll back"],
                        "recommended": "Roll back", "going_ahead": true, "chat": "c1"
                      },
                      {
                        "id": "P5", "kind": "proposal", "ref": "", "title": "", "at": 1800000500.0,
                        "text": "What should the note say?", "status": "open", "answer": "", "why": [],
                        "actions": ["answer", "dismiss"], "choices": [], "chat": "c2"
                      }
                    ]
                  },
                  "work": []
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        assertEquals(2, snap.questionCount)
        assertEquals(1, snap.rawNeedsYouCount)
        assertEquals(3, snap.needsYouCount)

        val p4 = snap.coordination!!.items.first { it.id == "P4" }
        assertEquals(listOf("Roll back", "Keep diagnosing"), p4.choices)
        assertTrue(p4.canAnswer)
        assertFalse(p4.canDismiss)
        assertEquals("c1", p4.chat)
        assertEquals("Going ahead with “Roll back” unless you pick another", p4.stateText)

        val p5 = snap.coordination.items.first { it.id == "P5" }
        assertTrue(p5.answersInWords)
        assertFalse(p5.canAnswer)
        assertTrue(p5.canDismiss)
        assertEquals(listOf("P4", "P5"), snap.coordination.openQuestions.map { it.id })

        val answered = snap.answering("P4", BotQuestionAnswer.Choice("Keep diagnosing"))
        val keptP4 = answered.coordination!!.items.first { it.id == "P4" }
        assertEquals("answered", keptP4.status)
        assertEquals("You picked “Keep diagnosing”", keptP4.stateText)
        assertEquals(1, answered.questionCount)
        assertEquals(2, answered.needsYouCount)
        assertEquals(1, answered.rawNeedsYouCount)

        val dismissed = answered.answering("P5", BotQuestionAnswer.Dismiss)
        val keptP5 = dismissed.coordination!!.items.first { it.id == "P5" }
        assertEquals("dismissed", keptP5.status)
        assertEquals("You dismissed it", keptP5.stateText)
        assertFalse(keptP5.canDismiss)
        assertEquals(0, dismissed.questionCount)
        assertEquals(1, dismissed.needsYouCount)
        assertTrue(dismissed.coordination.openQuestions.isEmpty())
        // Dismissing twice is a no-op
        assertEquals(dismissed, dismissed.answering("P5", BotQuestionAnswer.Dismiss))

        assertEquals("answer", BotQuestionAnswer.Choice("Keep diagnosing").action)
        assertEquals("Keep diagnosing", BotQuestionAnswer.Choice("Keep diagnosing").body.workStr("choice"))
        assertEquals("approve", BotQuestionAnswer.Approve.action)
        assertEquals("decline", BotQuestionAnswer.Decline.action)
        assertEquals("dismiss", BotQuestionAnswer.Dismiss.action)
        assertTrue(BotQuestionAnswer.Decline.body.isEmpty())
        assertTrue(BotQuestionAnswer.Dismiss.body.isEmpty())
    }

    @Test
    fun `coordination open questions sort oldest-first and approve or decline updates counts`() {
        val snap = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict",
                  "counts": {"working": 1, "needs_you": 1, "questions": 2},
                  "coordination": {
                    "mode": "ask",
                    "items": [
                      {"id": "P3", "kind": "proposal", "ref": "W1", "refs": ["W1"], "at": 1800000300.0, "text": "Stop W1", "status": "open", "actions": ["approve", "decline"]},
                      {"id": "P2", "kind": "proposal", "ref": "W2", "at": 1800000200.0, "text": "Move W2", "status": "open", "actions": ["approve", "decline"]},
                      {"id": "P1", "kind": "proposal", "ref": "W2", "at": 1800000100.0, "text": "Pause W2", "status": "declined", "actions": []},
                      {"id": "E5", "kind": "flag", "ref": "W1", "at": 1800000050.0, "text": "v1 gone", "with": ["W2"], "woke": false, "actions": ["approve", "decline"]}
                    ]
                  },
                  "work": []
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        assertEquals(listOf("P2", "P3"), snap.openQuestions.map { it.id })
        val afterApprove = snap.answering("P2", approved = true)
        assertEquals(1, afterApprove.questionCount)
        assertEquals(2, afterApprove.needsYouCount)
        assertEquals(listOf("P3"), afterApprove.openQuestions.map { it.id })
        assertEquals("You approved", afterApprove.coordination!!.items.first { it.id == "P2" }.stateText)
        assertEquals(afterApprove, afterApprove.answering("P2", approved = false))
        assertEquals("You declined", afterApprove.answering("P3", approved = false).coordination!!.items.first { it.id == "P3" }.stateText)
    }

    @Test
    fun `coordination ledger parses why entries, headlines, stateText, and captions`() {
        val snap = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict", "work": [],
                  "coordination": {
                    "mode": "ask",
                    "items": [
                      {"id": "P1", "kind": "proposal", "ref": "W2", "at": 1800000300.0, "text": "Move W2", "status": "approved", "answer": "yes, go", "why": []},
                      {
                        "id": "E7", "kind": "sent", "ref": "W2", "at": 1800000200.0, "text": "v1 is gone", "state": "delivered",
                        "why": [
                          {"ref": "W1", "title": "Login bug", "kind": "found", "text": "v1 returns 410", "at": 1800000000.0},
                          {"ref": "W2", "title": "Deploy", "kind": "user", "text": "Keep v1", "at": 1800000050.0},
                          {"ref": "W1", "kind": "found", "text": "", "at": 1800000060.0}
                        ]
                      },
                      {
                        "id": "E5", "kind": "flag", "ref": "W1", "at": 1800000100.0, "text": "v1 gone", "with": ["W2"], "woke": false,
                        "why": [
                          {"ref": "W1", "kind": "found", "text": "v1 returns 410", "at": 1800000000.0},
                          {"ref": "W2", "kind": "ended", "text": "Deployed on v1", "at": 1800000090.0}
                        ]
                      },
                      {"id": "P2", "kind": "proposal", "ref": "W1", "refs": ["W1", "W3", "W1"], "at": 1800000050.0, "text": "Drop v1", "status": "open", "why": []},
                      {"id": "E9", "kind": "later", "at": 1800000400.0},
                      {"kind": "sent", "at": 1800000400.0}
                    ]
                  }
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        val list = snap.coordination!!
        assertEquals("ask", list.mode)
        assertEquals(listOf("P1", "E7", "E5", "P2"), list.items.map { it.id })

        val proposal = list.items[0]
        val sent = list.items[1]
        val flag = list.items[2]
        val multi = list.items[3]

        assertEquals("Asked you about W2", proposal.headline)
        assertEquals(listOf("W2"), proposal.refs)
        assertEquals("You approved", proposal.stateText)
        assertEquals("yes, go", proposal.answer)
        assertNull(proposal.whyCaption("Furina"))

        assertEquals("Asked you about W1, W3", multi.headline)
        assertEquals("No answer yet", multi.stateText)

        assertEquals("Sent to W2", sent.headline)
        assertEquals("In its chat", sent.stateText)
        assertEquals(listOf("W1 found", "You told W2"), sent.why.map { it.saidBy })
        assertEquals("What was on Furina’s board in the half hour before.", sent.whyCaption("Furina"))

        assertEquals("W1 may affect W2", flag.headline)
        assertEquals("Kept on the board", flag.stateText)
        assertEquals(listOf("W1 found", "W2 reported"), flag.why.map { it.saidBy })
        assertEquals("What a helper model read while the work ran.", flag.whyCaption("Furina"))
    }

    @Test
    fun `BotScreenUse keeps controlling separate from last and names open chat`() {
        val use = BotScreenUse.parse(
            obj(
                """
                {
                  "controlling": null,
                  "last": {"session_id": "w1", "kind": "workstream", "ref": "W1", "title": "Login bug", "at": 1800000000.0},
                  "waiting": [{"session_id": "w2", "ref": "W2"}, {"session_id": "chat"}]
                }
                """.trimIndent(),
            ),
        )!!
        assertNull(use.controlling)
        assertEquals("W1", use.last?.ref)
        assertEquals(1800000000.0, use.last?.at)
        assertEquals(listOf("W2"), use.waiting)
        assertEquals("W1", BotScreenUse.name(use.last!!))
        assertNull(BotScreenUse.parse(null))

        val controllingUse = BotScreenUse.parse(
            obj("""{"controlling":{"session_id":"s1","kind":"chat","title":"Trip plans"},"last":{"session_id":"w1","kind":"workstream","ref":"W1"}}"""),
        )!!
        val controlling = controllingUse.controlling!!
        assertTrue(controlling.isChat(setOf("s1", "durable-1")))
        assertFalse(controlling.isChat(emptySet()))
        assertEquals("Trip plans", BotScreenUse.name(controlling))
        assertEquals("this chat", BotScreenUse.name(controlling, openChat = setOf("s1")))
        assertEquals("W1", BotScreenUse.name(controllingUse.last!!, openChat = setOf("s1")))
        assertEquals("This chat is using the screen", BotScreenUse.controllingLine(controlling, openChat = setOf("s1")))
        assertEquals("Trip plans is using the screen", BotScreenUse.controllingLine(controlling))

        assertEquals("furina", BotScreenUse.menuProfile(false, "furina", null, false, "s1", null, "work"))
        assertEquals("furina", BotScreenUse.menuProfile(false, null, "furina", false, "s1", null, "work"))
        assertEquals("furina", BotScreenUse.menuProfile(false, null, null, false, "s1", "furina", "work"))
        assertEquals("work", BotScreenUse.menuProfile(false, null, null, false, "s1", "", "work"))
        assertNull(BotScreenUse.menuProfile(true, "furina", null, false, "s1", null, "work"))
        assertNull(BotScreenUse.menuProfile(false, null, null, true, "s1", null, "work"))
        assertNull(BotScreenUse.menuProfile(false, null, null, false, "", null, "work"))
    }

    @Test
    fun `screen ask keeps done row active and needsYou and clears when replaced`() {
        val snap = BotWorkSnapshot.parse(
            obj(
                """
                {
                  "ok": true, "policy": "strict", "bot": "Furina",
                  "counts": {"working": 0, "needs_you": 1, "ready": 0},
                  "screen": {"controlling": {"session_id": "w2", "kind": "workstream", "ref": "W2", "since": 1800000000.0}},
                  "work": [
                    {"ref": "W1", "kind": "workstream", "status": "ready", "title": "Sign in", "session_id": "w1",
                     "screen": "", "screen_used_at": 1800000000.0, "screen_ask": "Sign in to GitHub", "actions": ["send"]},
                    {"ref": "W2", "kind": "workstream", "status": "running", "title": "Book", "session_id": "w2",
                     "screen": "controlling", "screen_used_at": 1800000100.0, "actions": ["send", "stop"]}
                  ]
                }
                """.trimIndent(),
            ),
            profile = "furina",
        )!!
        assertEquals("W2", snap.screen?.controlling?.ref)
        val asking = snap.items[0]
        assertEquals("Sign in to GitHub", asking.screenAsk)
        assertTrue(asking.needsYou)
        assertNotNull(asking.screenUsedAt)
        assertEquals("controlling", snap.items[1].screen)
        assertFalse(snap.items[1].needsYou)

        val moved = snap.replacing(asking.copy(status = "running", screenAsk = ""))
        assertEquals(0, moved.needsYouCount)
        assertEquals(1, moved.workingCount)

        val doneAsking = asking.copy(status = "done")
        assertTrue(doneAsking.isActive)
        assertTrue(doneAsking.needsYou)
    }

    @Test
    fun `BotWorkRefresh polls fast when working or starting and idle otherwise`() {
        assertEquals(5_000L, BotWorkRefresh.BUSY_MS)
        assertEquals(20_000L, BotWorkRefresh.IDLE_MS)
        assertFalse(BotWorkRefresh.shouldPollFast(null))
        assertEquals(20_000L, BotWorkRefresh.intervalMs(null))
        assertTrue(BotWorkRefresh.shouldPollFast(BotWorkSnapshot(policy = "strict", workingCount = 1)))
        assertTrue(
            BotWorkRefresh.shouldPollFast(
                BotWorkSnapshot(
                    policy = "strict",
                    workingCount = 0,
                    items = listOf(BotWorkItem(ref = "W1", kind = BotWorkKind.WORKSTREAM, status = "starting")),
                ),
            ),
        )
        assertFalse(BotWorkRefresh.shouldPollFast(BotWorkSnapshot(policy = "strict", workingCount = 0, readyCount = 2)))
    }

    @Test
    fun `BotWorkLook relativeTime formats seconds and milliseconds`() {
        val now = 1_800_000_000.0
        assertEquals("now", BotWorkLook.relativeTime(now - 20.0, now))
        assertEquals("14m", BotWorkLook.relativeTime(now - 14 * 60.0, now))
        assertEquals("3h", BotWorkLook.relativeTime(now - 3 * 3600.0, now))
        assertEquals("2d", BotWorkLook.relativeTime(now - 2 * 86_400.0, now))
        assertEquals(
            BotWorkLook.relativeTime(1_799_999_400.0, now),
            BotWorkLook.relativeTime(1_799_999_400_000.0, now),
        )
        assertEquals("", BotWorkLook.relativeTime(0.0, now))
    }

    @Test
    fun `BotWorkResolvedList nextBefore returns oldest closedAt`() {
        val w1 = BotWorkItem(ref = "W1", closedAt = 200.0, isClosed = true)
        val w2 = BotWorkItem(ref = "W2", closedAt = 100.0, isClosed = true)
        val w3 = BotWorkItem(ref = "W3", closedAt = null, isClosed = true)
        assertEquals(100.0, BotWorkResolvedList(items = listOf(w1, w2, w3)).nextBefore)
        assertNull(BotWorkResolvedList(items = listOf(w3)).nextBefore)
    }
}
