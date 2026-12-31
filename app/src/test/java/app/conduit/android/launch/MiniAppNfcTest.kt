package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Looper
import app.conduit.android.ConduitApp
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowNfcAdapter
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppNfcTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val adapter: NfcAdapter get() = NfcAdapter.getDefaultAdapter(context)
    private val shadowAdapter: ShadowNfcAdapter get() = shadowOf(adapter)

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(context)).setEnabled(true)
        MiniAppHce.handler = null
        MiniAppHce.answer = null
    }

    @After
    fun cleanUp() {
        MiniAppHce.handler = null
        MiniAppHce.answer = null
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

    private fun MiniAppActivity.page(message: String, from: String? = null, top: Boolean = true) =
        receive(saved, message, Uri.parse(from ?: MiniAppParse.origin(saved.id, saved.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun answer(button: Int) {
        waitUntil { (ShadowDialog.getLatestDialog() as AlertDialog?)?.isShowing == true }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val buttonView = dialog.getButton(button)
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(buttonView.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        buttonView.performClick()
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun ok(reply: JSONObject) = assertTrue(reply.toString(), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun eventError(reply: JSONObject): String = reply.getJSONObject("event").getString("error")

    // ---- reading and writing tags

    @Test
    fun nfcReadsTheNextTagAndStops() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"nfc","options":{"op":"read"}}""")
        waitUntil { (ShadowDialog.getLatestDialog() as AlertDialog?)?.isShowing == true }
        assertTrue(shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).message.toString().startsWith("Read and write NFC tags"))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getBoolean("stops"))
        waitUntil { shadowAdapter.isInReaderMode }

        shadowAdapter.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
        waitUntil { replies.size == 2 }
        val event = replies.last().getJSONObject("event")
        assertEquals(0, event.getJSONArray("technologies").length())
        assertEquals(0, event.getJSONArray("records").length())

        activity.page("""{"stop":"1"}""")
        waitUntil { !shadowAdapter.isInReaderMode }
    }

    @Test
    fun nfcWritesAWholeRecordAndSaysWhenATagCantBeWritten() {
        val activity = runningApp()
        allow(MiniAppFeature.NFC)
        activity.page("""{"id":"1","device":"nfc","options":{"op":"write","text":"Hello"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        waitUntil { shadowAdapter.isInReaderMode }
        shadowAdapter.dispatchTagDiscovered(ShadowNfcAdapter.createMockTag())
        waitUntil { replies.size == 2 }
        assertEquals("That tag can't be written to.", eventError(replies.last()))

        replies.clear()
        activity.page("""{"id":"2","device":"nfc","options":{"op":"write"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertEquals("Give text, a link or a mime type with data to write.", eventError(replies.last()))
    }

    @Test
    fun nfcWithNfcTurnedOffSaysSo() {
        shadowAdapter.setEnabled(false)
        val activity = runningApp()
        allow(MiniAppFeature.NFC)
        activity.page("""{"id":"1","device":"nfc","options":{"op":"read"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertEquals("Turn NFC on, then try again.", eventError(replies.last()))
    }

    @Test
    fun aPhoneWithoutNfcIsToldSo() {
        ShadowNfcAdapter.setNfcHardwareExists(false)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, false)
        val activity = runningApp()
        val lacking = MiniAppDevice.lacking(activity)
        assertTrue(lacking.containsAll(listOf(MiniAppFeature.NFC, MiniAppFeature.NFC_EMULATE, MiniAppFeature.NFC_REPLY)))
        allow(MiniAppFeature.NFC, MiniAppFeature.NFC_REPLY)
        activity.page("""{"id":"1","device":"nfc","options":{"op":"read"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no NFC")
        replies.clear()
        activity.page("""{"id":"2","device":"nfcReply","options":{"data":"6F00"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no NFC")
        ShadowNfcAdapter.setNfcHardwareExists(true)
    }

    // ---- emulating a card

    @Test
    fun nfcEmulateChecksTheAidsAndRepliesOnlyToAPendingExchange() {
        val activity = runningApp()
        allow(MiniAppFeature.NFC_EMULATE, MiniAppFeature.NFC_REPLY)
        activity.page("""{"id":"1","device":"nfcEmulate","options":{"aids":[]}}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertEquals("Give the AIDs the card answers to, as hex strings.", eventError(replies.last()))

        replies.clear()
        activity.page("""{"id":"2","device":"nfcEmulate","options":{"aids":["abc"]}}""")
        waitUntil { replies.size == 2 }
        assertEquals("AIDs are 10 to 32 hex characters.", eventError(replies.last()))

        replies.clear()
        activity.page("""{"id":"3","device":"nfcReply","options":{"data":"6F00"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "No card reader is waiting for an answer.")

        replies.clear()
        activity.page("""{"id":"4","device":"nfcReply","options":{"id":"a1","data":"6F00"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "No card reader is waiting for an answer.")
    }

    @Test
    fun hceBridgePassesCommandsToTheOpenPageAndBack() {
        val unsupported = MiniAppHce.command(byteArrayOf(0x00, 0xA4.toByte()))!!
        assertEquals(listOf(0x6F.toByte(), 0x00.toByte()), unsupported.toList())
        var asked: String? = null
        var reply: ((String) -> Unit)? = null
        var answered: ByteArray? = null
        MiniAppHce.answer = { answered = it }
        MiniAppHce.handler = { apdu, respond ->
            asked = apdu
            reply = respond
        }
        assertNull(MiniAppHce.command(byteArrayOf(0x00, 0xA4.toByte(), 0x04.toByte())))
        assertEquals("00A404", asked)
        reply!!("9000")
        assertEquals(listOf(0x90.toByte(), 0x00.toByte()), answered!!.toList())
        reply!!("not hex")
        assertEquals(listOf(0x6F.toByte(), 0x00.toByte()), answered!!.toList())
    }

    @Config(sdk = [28])
    @Test
    fun cardEmulationNeedsAndroid12() {
        val activity = runningApp()
        assertTrue(MiniAppFeature.NFC_EMULATE in MiniAppDevice.lacking(activity))
        assertTrue(MiniAppFeature.NFC_REPLY in MiniAppDevice.lacking(activity))
        assertFalse(MiniAppFeature.NFC in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.NFC_EMULATE)
        activity.page("""{"id":"1","device":"nfcEmulate","options":{"aids":["F0010203040506"]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Card emulation needs Android 12 or newer")
    }

    // ---- the gate

    @Test
    fun wrongOriginIframeAndARemovedAppGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.NFC_EMULATE)
        val call = """{"id":"1","device":"nfcReply","options":{"data":"6F00"}}"""
        activity.page(call, top = false)
        activity.page(call, from = "https://example.com")
        activity.page("""{"id":"2","device":"nfcReply","options":{"data":"6F00"}}""")
        waitUntil { replies.size == 1 }
        assertEquals(listOf("2"), replies.map { it.getString("id") })
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        replies.clear()
        activity.receive(old, call, Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
    }
}
