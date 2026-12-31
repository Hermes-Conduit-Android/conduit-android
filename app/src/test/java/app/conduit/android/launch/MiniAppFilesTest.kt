package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.core.content.FileProvider
import androidx.core.view.children
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppFilesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        File(context.cacheDir, "mini-app-files").deleteRecursively()
        // FileProvider remembers its folders for the process, but each Robolectric test has its own cache folder.
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (roots.get(null) as MutableMap<*, *>).clear()
        replies.clear()
    }

    private fun runningApp(intent: Intent = MiniAppActivity.intent(context, "timer")): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, intent)
        // Conduit without onCreate: an opening app only looks up its dashboard's sign-in.
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    private fun MiniAppActivity.page(message: String, app: MiniAppRecord = saved, from: String? = null, top: Boolean = true) =
        receive(app, message, Uri.parse(from ?: MiniAppParse.origin(app.id, app.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun questionInFront(inFront: Boolean) {
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, inFront)
        val observer = question!!.getButton(AlertDialog.BUTTON_POSITIVE).viewTreeObserver
        ReflectionHelpers.callInstanceMethod<Unit>(observer, "dispatchOnWindowFocusChange", focus)
    }

    private fun answer(button: Int) {
        waitUntil { question != null }
        questionInFront(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(button).performClick()
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun tap(activity: MiniAppActivity) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
            activity.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    private fun webView(view: View): WebView? =
        view as? WebView ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::webView)

    private val picked = mutableListOf<List<Uri>?>()

    private fun openInput(
        activity: MiniAppActivity,
        accept: Array<String> = arrayOf("image/*"),
        multiple: Boolean = false,
        capture: Boolean = false,
        own: String = "true",
    ) {
        val view = webView(activity.window.decorView)!!
        val params = object : WebChromeClient.FileChooserParams() {
            override fun getMode() = if (multiple) MODE_OPEN_MULTIPLE else MODE_OPEN
            override fun getAcceptTypes() = accept
            override fun isCaptureEnabled() = capture
            override fun getTitle() = null
            override fun getFilenameHint() = null
            override fun createIntent() = Intent()
        }
        val input = ValueCallback<Array<Uri>> { picked += it?.toList() }
        assertTrue(shadowOf(view).webChromeClient.onShowFileChooser(view, input, params))
        shadowOf(view).lastEvaluatedJavascriptCallback.onReceiveValue(own)
    }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    // ---- File inputs ----

    @Test
    fun anyFileTypeGoesToTheFilesPicker() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("application/pdf"))
        val pick = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
        assertEquals("*/*", pick.type)
        assertEquals(listOf("application/pdf"), pick.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
        assertFalse(pick.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))

        val doc = Uri.parse("content://com.android.providers.media.documents/document/1")
        shadowOf(activity).receiveResult(pick, Activity.RESULT_OK, Intent().setData(doc))
        assertEquals(listOf<Uri>(doc), picked.single())
    }

    @Test
    fun severalFilesOfAnyTypeComeBackTogether() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("video/*", "audio/*"), multiple = true)
        val pick = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
        assertTrue(pick.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        assertEquals(listOf("video/*", "audio/*"), pick.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
        val first = Uri.parse("content://files/video-1")
        val second = Uri.parse("content://files/video-2")
        val clip = ClipData.newRawUri("", first).apply { addItem(ClipData.Item(second)) }
        shadowOf(activity).receiveResult(pick, Activity.RESULT_OK, Intent().apply { clipData = clip })
        assertEquals(listOf(first, second), picked.single())
    }

    @Test
    fun noAcceptTypesMeansAnyFile() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("*/*"))
        val pick = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
        assertNull(pick.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
    }

    @Test
    fun imageOnlyInputsStillUseThePhotoPicker() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("image/*"))
        assertEquals(MediaStore.ACTION_PICK_IMAGES, shadowOf(activity).nextStartedActivityForResult.intent.action)
    }

    @Test
    fun aVideoInputCapturesVideoOnceAndroidAgrees() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("video/*"), capture = true)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", shadowOf(activity).nextStartedActivityForResult.intent.action)
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), request.requestedPermissions.toList())
        grantAndroid(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        ReflectionHelpers.setField(Activity::class.java, activity, "mHasCurrentPermissionsRequest", false)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_GRANTED))
        val camera = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(MediaStore.ACTION_VIDEO_CAPTURE, camera.action)
        assertNotNull(camera.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT))
        val shot = ReflectionHelpers.getField<File>(activity, "videoShot")
        assertTrue(shot.name.endsWith(".mp4"))
        shot.writeText("video")
        shadowOf(activity).receiveResult(camera, Activity.RESULT_OK, null)
        assertEquals(1, picked.single()?.size)
    }

    @Test
    fun aRefusedVideoCaptureAnswersThePageWithNothing() {
        val activity = runningApp()
        openInput(activity, accept = arrayOf("video/*"), capture = true)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), request.requestedPermissions.toList())
        ReflectionHelpers.setField(Activity::class.java, activity, "mHasCurrentPermissionsRequest", false)
        activity.onRequestPermissionsResult(request.requestCode, arrayOf(Manifest.permission.CAMERA), intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(listOf<List<Uri>?>(null), picked)
        assertEquals(
            "Recording a video needs camera and microphone access. You can allow them in Settings.",
            ShadowToast.getTextOfLatestToast(),
        )
    }

    // ---- Saving ----

    private fun startSave(activity: MiniAppActivity, name: String = "notes.txt", type: String = "text/plain"): Intent {
        activity.page("""{"id":"1","file":"save","name":"$name","type":"$type"}""")
        // Reading nextStartedActivityForResult takes it, so take it only once it is there.
        var pick: Intent? = null
        waitUntil {
            pick = shadowOf(activity).nextStartedActivityForResult?.intent
            pick != null
        }
        return pick!!
    }

    private fun outputFor(activity: MiniAppActivity, uri: Uri): ByteArrayOutputStream {
        val out = ByteArrayOutputStream()
        shadowOf(activity.contentResolver).registerOutputStream(uri, out)
        return out
    }

    @Test
    fun aBlobSavesThroughThePickerInChunks() {
        val activity = runningApp()
        val pick = startSave(activity)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, pick.action)
        assertEquals("text/plain", pick.type)
        assertEquals("notes.txt", pick.getStringExtra(Intent.EXTRA_TITLE))
        val uri = Uri.parse("content://test/saved/notes.txt")
        val out = outputFor(activity, uri)
        shadowOf(activity).receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val token = replies.single().getJSONObject("value").getString("token")

        activity.page("""{"id":"2","file":"write","token":"$token","offset":0,"data":"${b64("hello ")}"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        activity.page("""{"id":"3","file":"write","token":"$token","offset":6,"data":"${b64("world")}"}""")
        waitUntil { replies.size == 3 }
        activity.page("""{"id":"4","file":"close","token":"$token"}""")
        waitUntil { replies.size == 4 }
        assertEquals("""{"name":"notes.txt","size":11}""", replies.last().getJSONObject("value").toString())
        assertEquals("hello world", out.toString("UTF-8"))
    }

    @Test
    fun cancellingThePickerAnswersThePage() {
        val activity = runningApp()
        val pick = startSave(activity)
        shadowOf(activity).receiveResult(pick, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Save cancelled", replies.single().getString("text"))
    }

    @Test
    fun aChunkThatDoesNotFollowOnEndsTheSave() {
        val activity = runningApp()
        val pick = startSave(activity)
        val uri = Uri.parse("content://test/saved/notes.txt")
        outputFor(activity, uri)
        shadowOf(activity).receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
        waitUntil { replies.size == 1 }
        val token = replies.single().getJSONObject("value").getString("token")
        activity.page("""{"id":"2","file":"write","token":"$token","offset":5,"data":"${b64("x")}"}""")
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("That file couldn't be saved. Try again.", replies.last().getString("text"))
        // The page was told, so a later chunk of the same save is refused too.
        activity.page("""{"id":"3","file":"write","token":"$token","offset":0,"data":"${b64("x")}"}""")
        waitUntil { replies.size == 3 }
        assertEquals("That save has ended. Try again.", replies.last().getString("text"))
    }

    @Test
    fun aSecondSaveWaitsForTheFirstPicker() {
        val activity = runningApp()
        startSave(activity)
        activity.page("""{"id":"2","file":"save","name":"other.txt"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Finish saving the other file first", replies.single().getString("text"))
    }

    // ---- Downloads and sharing ----

    @Test
    fun anHttpDownloadStreamsIntoTheChosenFile() {
        val body = ByteArray(200_000) { (it % 251).toByte() }
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(Buffer().write(body)).setHeader("Content-Type", "application/octet-stream"))
        server.start()
        try {
            val activity = runningApp()
            val files = ReflectionHelpers.getField<MiniAppFiles>(activity, "files")!!
            files.onDownload(
                server.url("/files/report.bin").toString(),
                "attachment; filename=\"report.bin\"",
                "application/octet-stream",
            )
            val pick = shadowOf(activity).nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, pick.action)
            assertEquals("report.bin", pick.getStringExtra(Intent.EXTRA_TITLE))
            val uri = Uri.parse("content://test/saved/report.bin")
            val out = outputFor(activity, uri)
            // The real activity takes the picker's answer, so save through it.
            shadowOf(activity).receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
            waitUntil { out.size() == body.size }
            assertTrue(out.toByteArray().contentEquals(body))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun blobLinksAreLeftToThePageAndNeverFetchedHere() {
        val activity = runningApp()
        ReflectionHelpers.getField<MiniAppFiles>(activity, "files")!!
            .onDownload("blob:https://timer-abc.mini-app.invalid/xyz", null, "text/plain")
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun sharingTextAndFilesOpensTheShareSheet() {
        val activity = runningApp()
        activity.page("""{"id":"1","file":"stage","name":"pic.txt","type":"text/plain"}""")
        waitUntil { replies.size == 1 }
        val token = replies.single().getJSONObject("value").getString("token")
        activity.page("""{"id":"2","file":"write","token":"$token","offset":0,"data":"${b64("shared bytes")}"}""")
        waitUntil { replies.size == 2 }
        activity.page("""{"id":"3","file":"close","token":"$token"}""")
        waitUntil { replies.size == 3 }
        assertEquals("pic.txt", replies.last().getJSONObject("value").getString("name"))
        activity.page("""{"id":"4","file":"share","title":"A file","text":"look at this","files":["$token"]}""")
        waitUntil { replies.size == 4 }
        assertTrue(replies.last().getBoolean("ok"))

        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("look at this", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("A file", send.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val stream = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertNotNull(send.clipData)
        // The staged copy is there while the share sheet is open, under this app's own folder, and goes when the app closes.
        val appStage = File(File(context.cacheDir, "mini-app-files"), "timer-${saved.instance}")
        val staged = File(appStage, token)
        val file = staged.listFiles()!!.single()
        assertEquals("shared bytes", file.readText())
        assertNotNull(stream)
        // Another app opening and reloading has a folder of its own and leaves this one alone.
        val other = MiniAppStore.createOrUpdate(
            context, MiniAppParse.parse("""<meta name="conduit-app-id" content="other"><title>Other</title>""")!!, "dash", "ada",
        )!!
        MiniAppFiles(activity, other) { null }.reset()
        assertTrue("another app's reload leaves this app's staged file alone", file.exists())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onDestroy")
        assertFalse(appStage.exists())
    }

    @Test
    fun sharingSeveralFilesUsesSendMultiple() {
        val activity = runningApp()
        val tokens = mutableListOf<String>()
        var id = 0
        for (name in listOf("one.txt", "two.txt")) {
            activity.page("""{"id":"${++id}","file":"stage","name":"$name","type":"text/plain"}""")
            waitUntil { replies.size == id }
            val token = replies.last().getJSONObject("value").getString("token")
            activity.page("""{"id":"${++id}","file":"write","token":"$token","offset":0,"data":"${b64(name)}"}""")
            waitUntil { replies.size == id }
            activity.page("""{"id":"${++id}","file":"close","token":"$token"}""")
            waitUntil { replies.size == id }
            tokens += token
        }
        activity.page("""{"id":"${++id}","file":"share","text":"both","files":["${tokens[0]}","${tokens[1]}"]}""")
        waitUntil { replies.size == id }
        assertTrue(replies.last().getBoolean("ok"))
        val send = shadowOf(activity).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        assertEquals(2, send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.size)
        assertEquals(2, send.clipData?.itemCount)
    }

    @Test
    fun sharingAFileThatIsGoneSaysSo() {
        val activity = runningApp()
        activity.page("""{"id":"1","file":"share","text":"hi","files":["nope"]}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("That file is no longer there. Share it again.", replies.single().getString("text"))
    }

    // ---- Receiving a share ----

    private fun shareIntent(text: String?, vararg uris: Uri): Intent =
        Intent(Intent.ACTION_SEND).apply {
            data = MiniAppActivity.link("timer")
            text?.let { putExtra(Intent.EXTRA_TEXT, it) }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
            if (uris.size > 1) {
                action = Intent.ACTION_SEND_MULTIPLE
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
            }
            if (uris.isNotEmpty()) clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        }

    @Test
    fun aShareAsksOnceThenGivesTextAndFiles() {
        val uri = Uri.parse("content://com.other.app/files/1")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream("from the other app".toByteArray()))
        val activity = runningApp(shareIntent("hi from elsewhere", uri))
        activity.page("""{"id":"1","device":"shareIn"}""")
        waitUntil { question != null }
        assertEquals(
            "Receive things you share\n\nThe app can send what it gets to the internet.",
            shadowOf(question).message,
        )
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val value = replies.single().getJSONObject("value")
        assertEquals("hi from elsewhere", value.getString("text"))
        val file = value.getJSONArray("files").getJSONObject(0)
        assertEquals("application/octet-stream", file.getString("type"))
        val token = file.getString("token")
        // The page reads the file in chunks, and the reply carries only what was asked for.
        activity.page("""{"id":"2","file":"read","token":"$token","size":524288}""")
        waitUntil { replies.size == 2 }
        val chunk = replies.last().getJSONObject("value")
        assertEquals("from the other app", String(Base64.getDecoder().decode(chunk.getString("data"))))
        assertTrue(chunk.getBoolean("eof"))
        activity.page("""{"id":"3","file":"read","token":"$token","size":524288}""")
        waitUntil { replies.size == 3 }
        assertEquals("", replies.last().getJSONObject("value").getString("data"))
        // Asked again, the same tokens are handed back without another question.
        activity.page("""{"id":"4","device":"shareIn"}""")
        waitUntil { replies.size == 4 }
        assertNull(question)
        assertEquals(token, replies.last().getJSONObject("value").getJSONArray("files").getJSONObject(0).getString("token"))
    }

    @Test
    fun noShareMeansNoPayload() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"shareIn"}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":null}""", replies.single().toString())
    }

    @Test
    fun aShareRefusedLeavesTheAppWorking() {
        val activity = runningApp(shareIntent("nope"))
        activity.page("""{"id":"1","device":"shareIn"}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("shareIn" to false), saved.permissions)
    }

    @Test
    fun fileAndOwnProviderLinksInAShareAreNotRead() {
        val own = Uri.parse("content://${context.packageName}.fileprovider/camera/photo.jpg")
        val file = Uri.parse("file:///sdcard/secret.txt")
        shadowOf(context.contentResolver).registerInputStream(own, ByteArrayInputStream("private".toByteArray()))
        val activity = runningApp(shareIntent("only words", file, own))
        allow(MiniAppFeature.SHARE_IN)
        activity.page("""{"id":"1","device":"shareIn"}""")
        waitUntil { replies.size == 1 }
        val value = replies.single().getJSONObject("value")
        assertEquals("only words", value.getString("text"))
        assertEquals(0, value.getJSONArray("files").length())
    }

    @Test
    fun iframesOtherPagesAndRemovedAppsGetNoShare() {
        val activity = runningApp(shareIntent("words"))
        val record = saved
        allow(MiniAppFeature.SHARE_IN)
        activity.page("""{"id":"1","device":"shareIn"}""", top = false)
        for (from in listOf("https://example.com", "https://timer.mini-app.invalid", "null")) activity.page("""{"id":"1","device":"shareIn"}""", from = from)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertNull(question)
        assertTrue(MiniAppActivity.remove(context, record))
        activity.page("""{"id":"2","device":"shareIn"}""", app = record)
        waitUntil { replies.size == 1 }
        assertEquals("This app was removed", replies.single().getString("text"))
    }

    // ---- The share sheet entry ----

    @Test
    fun theShareSheetEntryListsOnlyAppsAllowedToReceive() {
        val timer = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val waterSpec = MiniAppParse.parse("""<meta name="conduit-app-id" content="water"><title>Water</title><p>w</p>""")!!
        MiniAppStore.createOrUpdate(context, waterSpec, "dash", "ada")!!
        MiniAppStore.setPermission(context, "timer", timer.instance, MiniAppFeature.SHARE_IN, true)
        val uri = Uri.parse("content://com.other.app/files/1")
        val intent = shareIntent("shared words", uri)
        val activity = Robolectric.buildActivity(MiniAppShareActivity::class.java, intent).setup().get()
        waitUntil { question != null }
        assertEquals("Choose a mini app", shadowOf(question).title)
        val list = question!!.listView
        assertEquals(1, list.adapter.count)
        assertEquals("Timer", list.getItemAtPosition(0))
        shadowOf(Looper.getMainLooper()).idle()
        list.performItemClick(null, 0, list.adapter.getItemId(0))
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(MiniAppActivity::class.java.name, next.component?.className)
        assertEquals("timer", MiniAppActivity.parseLink(next.data))
        assertEquals(timer.instance, MiniAppActivity.parseInstance(next.data))
        assertEquals("shared words", next.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(uri, next.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertTrue(next.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun theShareSheetEntrySaysWhenNoAppWantsIt() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val activity = Robolectric.buildActivity(MiniAppShareActivity::class.java, shareIntent("hello")).setup().get()
        assertNull(question)
        assertTrue(activity.isFinishing)
        assertEquals(
            "No mini app can receive things yet. Open the app you want to share to and allow it when it asks.",
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun somethingThatIsNotAShareOpensNothing() {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val activity = Robolectric.buildActivity(MiniAppShareActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))).setup().get()
        assertTrue(activity.isFinishing)
        assertNull(question)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    // ---- Clipboard ----

    private fun clipboardText(): String? {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip ?: return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    private fun setClipboard(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", text))
    }

    @Test
    fun readingTheClipboardNeedsAYesATapAndTheAppInFront() {
        setClipboard("copied elsewhere")
        val activity = runningApp()
        activity.page("""{"id":"1","device":"clipboardRead"}""")
        waitUntil { question != null }
        assertEquals("Read your clipboard\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        // No tap on the page yet, so the read is refused even though the app was allowed.
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Tap the app, then try again", replies.single().getString("text"))
        assertEquals(mapOf("clipboardRead" to true), saved.permissions)

        tap(activity)
        activity.page("""{"id":"2","device":"clipboardRead"}""")
        waitUntil { replies.size == 2 }
        assertNull(question)
        assertEquals("""{"id":"2","ok":true,"value":"copied elsewhere"}""", replies.last().toString())

        // The tap only counts for a little while.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        activity.page("""{"id":"3","device":"clipboardRead"}""")
        waitUntil { replies.size == 3 }
        assertEquals("Tap the app, then try again", replies.last().getString("text"))

        // Nor while the app is left.
        tap(activity)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.page("""{"id":"4","device":"clipboardRead"}""")
        waitUntil { replies.size == 4 }
        assertEquals("Open the app, then try again", replies.last().getString("text"))
    }

    @Test
    fun aRefusedClipboardReadStaysRefused() {
        setClipboard("private")
        val activity = runningApp()
        activity.page("""{"id":"1","device":"clipboardRead"}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        tap(activity)
        activity.page("""{"id":"2","device":"clipboardRead"}""")
        waitUntil { replies.size == 2 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        assertNull(question)
        assertEquals(mapOf("clipboardRead" to false), saved.permissions)
    }

    @Test
    fun iframesAndOtherPagesCantReadTheClipboard() {
        setClipboard("private")
        val activity = runningApp()
        allow(MiniAppFeature.CLIPBOARD_READ)
        tap(activity)
        activity.page("""{"id":"1","device":"clipboardRead"}""", top = false)
        activity.page("""{"id":"1","device":"clipboardRead"}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertNull(question)
    }

    @Test
    fun writingTheClipboardNeedsAYesThenCopies() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"clipboardWrite","options":{"text":"copied!"}}""")
        waitUntil { question != null }
        assertEquals("Write to your clipboard", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"value":null}""", replies.single().toString())
        assertEquals("copied!", clipboardText())

        replies.clear()
        activity.page("""{"id":"2","device":"clipboardWrite","options":{"text":"second"}}""")
        waitUntil { replies.size == 1 }
        assertNull(question)
        assertEquals("second", clipboardText())
    }

    // ---- The gate on file messages ----

    @Test
    fun savingNeedsTheAppOpenSavedAndUnlocked() {
        val activity = runningApp()
        val record = saved
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.page("""{"id":"1","file":"save","name":"a.txt"}""", app = record)
        waitUntil { replies.size == 1 }
        assertEquals("Open the app, then try again", replies.single().getString("text"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")

        val conduit = activity.application as ConduitApp
        conduit.credentialStore.save(Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true))
        activity.page("""{"id":"2","file":"save","name":"a.txt"}""", app = record)
        waitUntil { replies.size == 2 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))
        conduit.credentialStore.save(Credentials(baseUrl = "https://dash.example", mode = null))

        assertTrue(MiniAppActivity.remove(context, record))
        activity.page("""{"id":"3","file":"save","name":"a.txt"}""", app = record)
        waitUntil { replies.size == 3 }
        assertEquals("This app was removed", replies.last().getString("text"))
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun iframesAndOtherPagesCantSaveOrShare() {
        val activity = runningApp()
        val message = """{"id":"1","file":"save","name":"a.txt"}"""
        activity.page(message, top = false)
        activity.page(message, from = "https://example.com")
        activity.page(message, from = "null")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun aNewPageLosesWhatWasSharedAndOpenFiles() {
        val uri = Uri.parse("content://com.other.app/files/1")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream("shared".toByteArray()))
        val activity = runningApp(shareIntent("words", uri))
        allow(MiniAppFeature.SHARE_IN)
        activity.page("""{"id":"1","device":"shareIn"}""")
        waitUntil { replies.size == 1 }
        val token = replies.single().getJSONObject("value").getJSONArray("files").getJSONObject(0).getString("token")
        val view = webView(activity.window.decorView)!!
        shadowOf(view).webViewClient.onPageStarted(view, MiniAppParse.origin("timer", saved.instance) + "/", null)
        activity.page("""{"id":"2","file":"read","token":"$token","size":524288}""")
        waitUntil { replies.size == 2 }
        assertEquals("That file is no longer there.", replies.last().getString("text"))
        // The page asks again and gets the share afresh, with a new token.
        activity.page("""{"id":"3","device":"shareIn"}""")
        waitUntil { replies.size == 3 }
        assertNotNull(replies.last().getJSONObject("value"))
    }

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())
}
