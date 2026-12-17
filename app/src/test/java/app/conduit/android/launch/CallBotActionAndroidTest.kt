package app.conduit.android.launch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.calls.ConduitCallConnection
import app.conduit.android.calls.ConduitCallManager
import app.conduit.android.calls.IncomingCalls
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.HermesCallRequest
import app.conduit.android.ui.FakeConnection
import app.conduit.android.ui.VoiceLaunch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Robolectric coverage for Call a Bot intents, shortcuts, manifest declarations and call guard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CallBotActionAndroidTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val androidNs = "http://schemas.android.com/apk/res/android"

    @After
    fun tearDown() {
        CallBotBus.consume()
        VoiceLaunch.clear()
        VoiceLaunch.active = false
    }

    @Test
    fun `reads the profile from CALL_BOT CREATE_CALL and call links`() {
        assertEquals(CallBotRequest("furina"), CallBotAction.fromIntent(Intent(CallBotAction.ACTION_CALL_BOT).putExtra(CallBotAction.EXTRA_PROFILE, " furina ")))
        assertEquals(CallBotRequest("nahida"), CallBotAction.fromIntent(Intent(CallBotAction.ACTION_CREATE_CALL).putExtra(CallBotAction.EXTRA_PROFILE, "nahida")))
        assertEquals(CallBotRequest("furina bot"), CallBotAction.fromIntent(Intent(Intent.ACTION_VIEW, Uri.parse("conduit://widget/v1/call?profile=furina%20bot"))))

        assertNull(CallBotAction.fromIntent(Intent(CallBotAction.ACTION_CALL_BOT)))
        assertNull(CallBotAction.fromIntent(Intent(CallBotAction.ACTION_CALL_BOT).putExtra(CallBotAction.EXTRA_PROFILE, " ")))
        assertNull(CallBotAction.fromIntent(Intent(Intent.ACTION_MAIN).putExtra(CallBotAction.EXTRA_PROFILE, "furina")))
    }

    @Test
    fun `publishes only New Chat and Talk launcher shortcuts`() {
        AppShortcuts.publish(context)
        val ids = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }
        assertEquals(setOf("new_chat", "talk"), ids.toSet())
    }

    @Test
    fun `uses the generic Call a Bot title`() {
        assertEquals("Call a Bot", CallBotAction.title())
    }

    @Test
    fun `prepareQueued requires confirmation before voice launch or profile save`() = runTest {
        val creds = Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default")
        val store = InMemoryCredentialStore().apply { save(creds) }
        val conn = FakeConnection().apply { saved = creds; profilesResult = listOf("default", "furina") }
        val request = CallBotRequest("furina")
        CallBotBus.set(request, nowMs = 1_000L)

        val prepared = CallBotAction.prepareQueued(request, conn, store, nowMs = 2_000L)
        assertTrue(prepared is CallBotPrepareResult.Ready)
        val plan = (prepared as CallBotPrepareResult.Ready).plan
        assertEquals("furina", plan.profile)
        assertTrue(plan.switchedProfile)
        assertEquals("This will switch your active profile from default to furina.", CallBotAction.profileSwitchNotice(plan))
        assertNull(CallBotBus.pending.value)
        assertFalse(VoiceLaunch.take())
        assertEquals("default", conn.savedCredentials()?.profile)
        assertEquals("default", store.load()?.profile)
    }

    @Test
    fun `manifest declares the CALL_BOT action and shortcuts metadata`() {
        val doc = parseXml("AndroidManifest.xml")
        val main = doc.getElementsByTagName("activity").elements()
            .firstOrNull { it.androidAttr("name").endsWith("MainActivity") }
        assertNotNull("MainActivity declaration", main)
        val hasCallFilter = main!!.getElementsByTagName("action").elements()
            .any { it.androidAttr("name") == CallBotAction.ACTION_CALL_BOT }
        val hasShortcutsMeta = main.getElementsByTagName("meta-data").elements()
            .any { it.androidAttr("name") == "android.app.shortcuts" && it.androidAttr("resource") == "@xml/shortcuts" }
        assertTrue("CALL_BOT intent filter", hasCallFilter)
        assertTrue("android.app.shortcuts metadata", hasShortcutsMeta)
    }

    @Test
    fun `shortcuts xml declares the CREATE_CALL Assistant capability`() {
        val doc = parseXml("res/xml/shortcuts.xml")
        val capability = doc.getElementsByTagName("capability").elements()
            .firstOrNull { it.androidAttr("name") == "actions.intent.CREATE_CALL" }
        assertNotNull("CREATE_CALL capability in shortcuts.xml", capability)
        val intent = capability!!.getElementsByTagName("intent").elements().first()
        assertEquals(CallBotAction.ACTION_CALL_BOT, intent.androidAttr("action"))
        assertEquals("app.conduit.android.MainActivity", intent.androidAttr("targetClass"))

        val byName = intent.getElementsByTagName("parameter").elements()
            .associate { it.androidAttr("name") to it.androidAttr("key") }
        assertEquals(mapOf(CallBotAction.PARAM_PARTICIPANT_NAME to CallBotAction.EXTRA_PROFILE), byName)
        assertEquals("app.conduit.android", intent.androidAttr("targetPackage"))

        val debugDoc = parseXml("../debug/res/xml/shortcuts.xml")
        val debugCapability = debugDoc.getElementsByTagName("capability").elements()
            .firstOrNull { it.androidAttr("name") == "actions.intent.CREATE_CALL" }
        assertNotNull("CREATE_CALL capability in debug shortcuts.xml", debugCapability)
        val debugIntent = debugCapability!!.getElementsByTagName("intent").elements().first()
        assertEquals("app.conduit.android.debug", debugIntent.androidAttr("targetPackage"))
    }

    @Test
    fun `an active in-app voice session blocks a second Call a Bot action`() = runTest {
        VoiceLaunch.active = true
        try {
            val creds = Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default")
            val store = InMemoryCredentialStore().apply { save(creds) }
            val conn = FakeConnection().apply { saved = creds; profilesResult = listOf("default", "furina") }
            val result = CallBotAction.start(
                conn,
                store,
                CallBotRequest("furina"),
                activeCall = { ConduitCallManager.hasActiveCall(context) || VoiceLaunch.active },
            )
            assertEquals(CallBotLaunchResult.AlreadyInCall, result)
            assertEquals("default", conn.savedCredentials()?.profile)
            assertEquals("default", store.load()?.profile)
        } finally {
            VoiceLaunch.active = false
        }
    }

    @Test
    fun `an active phone call blocks starting a Call a Bot action`() = runTest {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            assertTrue(ConduitCallManager.hasActiveCall(context))
            val creds = Credentials(baseUrl = "https://dash.example", mode = AuthMode.Token("t"), profile = "default")
            val store = InMemoryCredentialStore().apply { save(creds) }
            val conn = FakeConnection().apply { saved = creds; profilesResult = listOf("default", "furina") }
            val result = CallBotAction.start(conn, store, CallBotRequest("furina"), activeCall = { ConduitCallManager.hasActiveCall(context) })
            assertEquals(CallBotLaunchResult.AlreadyInCall, result)
            assertEquals("default", conn.savedCredentials()?.profile)
            assertEquals("default", store.load()?.profile)
        } finally {
            audio.mode = AudioManager.MODE_NORMAL
        }
        assertFalse(ConduitCallManager.hasActiveCall(context))
    }

    @Test
    fun `a live Hermes Telecom connection counts as an active call`() {
        val ring = IncomingCalls.Ring(
            call = HermesCallRequest(id = "call_active", kind = null, title = null, sessionIds = emptyList()),
            botName = "Hermes", sessionId = null, profile = null, dashboardId = null, line = null, sentAtMillis = null,
        )
        val connection = ConduitCallConnection(context, ring)
        try {
            assertTrue(ConduitCallManager.hasActiveCall(context))
        } finally {
            connection.endFromVoice()
        }
        assertFalse(ConduitCallManager.hasActiveCall(context))
    }

    private fun parseXml(relativeToMain: String) = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(listOf(File("src/main/$relativeToMain"), File("app/src/main/$relativeToMain")).first { it.isFile })

    private fun NodeList.elements(): List<Element> = (0 until length).mapNotNull { item(it) as? Element }
    private fun Element.androidAttr(name: String): String = getAttributeNS(androidNs, name)
}
