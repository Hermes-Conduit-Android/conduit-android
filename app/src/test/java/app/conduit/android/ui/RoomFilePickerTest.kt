package app.conduit.android.ui

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AttachmentSizeLimit
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.GroupsApi
import app.conduit.android.data.RoomFileRequest
import app.conduit.android.data.RoomFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** How large a file a group room's paperclip takes, and what it says about a larger one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoomFilePickerTest {
    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val staged = mutableListOf<String>()
    private val problems = mutableListOf<String>()

    /** Files of as many megabytes as their name says, without a size of their own. */
    class Documents : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(uri.lastPathSegment)) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = File.createTempFile("document", null, context!!.cacheDir)
            RandomAccessFile(file, "rw").use { it.setLength(uri.lastPathSegment!!.substringBefore('.').toLong() * 1024 * 1024) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(Documents::class.java, "documents")
        attachmentLimit(AttachmentSizeLimit.DEFAULT_MEGABYTES)
    }

    @After
    fun tearDown() = attachmentLimit(AttachmentSizeLimit.DEFAULT_MEGABYTES)

    private fun attachmentLimit(megabytes: Int) = ChatDeviceSettings.update(app) { it.copy(attachmentLimitMegabytes = megabytes) }

    /** The system's picker, giving files of these sizes in MB. */
    private fun gives(vararg megabytes: Int) = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(code, megabytes.map { Uri.parse("content://documents/$it.bin") })
            }
        }
    }

    /** Picks files of these sizes in MB, in a room with or without other people's agents. */
    private fun pick(vararg megabytes: Int, hasPeers: Boolean = false) {
        lateinit var picker: RoomFilePicker
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides gives(*megabytes)) {
                picker = rememberRoomFilePicker(RoomFiles.capMegabytes(hasPeers), { staged += it.name }, { problems += it })
            }
        }
        composeRule.runOnIdle { picker.open() }
        composeRule.waitUntil(30_000) { staged.size == megabytes.size || problems.isNotEmpty() }
    }

    @Test
    fun aRoomTakesAllThePluginDoes() {
        pick(17, RoomFiles.MAXIMUM_MEGABYTES)
        assertEquals(listOf("17.bin", "50.bin"), staged)
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun largerFilesAreAllNamedWithTheRoomsLimit() {
        pick(51, 1, 52)
        assertEquals(listOf("1.bin"), staged)
        assertEquals(listOf("These files are larger than the 50 MB a group room takes: 51.bin, 52.bin."), problems)
    }

    @Test
    fun aRoomWithOtherPeoplesAgentsKeepsTheirLimit() {
        pick(16, 17, hasPeers = true)
        assertEquals(listOf("16.bin"), staged)
        assertEquals(listOf("17.bin is larger than the 16 MB a room with other people's agents can share with them."), problems)
    }

    @Test
    fun aLowerAttachmentLimitCountsInRoomsToo() {
        attachmentLimit(8)
        pick(9)
        assertEquals(
            listOf("9.bin is larger than the 8 MB attachment limit. You can raise the limit in Settings › Chat."),
            problems,
        )
    }

    @Test
    fun aFileGoesWithTheMessageAndItsCopyIsDeleted() {
        val uploads = mutableListOf<Long>()
        val messages = mutableListOf<String>()
        val room = """{"room_id":"r1","name":"Bills","updated_at":2.0,"members":[{"member_id":"ellie","profile":"ellie"}]}"""
        val connection = object : ConduitConnection by FakeConnection() {
            override fun roomFileRequest() = RoomFileRequest { _, body ->
                uploads += body.contentLength()
                Json.parseToJsonElement("""{"ok":true,"ref_text":"@file:/h/17.bin"}""").jsonObject
            }
            override fun groupsApi() = GroupsApi { method, params ->
                if (method == "groups.send") messages += params!!.getValue("payload").jsonObject.getValue("text").jsonPrimitive.content
                Json.parseToJsonElement(
                    when (method) {
                        "groups.capabilities" ->
                            """{"protocol_version":2,"driver":true,"methods":["groups.list","groups.create","groups.state","groups.send","groups.log","groups.disband"]}"""
                        "groups.list" -> """{"rooms":[$room]}"""
                        "groups.state" -> """{"room":$room}"""
                        "groups.send" ->
                            """{"event":{"room_id":"r1","seq":1,"event_id":"e1","kind":"message.user","actor":{"kind":"user","id":"me"},"payload":{"text":"sent"},"created_at":1.5}}"""
                        else -> """{"events":[],"latest_seq":0,"has_more":false}"""
                    },
                )
            }
        }
        val copies = AttachmentStaging.directory(app)
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides gives(17)) {
                GroupChatsScreen(connection, onBack = {}, initialRoomId = "r1")
            }
        }
        composeRule.onNodeWithContentDescription("Attach a file").performClick()
        composeRule.waitUntil(30_000) { composeRule.onAllNodesWithText("17.bin").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(17L * 1024 * 1024), copies.listFiles()!!.map { it.length() })
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitUntil(30_000) { messages.isNotEmpty() }
        composeRule.waitForIdle()
        assertEquals(listOf("@file:/h/17.bin"), messages)
        assertEquals(1, uploads.size)
        assertEquals(emptyList<File>(), copies.listFiles()!!.toList())
        composeRule.onNodeWithText("17.bin").assertDoesNotExist()
    }
}
