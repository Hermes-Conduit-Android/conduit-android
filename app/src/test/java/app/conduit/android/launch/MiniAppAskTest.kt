package app.conduit.android.launch

import android.content.Context
import android.content.ContextWrapper
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppWeb
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MiniAppAskTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    // Attached without onCreate: only the pieces a browser ask checks before dispatch are needed.
    private val app: ConduitApp = ConduitApp().also { app ->
        val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        attach.isAccessible = true
        attach.invoke(app, context)
        ConduitApp::class.java.getDeclaredField("dashboardRegistry").apply { isAccessible = true }
            .set(app, DashboardRegistry(InMemoryRegistryStorage()))
    }
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
    }

    @Test
    fun aBrowserAskIsRetiredWhenAppLockIsOnEvenInAnUnlockedLaunch() {
        app.dashboardRegistry.upsert(Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true))
        val dashboard = app.dashboardRegistry.activeId()!!
        val record = MiniAppStore.createOrUpdate(context, spec, dashboard, "ada")!!
        app.appLock.unlocked()
        val (ok, text) = runBlocking { MiniAppAsk.answer(app, record, "hi", browser = true) }
        assertFalse(ok)
        assertEquals("This app now opens only inside Conduit", text)
    }

    @Test
    fun aSavedFileThatCantBeDecodedIsntAnsweredAsRemoved() {
        val record = MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val file = File(context.filesDir, "mini-apps/timer.json")
        val routes = MiniAppRoutes(
            port = 1,
            lookup = { MiniAppStore.slot(context, it) },
            fallbackColor = { 0 },
            icon = { _, _, _ -> ByteArray(0) },
            insideOnly = { false },
            ask = { _, _, _ -> error("asked") },
        )
        val open = MiniAppHttp.Request("GET", "/", mapOf("host" to MiniAppWeb.origin(record, 1).removePrefix("http://")), ByteArray(0))
        assertEquals(200, routes.handle(open).status)
        file.writeText("{not json")
        assertEquals(503, routes.handle(open).status)
        val (ok, text) = runBlocking { MiniAppAsk.answer(app, record, "hi", browser = true) }
        assertFalse(ok)
        assertEquals("Conduit can't read this app right now. Try again.", text)
        file.delete()
        assertEquals(410, routes.handle(open).status)
        assertEquals("This app was removed", runBlocking { MiniAppAsk.answer(app, record, "hi", browser = true) }.second)
    }

    @Test
    fun anUnreadablePhotoIsRefusedBeforeTheQuestionIsCounted() {
        app.dashboardRegistry.upsert(Credentials(baseUrl = "https://dash.example", mode = null))
        val record = MiniAppStore.createOrUpdate(context, spec, app.dashboardRegistry.activeId()!!, "ada")!!
        val (ok, text) = runBlocking { MiniAppAsk.answer(app, record, "hi", images = listOf("not base64!")) }
        assertFalse(ok)
        assertEquals("That photo can't be read", text)
        assertEquals(0, MiniAppStore.get(context, record.id)!!.callsToday)
    }
}
