package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.net.Uri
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppUsbTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_USB_HOST, true)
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

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun ok(reply: JSONObject) = assertTrue(reply.toString(), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun eventError(reply: JSONObject): String = reply.getJSONObject("event").getString("error")

    // ---- USB

    @Test
    fun usbListsNothingWhenNoDeviceIsPluggedInAndRefusesBadCalls() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"usb","options":{"op":"list"}}""")
        waitUntil { (ShadowDialog.getLatestDialog() as AlertDialog?)?.isShowing == true }
        assertTrue(shadowOf(ShadowDialog.getLatestDialog() as AlertDialog).message.toString().startsWith("Use USB devices"))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(button.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        button.performClick()
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("items").length())

        replies.clear()
        activity.page("""{"id":"2","device":"usb","options":{"op":"open","id":"0000:0000:1"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "That USB device isn't connected.")

        replies.clear()
        activity.page("""{"id":"3","device":"usb","options":{"op":"control","id":"0000:0000:1","requestType":128,"request":6,"value":0,"length":8}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Open the USB device first.")

        replies.clear()
        activity.page("""{"id":"4","device":"usb","options":{"op":"bulk","id":"0000:0000:1","endpoint":1}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Open the USB device first.")

        replies.clear()
        activity.page("""{"id":"5","device":"usb","options":{"op":"bogus"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Ask to list, open, control, bulk or close USB devices.")
    }

    @Test
    fun aPhoneWithoutUsbHostIsToldSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_USB_HOST, false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.USB in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.USB)
        activity.page("""{"id":"1","device":"usb","options":{"op":"list"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't use USB devices")
    }

    @Test
    fun usbNamesReadTheWayPagesExpect() {
        assertEquals("hid", MiniAppUsb.interfaceClass(UsbConstants.USB_CLASS_HID))
        assertEquals("serial", MiniAppUsb.interfaceClass(UsbConstants.USB_CLASS_COMM))
        assertEquals("mass-storage", MiniAppUsb.interfaceClass(UsbConstants.USB_CLASS_MASS_STORAGE))
        assertEquals("vendor", MiniAppUsb.interfaceClass(UsbConstants.USB_CLASS_VENDOR_SPEC))
        assertEquals("class-42", MiniAppUsb.interfaceClass(42))
        assertEquals("bulk", MiniAppUsb.endpointType(UsbConstants.USB_ENDPOINT_XFER_BULK))
        assertEquals("interrupt", MiniAppUsb.endpointType(UsbConstants.USB_ENDPOINT_XFER_INT))
        assertEquals("isochronous", MiniAppUsb.endpointType(UsbConstants.USB_ENDPOINT_XFER_ISOC))
        assertEquals("control", MiniAppUsb.endpointType(UsbConstants.USB_ENDPOINT_XFER_CONTROL))
    }

    // ---- MIDI

    @Test
    fun midiChecksItsInputAndSaysWhenThePhoneHasNoMidi() {
        val activity = runningApp()
        allow(MiniAppFeature.MIDI)
        activity.page("""{"id":"1","device":"midi","options":{"op":"list"}}""")
        waitUntil { replies.size == 1 }
        // Robolectric has no MIDI service: the phone says it can't use MIDI devices.
        refused(replies.single(), "This phone can't use MIDI devices.")

        replies.clear()
        activity.page("""{"id":"2","device":"midi","options":{"op":"send","id":7,"data":[300]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the MIDI bytes as numbers from 0 to 255.")

        replies.clear()
        activity.page("""{"id":"3","device":"midi","options":{"op":"send","data":[144,60,100]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the id of a MIDI device.")

        replies.clear()
        activity.page("""{"id":"4","device":"midi","options":{"op":"send","id":7,"data":[]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the MIDI bytes as numbers from 0 to 255.")

        replies.clear()
        activity.page("""{"id":"5","device":"midi","options":{"op":"send","id":7,"data":[144,60,100]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't use MIDI devices.")

        replies.clear()
        activity.page("""{"id":"6","device":"midi","options":{"op":"close","id":7}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getJSONObject("value").getBoolean("closed"))

        replies.clear()
        activity.page("""{"id":"7","device":"midi","options":{"op":"bogus"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Ask to list, send or close MIDI devices.")
    }

    @Test
    fun midiListenSendsAnErrorWhenItsDeviceIsGone() {
        val activity = runningApp()
        allow(MiniAppFeature.MIDI)
        activity.page("""{"id":"1","device":"midiListen","options":{"id":7}}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertTrue(replies.first().getBoolean("stops"))
        assertEquals("This phone can't use MIDI devices.", eventError(replies.last()))
    }

    @Test
    fun webMidiSysexNeedsTheMidiYes() {
        val activity = runningApp()
        // A Web MIDI sysex request is asked as "Use MIDI devices" like hermes.device.midi.
        activity.page("""{"id":"1","device":"midi","options":{"op":"list"}}""")
        waitUntil { (ShadowDialog.getLatestDialog() as AlertDialog?)?.isShowing == true }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(shadowOf(dialog).message.toString().startsWith("Use MIDI devices"))
        assertFalse(shadowOf(dialog).message.toString().contains("The app can send what it gets to the internet."))
    }

    // ---- the gate

    @Test
    fun wrongOriginIframeAndARemovedAppGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.MIDI)
        val call = """{"id":"1","device":"midi","options":{"op":"list"}}"""
        activity.page(call, top = false)
        activity.page(call, from = "https://example.com")
        activity.page("""{"id":"2","device":"midi","options":{"op":"list"}}""")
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
