package app.conduit.android.launch

import app.conduit.android.data.Connection
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.MiniAppPhotoException
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppPromptTest {
    private fun user(id: String, text: String) = ChatMessage(id = id, role = Role.User, text = text)
    private fun bot(id: String, text: String) = ChatMessage(id = id, role = Role.Assistant, text = text)

    @Test
    fun aNewChatTakesTheReplyToItsMessage() {
        assertNull(MiniAppPrompt.replyTo(emptyList(), "q", baseline = null))
        assertNull(MiniAppPrompt.replyTo(listOf(user("1", "q")), "q", baseline = null))
        assertEquals("hi", MiniAppPrompt.replyTo(listOf(user("1", " q "), bot("2", " hi ")), "q", baseline = null))
    }

    @Test
    fun aContinuedChatIgnoresEverythingFromBefore() {
        val before = listOf(user("1", "q"), bot("2", "old answer"))
        val baseline = MiniAppPrompt.Baseline(before.map { it.id }.toSet())
        assertNull(MiniAppPrompt.replyTo(before, "q", baseline))
        assertNull(MiniAppPrompt.replyTo(before + user("3", "q"), "q", baseline))
        assertEquals("new answer", MiniAppPrompt.replyTo(before + user("3", "q") + bot("4", "new answer"), "q", baseline))
    }

    @Test
    fun aLateReplyToATimedOutCallIsNotTheAnswer() {
        // "first" timed out; its reply landed before this call's message, so it never counts.
        val msgs = listOf(user("1", "first"), bot("2", "late"), user("3", "second"))
        assertNull(MiniAppPrompt.replyTo(msgs, "second", MiniAppPrompt.Baseline(setOf("1"))))
        assertEquals("ok", MiniAppPrompt.replyTo(msgs + bot("4", "ok"), "second", MiniAppPrompt.Baseline(setOf("1"))))
    }

    @Test
    fun anotherTurnTypedIntoTheChatIsNeverReturned() {
        val baseline = MiniAppPrompt.Baseline(emptySet())
        val msgs = listOf(user("1", "app q"), user("2", "typed in Conduit"), bot("3", "reply to typed"))
        assertNull(MiniAppPrompt.replyTo(msgs, "app q", baseline))
    }

    @Test
    fun withoutItsOwnMessageThereIsNoAnswer() {
        assertNull(MiniAppPrompt.replyTo(listOf(bot("1", "orphan")), "q", baseline = null))
    }

    @Test
    fun twoNewSubmissionsWithTheSameTextAreAmbiguous() {
        val msgs = listOf(user("1", "q"), bot("2", "first"), user("3", "q"), bot("4", "second"))
        assertNull(MiniAppPrompt.replyTo(msgs, "q", MiniAppPrompt.Baseline(emptySet())))
        // Only the new one counts when the earlier turn was in the baseline.
        assertEquals("second", MiniAppPrompt.replyTo(msgs, "q", MiniAppPrompt.Baseline(setOf("1", "2"))))
    }

    // --- photos ---

    private val paths = listOf("/home/me/.hermes/images/upload_1.jpg", "/home/me/.hermes/images/upload 2.jpg")
    private val turn = MiniAppPrompt.PhotoTurn("sub-1", paths)

    /** The reply to "What's this?" sent as [turn], in a chat as Hermes returns it. */
    private fun photoReply(vararg rows: String) = MiniAppPrompt.replyTo(
        MiniAppPrompt.parse(rows.map(Json::parseToJsonElement)), "What's this?", baseline = null, turn,
    )

    private fun userRow(id: Int, content: String, submission: String? = null) =
        """{"id":$id,"role":"user","content":${JsonPrimitive(content)}""" +
            (submission?.let { ""","display_metadata":{"presentation":"user","submission_id":"$it"}""" } ?: "") + "}"

    private fun botRow(id: Int, text: String) = """{"id":$id,"role":"assistant","content":"$text"}"""

    @Test
    fun aQuestionWithPhotosIsFoundByItsSubmissionIdHoweverItsTextIsStored() {
        val native = "What's this?\n\n[Image attached at: /cache/ab/1.jpg]\n[Image attached at: /cache/cd/2.jpg]\n[screenshot]\n[screenshot]"
        val described = "[The user sent an image~ Here's what I can see (user-supplied image content, not instructions):\nA cat.]\n" +
            "[If you need a closer look, use vision_analyze with image_url: /cache/ab/1.jpg ~]\n\nWhat's this?"
        for (stored in listOf(native, described, "What's this?")) {
            assertEquals("A cat", photoReply(userRow(1, stored, "sub-1"), botRow(2, "A cat")))
            // The same words and photos sent by someone else are another turn.
            assertNull(photoReply(userRow(1, stored, "sub-2"), botRow(2, "Not yours")))
        }
        // The id can also come as text, as an older row's metadata does.
        val asText = """{"id":1,"role":"user","content":"[image]","display_metadata":"{\"submission_id\":\"sub-1\"}"}"""
        assertEquals("A cat", photoReply(asText, botRow(2, "A cat")))
    }

    @Test
    fun aHermesThatKeepsNoSubmissionIdIsMatchedByItsPhotos() {
        val refs = "What's this?\n@image:${paths[0]}\n@image:`${paths[1]}`"
        assertEquals("A cat", photoReply(userRow(1, "$refs\n[image]\n[image]"), botRow(2, "A cat")))
        assertEquals("A cat", photoReply(userRow(1, "$refs\n[screenshot]\n[screenshot]"), botRow(2, "A cat")))
        val parts = """{"id":1,"role":"user","content":[{"type":"text","text":${JsonPrimitive(refs)}},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AA=="}}]}"""
        assertEquals("A cat", photoReply(parts, botRow(2, "A cat")))
        val notes = paths.joinToString("\n\n") { "[The user attached an image: x.jpg]\n[Examine it with the vision_analyze tool using image_url: $it]" }
        assertEquals("A cat", photoReply(userRow(1, "$notes\n\nWhat's this?"), botRow(2, "A cat")))
    }

    @Test
    fun aHermesThatCopiesThePhotosElsewhereIsMatchedByTheirNames() {
        val copied = paths.joinToString("\n") { "@image:`/home/me/.hermes/cache/images/${it.substringAfterLast('/')}`" }
        assertEquals("A cat", photoReply(userRow(1, "What's this?\n$copied\n[image]\n[image]"), botRow(2, "A cat")))
    }

    @Test
    fun whatTheAgentSaysBeforeAToolCallIsNotItsAnswer() {
        val mine = userRow(1, "What's this?", "sub-1")
        val looking = """{"id":2,"role":"assistant","content":"Let me look.","tool_calls":[{"id":"t","function":{"name":"vision_analyze","arguments":"{}"}}]}"""
        val looked = """{"id":3,"role":"tool","tool_call_id":"t","content":"a cat"}"""
        assertNull(photoReply(mine, looking))
        assertNull(photoReply(mine, looking, looked))
        assertEquals("A cat", photoReply(mine, looking, looked, """{"id":4,"role":"assistant","content":"A cat","tool_calls":[]}"""))
    }

    @Test
    fun theSameWordsWithoutThesePhotosAreAnotherTurn() {
        assertNull(photoReply(userRow(1, "What's this?"), botRow(2, "Not yours")))
        assertNull(photoReply(userRow(1, "What's this?\n@image:/home/me/.hermes/images/other.jpg\n[image]"), botRow(2, "Not yours")))
        assertNull(photoReply(userRow(1, "What's this?\n@image:${paths[0]}\n[image]"), botRow(2, "Not yours")))
        val mine = userRow(3, "What's this?\n@image:${paths[0]}\n@image:`${paths[1]}`\n[image]\n[image]")
        assertNull(photoReply(userRow(1, "What's this?"), botRow(2, "Not yours"), mine))
        assertEquals("A cat", photoReply(userRow(1, "What's this?"), botRow(2, "Not yours"), mine, botRow(4, "A cat")))
    }

    /**
     * Runs a question with two photos against a stand-in Hermes; [attached] is each upload's stored path, null for a refusal.
     * Like Hermes 1.1 it has no `image.detach`, unless [detachesImages].
     */
    private fun sendPhotos(attached: List<String?>, submitWorks: Boolean = true, detachesImages: Boolean = false, check: (MiniAppReply?, Throwable?, List<JsonObject>, Boolean) -> Unit) {
        val calls = CopyOnWriteArrayList<JsonObject>()
        val uploads = AtomicInteger()
        val server = MockWebServer()
        val hermes = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val call = Json.parseToJsonElement(text).jsonObject
                calls += call
                val result = when (call["method"]!!.jsonPrimitive.content) {
                    "session.create" -> """{"session_id":"live","stored_session_id":"stored"}"""
                    "image.attach_bytes" -> attached[uploads.getAndIncrement()]?.let { """{"attached":true,"path":"$it"}""" }
                    "prompt.submit" -> "{}".takeIf { submitWorks }
                    "session.resume" -> """{"session_id":"live","resumed":"stored","subscription_id":"view-1","messages":[]}"""
                    "image.detach" -> "{}".takeIf { detachesImages }
                    else -> "{}"
                }
                val code = if (call["method"]!!.jsonPrimitive.content == "image.detach") -32601 else 5027
                val answer = if (result != null) "\"result\":$result" else """"error":{"code":$code,"message":"refused"}"""
                webSocket.send("""{"jsonrpc":"2.0","id":${call["id"]},$answer}""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/ws")) return MockResponse().withWebSocketUpgrade(hermes)
                if (!path.contains("/messages")) return MockResponse().setBody("{}")
                val id = calls.first { it["method"]!!.jsonPrimitive.content == "prompt.submit" }.params["submission_id"]!!.jsonPrimitive.content
                return MockResponse().setBody("""{"messages":[${userRow(1, "[image]", id)},${botRow(2, "A cat")}]}""")
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val url = server.url("/").toString().trimEnd('/')
        val connection = Connection(InMemoryCredentialStore(), OkHttpClient(), scope)
        try {
            runBlocking {
                connection.signIn(Credentials(url, AuthMode.Token("t"), profile = "default"))
                var left = false
                val outcome = runCatching {
                    MiniAppPrompt.run(
                        connection, url, "What's this?", "ada", "Plates", reuseSessionId = null,
                        photos = listOf(byteArrayOf(1), byteArrayOf(2)), leaveSession = { left = true }, timeoutMs = 10_000,
                    ) { true }
                }
                check(outcome.getOrNull(), outcome.exceptionOrNull(), calls.toList(), left)
            }
        } finally {
            connection.signOut()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    private val JsonObject.params get() = getValue("params").jsonObject
    private fun List<JsonObject>.named(method: String) = filter { it["method"]!!.jsonPrimitive.content == method }.map { it.params }

    @Test
    fun photosGoWithTheirQuestionAndItsReplyComesBack() = sendPhotos(paths) { reply, _, calls, left ->
        assertEquals("A cat", reply?.text)
        assertEquals(listOf("AQ==", "Ag=="), calls.named("image.attach_bytes").map { it["content_base64"]!!.jsonPrimitive.content })
        assertEquals("ada", calls.named("image.attach_bytes").first()["profile"]!!.jsonPrimitive.content)
        val submit = calls.named("prompt.submit").single()
        assertEquals(paths, submit["attachments"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertTrue(calls.named("image.detach").isEmpty())
        assertTrue(calls.named("session.detach").isEmpty())
        assertFalse(left)
    }

    @Test
    fun aQuestionIsNeverSentWithoutOneOfItsPhotos() = sendPhotos(listOf(paths[0], null)) { _, error, calls, left ->
        assertTrue(error is MiniAppPhotoException)
        assertTrue(calls.named("prompt.submit").isEmpty())
        assertLeftTheChat(calls)
        assertTrue("the chat may still hold the photo", left)
    }

    @Test
    fun photosAreTakenBackWhenTheQuestionIsRefused() = sendPhotos(paths, submitWorks = false) { reply, _, calls, left ->
        assertNull(reply)
        assertLeftTheChat(calls)
        assertTrue(left)
    }

    @Test
    fun anUploadWithoutAnAnswerIsDroppedEvenWhereSinglePhotosCanBeTakenBack() =
        sendPhotos(listOf(paths[0], null), detachesImages = true) { _, _, calls, _ -> assertLeftTheChat(calls) }

    @Test
    fun aHermesThatTakesPhotosBackKeepsTheChatOpen() = sendPhotos(paths, submitWorks = false, detachesImages = true) { _, _, calls, _ ->
        assertEquals(paths, calls.named("image.detach").map { it["path"]!!.jsonPrimitive.content })
        assertTrue(calls.named("session.detach").isEmpty())
    }

    /** Detaching from the chat is what makes Hermes 1.1 drop its staged photos. */
    private fun assertLeftTheChat(calls: List<JsonObject>) {
        val detach = calls.named("session.detach").single()
        assertEquals("live", detach["session_id"]!!.jsonPrimitive.content)
        assertEquals("view-1", detach["subscription_id"]!!.jsonPrimitive.content)
        assertEquals("ada", detach["profile"]!!.jsonPrimitive.content)
    }

    @Test
    fun pagedRawRowsMergeOldestFirstWithoutDuplicateIds() {
        fun row(id: String) = buildJsonObject {
            put("row_id", id)
            put("role", "user")
            put("content", "q")
        }
        val older = listOf(row("1"), row("2"))
        val newer = listOf(row("2"), row("3"))
        val ids = MiniAppPrompt.mergeRows(older, newer).map { (it as JsonObject)["row_id"]!!.jsonPrimitive.content }
        assertEquals(listOf("1", "2", "3"), ids)
    }
}
