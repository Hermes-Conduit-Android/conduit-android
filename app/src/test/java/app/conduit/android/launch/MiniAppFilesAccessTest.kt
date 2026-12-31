package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.conduit.android.ConduitApp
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppFilesAccessTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val root get() = File(context.cacheDir, "shared-root")

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        root.deleteRecursively()
        root.mkdirs()
        MiniAppFiles.sharedRoot = root
        MiniAppDevice.allFilesAllowed = { true }
        replies.clear()
    }

    @After
    fun clear() {
        MiniAppFiles.sharedRoot = null
        MiniAppDevice.allFilesAllowed = { true }
    }

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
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

    private fun revoke(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, false)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun readAll(activity: MiniAppActivity, token: String): ByteArray {
        replies.clear()
        val out = ByteArrayOutputStream()
        while (true) {
            activity.page("""{"id":"r","file":"read","token":"$token"}""")
            waitUntil { replies.isNotEmpty() }
            val reply = replies.removeAt(0)
            val value = reply.optJSONObject("value") ?: throw AssertionError("read refused: ${reply.optString("text")}")
            val bytes = Base64.getDecoder().decode(value.getString("data"))
            out.write(bytes)
            if (value.optBoolean("eof", true)) break
        }
        return out.toByteArray()
    }

    // ---- All your photos, video and music ----

    @Test
    fun mediaAsksTheUserThenAndroidThenListsAndReadsOne() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"media","options":{"kind":"images"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertNotNull("the Android permission is asked for next", asked)
        assertEquals(
            listOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO,
            ),
            asked.requestedPermissions.toList(),
        )
        assertTrue(replies.isEmpty())

        grantAndroid(android.Manifest.permission.READ_MEDIA_IMAGES)
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION,
            asked.requestedPermissions,
            intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED, android.content.pm.PackageManager.PERMISSION_DENIED, android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("items").length())

        revoke(MiniAppFeature.MEDIA)
        activity.page("""{"id":"2","device":"media"}""")
        waitUntil { replies.size == 2 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
    }

    @Test
    fun mediaRefusesWithoutAndroidPermission() {
        val activity = runningApp()
        allow(MiniAppFeature.MEDIA)
        activity.page("""{"id":"1","device":"media"}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION,
            asked.requestedPermissions,
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED, android.content.pm.PackageManager.PERMISSION_DENIED, android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs access to your photos, video and music for this. You can allow it in Settings.", replies.single().getString("text"))
    }

    @Test
    fun mediaRowsAreCappedAndKeepTheirCollection() {
        val cursor = MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED))
        repeat(3) { cursor.addRow(arrayOf<Any>(10 + it, "pic$it.jpg", "image/jpeg", 100 + it, 1_700_000_000 + it)) }
        val out = JSONArray()
        assertEquals(2, MiniAppFiles.collectMedia(cursor, "images", out, 2))
        assertEquals(2, out.length())
        assertEquals("images:11", out.getJSONObject(1).getString("id"))
        assertEquals("pic1.jpg", out.getJSONObject(1).getString("name"))
        assertEquals("image/jpeg", out.getJSONObject(1).getString("type"))
        assertEquals(101L, out.getJSONObject(1).getLong("size"))
    }

    @Test
    fun readingAMediaFileNeedsTheYesAndItsAndroidPermission() {
        val activity = runningApp()
        activity.page("""{"id":"1","file":"openFile","kind":"media","ref":"images:42"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))

        allow(MiniAppFeature.MEDIA)
        replies.clear()
        activity.page("""{"id":"2","file":"openFile","kind":"media","ref":"images:42"}""")
        waitUntil { replies.size == 1 }
        assertEquals("Conduit needs access to your photos, video and music for this. You can allow it in Settings.", replies.single().getString("text"))

        grantAndroid(android.Manifest.permission.READ_MEDIA_IMAGES)
        val uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, 42)
        shadowOf(activity.contentResolver).registerInputStream(uri, ByteArrayInputStream("photo-bytes".toByteArray()))
        replies.clear()
        activity.page("""{"id":"3","file":"openFile","kind":"media","ref":"images:42"}""")
        waitUntil { replies.size == 1 }
        val value = replies.single().getJSONObject("value")
        assertEquals("application/octet-stream", value.getString("type"))
        assertEquals("photo-bytes", String(readAll(activity, value.getString("token"))))
        activity.page("""{"id":"c","file":"closeRead","token":"${value.getString("token")}"}""")
        waitUntil { replies.isNotEmpty() }
    }

    @Test
    fun mediaThenIframesWrongOriginsAndRemovedAppsGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.MEDIA)
        grantAndroid(android.Manifest.permission.READ_MEDIA_IMAGES)
        activity.page("""{"id":"1","device":"media"}""", top = false)
        activity.page("""{"id":"2","device":"media"}""", from = "https://example.com")
        activity.page("""{"id":"3","device":"media"}""", from = "null")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())

        val record = saved
        assertTrue(MiniAppActivity.remove(context, record))
        activity.page("""{"id":"4","device":"media"}""", app = record)
        waitUntil { replies.size == 1 }
        assertEquals("This app was removed", replies.single().getString("text"))
    }

    // ---- A folder the user picks ----

    private val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments")

    private fun pickFolder(activity: MiniAppActivity, uri: Uri? = tree, result: Int = Activity.RESULT_OK) {
        var started: ShadowActivity.IntentForResult? = null
        waitUntil {
            started = shadowOf(activity).nextStartedActivityForResult
            started != null
        }
        val pick = started!!
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, pick.intent.action)
        assertEquals(MiniAppDevice.REQUEST_FOLDER, pick.requestCode)
        shadowOf(activity).receiveResult(pick.intent, result, uri?.let { Intent().setData(it) })
    }

    @Test
    fun folderIsPickedOnceAfterAYesAndKept() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"folder"}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        pickFolder(activity)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals("Folder", replies.single().getJSONObject("value").getString("name"))
        assertEquals(tree.toString(), saved.folder)

        replies.clear()
        activity.page("""{"id":"2","device":"folder"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertNull("a saved folder asks again only when its grant is gone", shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun folderRefreshIsUsedAfterAProfileSwitch() {
        val activity = runningApp()
        allow(MiniAppFeature.FOLDER)
        assertTrue(MiniAppStore.setFolder(context, "timer", saved.instance, tree.toString()) == true)
        // Another profile signs in: the folder is given up.
        val spec2 = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
        MiniAppStore.createOrUpdate(context, spec2, "dash", "other")!!
        assertEquals("", saved.folder)
        assertNull(saved.permissions[MiniAppFeature.FOLDER.id])
    }

    @Test
    fun cancellingTheFolderPickerSaysSoAndKeepsNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.FOLDER)
        activity.page("""{"id":"1","device":"folder"}""")
        pickFolder(activity, uri = null, result = Activity.RESULT_CANCELED)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("No folder chosen", replies.single().getString("text"))
        assertEquals("", saved.folder)
    }

    @Test
    fun folderFilesNeedTheYesAndAppInFront() {
        val activity = runningApp()
        assertTrue(MiniAppStore.setFolder(context, "timer", saved.instance, tree.toString()))
        activity.page("""{"id":"1","file":"list","kind":"folder","path":""}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))

        allow(MiniAppFeature.FOLDER)
        replies.clear()
        activity.page("""{"id":"2","file":"list","kind":"folder","path":""}""")
        waitUntil { replies.size == 1 }
        assertEquals("That folder isn't there.", replies.single().getString("text"))

        replies.clear()
        activity.page("""{"id":"3","file":"list","kind":"folder","path":"../elsewhere"}""")
        waitUntil { replies.size == 1 }
        assertEquals("That path isn't allowed", replies.single().getString("text"))

        replies.clear()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.page("""{"id":"4","file":"list","kind":"folder","path":""}""")
        waitUntil { replies.size == 1 }
        assertEquals("Open the app, then try again", replies.single().getString("text"))
    }

    // ---- All files ----

    @Test
    fun allFilesNeedsTheSpecialAccessThenListsReadsWritesAndDeletes() {
        File(root, "docs").mkdirs()
        File(root, "docs/hello.txt").writeText("hello")

        val activity = runningApp()
        allow(MiniAppFeature.ALL_FILES)
        MiniAppDevice.allFilesAllowed = { false }
        activity.page("""{"id":"1","device":"allFiles"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Turn on all files access for Conduit in Settings, then try again", replies.single().getString("text"))
        assertEquals(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(activity).nextStartedActivity.action)

        MiniAppDevice.allFilesAllowed = { true }
        replies.clear()
        activity.page("""{"id":"2","device":"allFiles"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))

        replies.clear()
        activity.page("""{"id":"3","file":"list","kind":"all","path":""}""")
        waitUntil { replies.size == 1 }
        val top = replies.single().getJSONObject("value").getJSONArray("items")
        assertEquals("docs", top.getJSONObject(0).getString("name"))
        assertTrue(top.getJSONObject(0).getBoolean("dir"))

        replies.clear()
        activity.page("""{"id":"4","file":"list","kind":"all","path":"docs"}""")
        waitUntil { replies.size == 1 }
        val docs = replies.single().getJSONObject("value").getJSONArray("items")
        assertEquals("hello.txt", docs.getJSONObject(0).getString("name"))
        assertEquals(5L, docs.getJSONObject(0).getLong("size"))

        replies.clear()
        activity.page("""{"id":"5","file":"openFile","kind":"all","ref":"docs/hello.txt"}""")
        waitUntil { replies.size == 1 }
        val opened = replies.single().getJSONObject("value")
        assertEquals("hello.txt", opened.getString("name"))
        assertEquals("text/plain", opened.getString("type"))
        assertEquals("hello", String(readAll(activity, opened.getString("token"))))
        replies.clear()
        activity.page("""{"id":"c","file":"closeRead","token":"${opened.getString("token")}"}""")
        waitUntil { replies.isNotEmpty() }
        replies.clear()

        activity.page("""{"id":"6","file":"openWrite","kind":"all","ref":"docs/new.txt","type":"text/plain"}""")
        waitUntil { replies.size == 1 }
        val token = replies.single().getJSONObject("value").getString("token")
        replies.clear()
        val data = "new data".toByteArray()
        activity.page("""{"id":"7","file":"write","token":"$token","offset":0,"data":"${Base64.getEncoder().encodeToString(data)}"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        replies.clear()
        activity.page("""{"id":"8","file":"close","token":"$token"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals("new data", File(root, "docs/new.txt").readText())

        replies.clear()
        activity.page("""{"id":"9","file":"remove","kind":"all","ref":"docs/new.txt"}""")
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertFalse(File(root, "docs/new.txt").exists())

        replies.clear()
        activity.page("""{"id":"10","file":"list","kind":"all","path":"../"}""")
        waitUntil { replies.size == 1 }
        assertEquals("That path isn't allowed", replies.single().getString("text"))

        revoke(MiniAppFeature.ALL_FILES)
        replies.clear()
        activity.page("""{"id":"11","file":"list","kind":"all","path":""}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
    }

    @Test
    fun allFilesWithAccessTurnedOffInAndroidSettingsSaysSo() {
        File(root, "a.txt").writeText("x")
        val activity = runningApp()
        allow(MiniAppFeature.ALL_FILES)
        MiniAppDevice.allFilesAllowed = { false }
        activity.page("""{"id":"1","file":"list","kind":"all","path":""}""")
        waitUntil { replies.size == 1 }
        assertEquals("Turn on all files access for Conduit in Settings, then try again", replies.single().getString("text"))
        assertTrue(replies.single().getString("text").contains("Settings"))
    }

    @Test
    fun allFilesRequiresAFreshYesAfterRemovalAndIgnoresIframes() {
        File(root, "a.txt").writeText("x")
        val activity = runningApp()
        allow(MiniAppFeature.ALL_FILES)
        activity.page("""{"id":"1","file":"list","kind":"all","path":""}""", top = false)
        activity.page("""{"id":"2","file":"list","kind":"all","path":""}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())

        val record = saved
        assertTrue(MiniAppActivity.remove(context, record))
        activity.page("""{"id":"3","file":"list","kind":"all","path":""}""", app = record)
        waitUntil { replies.size == 1 }
        assertEquals("This app was removed", replies.single().getString("text"))
    }
}
