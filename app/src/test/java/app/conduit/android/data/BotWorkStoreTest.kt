package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Port of iOS `BotWorkstreamsTests.swift` `BotWorkStore` + `AppState+BotWorkstreams` tests.
 */
class BotWorkStoreTest {
    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw) as JsonObject

    private fun sampleResponseJson(statusW1: String = "running", workingCount: Int = 1): String = """
        {
          "ok": true, "policy": "strict", "bot": "Furina",
          "counts": {"working": $workingCount, "needs_you": 1, "ready": 0, "questions": 1},
          "resolved_count": 2,
          "workstream_sessions": ["20261101_w1", "20261031_old"],
          "coordination": {
            "mode": "ask",
            "items": [
              {"id": "P1", "kind": "proposal", "ref": "W1", "at": 1800000100.0, "text": "Stop W1?", "status": "open", "actions": ["approve", "decline", "dismiss"]}
            ]
          },
          "work": [
            {"ref": "W1", "kind": "workstream", "status": "$statusW1", "title": "Login bug", "session_id": "20261101_w1", "actions": ["send", "stop"], "manage": ["pin", "resolve"]},
            {"ref": "W2", "kind": "workstream", "status": "interrupted", "title": "Deploy", "session_id": "20261101_w2", "actions": ["continue"], "manage": ["resolve"]},
            {"ref": "W5", "kind": "workstream", "status": "running", "title": "Call job", "session_id": "voice_job_1", "from_call": "phone"}
          ]
        }
    """.trimIndent()

    private class MemoryCache : BotWorkCache {
        val map = mutableMapOf<String, String>()
        override fun read(profile: String): String? = map[profile]
        override fun write(profile: String, rawJson: String) { map[profile] = rawJson }
        override fun clear() { map.clear() }
    }

    @Test
    fun `store finds open and resolved workstreams, excludes voice jobs, and notifies on session set change`() {
        var changes = 0
        val store = BotWorkStore(onWorkstreamsChanged = { changes += 1 })
        val snap = BotWorkSnapshot.parse(obj(sampleResponseJson()), profile = "furina")!!

        store.setSnapshot(snap)
        assertEquals(1, changes)
        assertEquals("W1", store.itemForSession(setOf("rt-1", "20261101_w1"))?.second?.ref)
        assertEquals("furina", store.itemForSession("20261101_w1")?.first)
        assertNull(store.itemForSession("voice_job_1"))
        assertFalse(store.isWorkstreamSession("voice_job_1"))
        assertTrue(store.isWorkstreamSession("20261031_old"))
        assertEquals("furina", store.workstreamProfile(setOf("20261031_old")))
        assertNull(store.itemForSession("other"))

        // Refusal does not change workstreamSessionIds
        store.setRefusal("No.", profile = "furina")
        assertEquals(1, changes)

        // Resolved list lookup
        val resolved = BotWorkItem.parse(
            obj("""{"ref":"W9","kind":"workstream","status":"done","closed":true,"closed_at":1800000000.0,"session_id":"s_resolved"}"""),
        )!!
        store.fileResolved(resolved, profile = "furina")
        assertEquals("W9", store.itemForSession("s_resolved")?.second?.ref)
        assertEquals(true, store.resolvedList("furina")?.hasMore)

        // Reopen leaves resolved list
        store.fileResolved(resolved.copy(isClosed = false), profile = "furina")
        assertEquals(emptyList<BotWorkItem>(), store.resolvedList("furina")?.items)

        store.switchDashboard()
        assertEquals(2, changes)
        assertTrue(store.allWorkstreamSessionIds().isEmpty())
    }

    @Test
    fun `store isolates per-profile acting keys, per-ref refusals, and ReadMark fencing`() {
        val store = BotWorkStore()
        assertTrue(store.beginActing("W1", profile = "furina"))
        assertFalse(store.beginActing("W1", profile = "furina"))
        assertTrue(store.beginActing("W1", profile = "nahida"))
        assertTrue(store.isActing("W1", profile = "furina"))
        assertEquals("furina\u001FW1", BotWorkStore.actingKey("furina", "W1"))
        store.endActing("W1", profile = "furina")
        assertFalse(store.isActing("W1", profile = "furina"))
        assertTrue(store.isActing("W1", profile = "nahida"))

        store.setRefusal("W1 can't continue.", profile = "furina", ref = "W1")
        assertEquals("W1 can't continue.", store.refusal("furina"))
        assertEquals("W1 can't continue.", store.refusal("furina", ref = "W1"))
        assertNull(store.refusal("furina", ref = "W2"))
        assertNull(store.refusal("nahida"))

        val mark = store.mark("furina")
        store.noteAction("nahida")
        assertTrue(store.isCurrent(mark, profile = "furina"))
        store.noteAction("furina")
        assertFalse(store.isCurrent(mark, profile = "furina"))

        val beforeSwitch = store.mark("nahida")
        store.switchDashboard()
        assertFalse(store.isCurrent(beforeSwitch, profile = "nahida"))
        assertNull(store.refusal("furina"))
    }

    @Test
    fun `couldNotRead lifecycle clears on retryReading, setSnapshot, and switchDashboard`() {
        val store = BotWorkStore()
        assertFalse(store.couldNotRead("furina"))
        store.noteUnread("furina")
        assertTrue(store.couldNotRead("furina"))
        store.retryReading("furina")
        assertFalse(store.couldNotRead("furina"))

        store.noteUnread("furina")
        store.setSnapshot(BotWorkSnapshot.parse(obj(sampleResponseJson()), profile = "furina")!!)
        assertFalse(store.couldNotRead("furina"))
        // Later failure keeps existing snapshot instead of setting couldNotRead
        store.noteUnread("furina")
        assertFalse(store.couldNotRead("furina"))

        store.switchDashboard()
        store.noteUnread("furina")
        assertTrue(store.couldNotRead("furina"))
        store.switchDashboard()
        assertFalse(store.couldNotRead("furina"))
    }

    @Test
    fun `hydrateFromCache marks snapshot isKept and refresh replaces with live data`() = runTest {
        val cache = MemoryCache()
        cache.write("furina", sampleResponseJson(statusW1 = "running", workingCount = 1))
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ -> obj(sampleResponseJson(statusW1 = "done", workingCount = 0)) },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api, cache = cache)

        val kept = store.hydrateFromCache("furina")!!
        assertTrue(kept.isKept)
        assertEquals("running", kept.items.first().status)

        store.refresh("furina")
        val live = store.snapshot("furina")!!
        assertFalse(live.isKept)
        assertEquals("done", live.items.first().status)
        assertTrue(cache.read("furina")!!.contains("\"done\""))
    }

    @Test
    fun `concurrent refresh afterAction triggers exactly one reread and fences stale reads`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var callCount = 0
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                callCount += 1
                if (callCount == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    obj(sampleResponseJson(statusW1 = "running", workingCount = 1))
                } else {
                    obj(sampleResponseJson(statusW1 = "stopped", workingCount = 0))
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)

        val job1 = launch { store.refresh("furina") }
        firstStarted.await()
        assertTrue(store.isReading("furina"))

        // Action lands while first read is in flight: mark becomes stale and reread is scheduled
        store.noteAction("furina")
        store.refresh("furina", afterAction = true)
        releaseFirst.complete(Unit)
        job1.join()

        assertEquals(2, callCount)
        assertFalse(store.isReading("furina"))
        assertEquals("stopped", store.snapshot("furina")?.items?.first()?.status)
        assertEquals(0, store.snapshot("furina")?.workingCount)
    }

    @Test
    fun `act optimistically updates snapshot, files resolved, handles refusals and timeouts`() = runTest {
        var nextBehavior: () -> JsonObject = {
            obj("""{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"stopped","session_id":"20261101_w1","actions":["continue"]}}""")
        }
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ -> nextBehavior() },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)
        store.setSnapshot(BotWorkSnapshot.parse(obj(sampleResponseJson()), profile = "furina")!!)

        // 1. Stop updates snapshot immediately
        val stopOutcome = store.act("furina", "W1", BotWorkAction.STOP)
        assertEquals(WorkstreamActOutcome.DONE, stopOutcome)
        assertEquals("stopped", store.snapshot("furina")?.items?.first { it.ref == "W1" }?.status)
        assertEquals(0, store.snapshot("furina")?.workingCount)
        assertFalse(store.isActing("W1", profile = "furina"))

        // 2. Resolve removes from open list and files into resolved list
        nextBehavior = {
            obj("""{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"stopped","closed":true,"closed_at":1800000500.0,"resolved_by":"user","session_id":"20261101_w1"}}""")
        }
        assertEquals(WorkstreamActOutcome.DONE, store.act("furina", "W1", BotWorkManageAction.RESOLVE))
        assertFalse(store.snapshot("furina")!!.items.any { it.ref == "W1" })
        assertEquals(3, store.snapshot("furina")!!.resolvedCount)
        assertEquals(listOf("W1"), store.resolvedList("furina")!!.items.map { it.ref })

        // 3. Reopen puts it back at top and removes from resolved list
        nextBehavior = {
            obj("""{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"stopped","closed":false,"session_id":"20261101_w1"}}""")
        }
        assertEquals(WorkstreamActOutcome.DONE, store.act("furina", "W1", BotWorkManageAction.REOPEN))
        assertEquals("W1", store.snapshot("furina")!!.items.first().ref)
        assertEquals(2, store.snapshot("furina")!!.resolvedCount)
        assertTrue(store.resolvedList("furina")!!.items.isEmpty())

        // 4. HTTP 409 refusal sets per-ref refusal text
        nextBehavior = { throw DashboardHttpException(409, "W1 is busy") }
        assertEquals(WorkstreamActOutcome.REFUSED, store.act("furina", "W1", BotWorkAction.CONTINUE))
        assertEquals("W1 is busy", store.refusal("furina", ref = "W1"))
        assertNull(store.refusal("furina", ref = "W2"))

        // 5. HTTP 504 returns UNKNOWN with "No answer..." message
        nextBehavior = { throw DashboardHttpException(504, "Gateway Timeout") }
        assertEquals(WorkstreamActOutcome.UNKNOWN, store.act("furina", "W1", BotWorkAction.SEND, text = "hi"))
        assertEquals(
            "No answer from this bot's work. Its chat shows whether it went in.",
            store.refusal("furina", ref = "W1"),
        )
    }

    @Test
    fun `mid-flight switchDashboard suppresses stale refusal on act`() = runTest {
        val started = CompletableDeferred<Unit>()
        val failNow = CompletableDeferred<Unit>()
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                started.complete(Unit)
                failNow.await()
                throw DashboardHttpException(409, "old dashboard error")
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)
        var outcome: WorkstreamActOutcome? = null
        val job = launch {
            outcome = store.act("furina", "W1", BotWorkAction.STOP)
        }
        started.await()
        store.switchDashboard()
        failNow.complete(Unit)
        job.join()

        assertEquals(WorkstreamActOutcome.REFUSED, outcome)
        assertNull(store.refusal("furina"))
    }

    @Test
    fun `answerQuestion updates coordination optimistically and surfaces refusal on failure`() = runTest {
        var shouldFail = false
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                if (shouldFail) throw IOException("down")
                obj("""{"ok":true}""")
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)
        store.setSnapshot(BotWorkSnapshot.parse(obj(sampleResponseJson()), profile = "furina")!!)
        assertEquals(2, store.snapshot("furina")!!.needsYouCount)
        assertEquals(1, store.snapshot("furina")!!.questionCount)

        assertTrue(store.answerQuestion("furina", "P1", BotQuestionAnswer.Approve))
        assertEquals(1, store.snapshot("furina")!!.needsYouCount)
        assertEquals(0, store.snapshot("furina")!!.questionCount)
        assertTrue(store.snapshot("furina")!!.openQuestions.isEmpty())

        shouldFail = true
        assertFalse(store.answerQuestion("furina", "P2", BotQuestionAnswer.Decline))
        assertEquals(
            "Couldn't reach this bot's work. Try again in a moment.",
            store.refusal("furina", ref = "P2"),
        )
    }

    @Test
    fun `loadResolved paginates, dedupes by ref, restarts on mid-load action, and handles errors`() = runTest {
        val seenQueries = mutableListOf<List<Pair<String, String>>>()
        var pageNum = 0
        val api = BotWorkApi(
            transport = { _, _, _, query, _, _ ->
                seenQueries += query
                pageNum += 1
                when (pageNum) {
                    1 -> obj(
                        """{"ok":true,"more":true,"work":[
                            {"ref":"W10","kind":"workstream","status":"done","closed":true,"closed_at":200.0},
                            {"ref":"W9","kind":"workstream","status":"done","closed":true,"closed_at":150.0}
                        ]}""",
                    )
                    2 -> obj(
                        """{"ok":true,"more":false,"work":[
                            {"ref":"W9","kind":"workstream","status":"done","closed":true,"closed_at":150.0},
                            {"ref":"W8","kind":"workstream","status":"done","closed":true,"closed_at":100.0}
                        ]}""",
                    )
                    else -> throw IOException("network error")
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)

        store.loadResolved("furina", more = false)
        assertEquals(listOf("W10", "W9"), store.resolvedList("furina")!!.items.map { it.ref })
        assertTrue(store.resolvedList("furina")!!.hasMore)
        assertFalse(store.resolvedList("furina")!!.isLoading)
        assertEquals(150.0, store.resolvedList("furina")!!.nextBefore)

        store.loadResolved("furina", more = true)
        assertEquals(listOf("W10", "W9", "W8"), store.resolvedList("furina")!!.items.map { it.ref })
        assertFalse(store.resolvedList("furina")!!.hasMore)
        assertTrue(seenQueries[1].contains("before" to "150"))

        // Failure sets failed=true and clears isLoading for retryability
        store.loadResolved("furina", more = false)
        assertTrue(store.resolvedList("furina")!!.failed)
        assertFalse(store.resolvedList("furina")!!.isLoading)
    }

    @Test
    fun `loadResolved restarts from top when an action lands mid-load`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                calls += 1
                if (calls == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    obj("""{"ok":true,"more":false,"work":[{"ref":"W_STALE","kind":"workstream","status":"done","closed":true,"closed_at":50.0}]}""")
                } else {
                    obj("""{"ok":true,"more":false,"work":[{"ref":"W_FRESH","kind":"workstream","status":"done","closed":true,"closed_at":90.0}]}""")
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)
        val job = launch { store.loadResolved("furina", more = false) }
        firstStarted.await()
        store.noteAction("furina")
        releaseFirst.complete(Unit)
        job.join()

        assertEquals(2, calls)
        assertEquals(listOf("W_FRESH"), store.resolvedList("furina")!!.items.map { it.ref })
        assertFalse(store.resolvedList("furina")!!.isLoading)
    }

    @Test
    fun `loadResolved marks failed when offline`() = runTest {
        val store = BotWorkStore(isConnected = { false })
        store.loadResolved("furina")
        val list = store.resolvedList("furina")
        assertNotNull(list)
        assertTrue(list!!.failed)
        assertFalse(list.isLoading)
    }

    @Test
    fun `cross-epoch finally in refresh does not clear new dashboard reading lock`() = runTest {
        val epoch0Started = CompletableDeferred<Unit>()
        val releaseEpoch0 = CompletableDeferred<Unit>()
        val epoch1Started = CompletableDeferred<Unit>()
        val releaseEpoch1 = CompletableDeferred<Unit>()
        var call = 0
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                call += 1
                if (call == 1) {
                    epoch0Started.complete(Unit)
                    releaseEpoch0.await()
                    obj(sampleResponseJson(statusW1 = "stopped", workingCount = 0))
                } else {
                    epoch1Started.complete(Unit)
                    releaseEpoch1.await()
                    obj(sampleResponseJson(statusW1 = "running", workingCount = 1))
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)

        val job0 = launch { store.refresh("default") }
        epoch0Started.await()
        assertTrue(store.isReading("default"))

        // Switch dashboard while epoch 0 refresh is in flight, then start epoch 1 refresh for the same profile.
        store.switchDashboard()
        assertFalse(store.isReading("default"))
        val job1 = launch { store.refresh("default") }
        epoch1Started.await()
        assertTrue(store.isReading("default"))

        // Epoch 0 finishes and runs its finally block: epoch 1's reading lock MUST stay intact.
        releaseEpoch0.complete(Unit)
        job0.join()
        assertTrue(store.isReading("default"))

        releaseEpoch1.complete(Unit)
        job1.join()
        assertFalse(store.isReading("default"))
        assertEquals("running", store.snapshot("default")?.items?.first()?.status)
    }

    @Test
    fun `cross-epoch finally in act and answerQuestion does not clear new dashboard acting lock`() = runTest {
        val act0Started = CompletableDeferred<Unit>()
        val releaseAct0 = CompletableDeferred<Unit>()
        val act1Started = CompletableDeferred<Unit>()
        val releaseAct1 = CompletableDeferred<Unit>()
        var actCall = 0
        val api = BotWorkApi(
            transport = { _, path, _, _, _, _ ->
                actCall += 1
                if (actCall % 2 == 1) {
                    act0Started.complete(Unit)
                    releaseAct0.await()
                } else {
                    act1Started.complete(Unit)
                    releaseAct1.await()
                }
                if (path.contains("coordination")) {
                    obj("""{"ok":true}""")
                } else {
                    obj("""{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"stopped","session_id":"20261101_w1"}}""")
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)

        val job0 = launch { store.act("default", "W1", BotWorkAction.STOP) }
        act0Started.await()
        assertTrue(store.isActing("W1", "default"))

        store.switchDashboard()
        val job1 = launch { store.act("default", "W1", BotWorkAction.STOP) }
        act1Started.await()
        assertTrue(store.isActing("W1", "default"))

        // Old dashboard's act finishes -> must NOT clear new dashboard's acting lock.
        releaseAct0.complete(Unit)
        job0.join()
        assertTrue(store.isActing("W1", "default"))

        releaseAct1.complete(Unit)
        job1.join()
        assertFalse(store.isActing("W1", "default"))
    }

    @Test
    fun `cross-epoch finally in answerQuestion preserves new dashboard acting lock`() = runTest {
        val q0Started = CompletableDeferred<Unit>()
        val releaseQ0 = CompletableDeferred<Unit>()
        val q1Started = CompletableDeferred<Unit>()
        val releaseQ1 = CompletableDeferred<Unit>()
        var qCall = 0
        val api = BotWorkApi(
            transport = { _, _, _, _, _, _ ->
                qCall += 1
                if (qCall == 1) {
                    q0Started.complete(Unit)
                    releaseQ0.await()
                } else {
                    q1Started.complete(Unit)
                    releaseQ1.await()
                }
                obj("""{"ok":true}""")
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(api = api)

        val job0 = launch { store.answerQuestion("default", "P1", BotQuestionAnswer.Approve) }
        q0Started.await()
        assertTrue(store.isActing("P1", "default"))

        store.switchDashboard()
        val job1 = launch { store.answerQuestion("default", "P1", BotQuestionAnswer.Approve) }
        q1Started.await()
        assertTrue(store.isActing("P1", "default"))

        releaseQ0.complete(Unit)
        job0.join()
        assertTrue(store.isActing("P1", "default"))

        releaseQ1.complete(Unit)
        job1.join()
        assertFalse(store.isActing("P1", "default"))
    }

    @Test
    fun `refresh dispatches cache read and write onto injected ioDispatcher`() = runTest {
        val ioThreadName = "bot-work-test-io"
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, ioThreadName) }
        val ioDispatcher = executor.asCoroutineDispatcher()
        try {
            val readThreads = mutableListOf<String>()
            val writeThreads = mutableListOf<String>()
            val cache = object : BotWorkCache {
                var stored: String? = sampleResponseJson(statusW1 = "running", workingCount = 1)
                override fun read(profile: String): String? {
                    readThreads += Thread.currentThread().name
                    return stored
                }
                override fun write(profile: String, rawJson: String) {
                    writeThreads += Thread.currentThread().name
                    stored = rawJson
                }
            }
            val api = BotWorkApi(
                transport = { _, _, _, _, _, _ -> obj(sampleResponseJson(statusW1 = "done", workingCount = 0)) },
                usesConduitProfileParam = true,
            )
            val store = BotWorkStore(api = api, cache = cache, ioDispatcher = ioDispatcher)
            store.refresh("furina")

            assertEquals(listOf(ioThreadName), readThreads)
            assertEquals(listOf(ioThreadName), writeThreads)
            assertEquals("done", store.snapshot("furina")?.items?.first()?.status)
        } finally {
            ioDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `acting on a workstream and answering a question fire notification settlement callbacks`() = runTest {
        val acted = mutableListOf<Triple<String, String, String?>>()
        val answered = mutableListOf<Pair<String, String>>()
        val api = BotWorkApi(
            transport = { _, path, _, _, _, _ ->
                if (path.contains("/act")) {
                    obj("""{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"running","title":"Login bug","session_id":"20261101_w1"}}""")
                } else {
                    obj("""{"ok":true}""")
                }
            },
            usesConduitProfileParam = true,
        )
        val store = BotWorkStore(
            api = { api },
            onWorkstreamActed = { _, ref, actionWire, _, requestId -> acted += Triple(ref, actionWire, requestId) },
            onQuestionAnswered = { prof, qid -> answered += prof to qid },
        )
        store.setSnapshot(BotWorkSnapshot.parse(obj(sampleResponseJson()), profile = "furina")!!)

        assertEquals(
            WorkstreamActOutcome.DONE,
            store.act(profile = "furina", ref = "W1", action = BotWorkAction.APPROVE, requestId = "req-w1"),
        )
        assertEquals(listOf(Triple("W1", BotWorkAction.APPROVE.wire, "req-w1")), acted)

        assertTrue(store.answerQuestion(profile = "furina", questionId = "P1", answer = BotQuestionAnswer.Approve))
        assertEquals(listOf("furina" to "P1"), answered)
    }
}
