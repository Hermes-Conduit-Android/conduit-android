package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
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
import java.time.Duration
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
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppBluetoothTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing && it !== lastDismissed } ?: null
    private var lastDismissed: AlertDialog? = null
    private val adapter get() = context.getSystemService(BluetoothManager::class.java).adapter
    private val shadowAdapter: ShadowBluetoothAdapter get() = shadowOf(adapter)

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        lastDismissed = null
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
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
        waitUntil { question != null }
        val dialog = question!!
        // The allow button only works once the dialog has been in front.
        val buttonView = dialog.getButton(button)
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(buttonView.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        buttonView.performClick()
        lastDismissed = dialog
    }

    private fun pickItem(index: Int) {
        waitUntil { question != null }
        val dialog = question!!
        val list = dialog.listView
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(list.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        list.performItemClick(list.getChildAt(index), index, index.toLong())
        lastDismissed = dialog
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun ok(reply: JSONObject) = assertTrue(reply.toString(), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun device(address: String, name: String, type: Int = BluetoothDevice.DEVICE_TYPE_LE): BluetoothDevice =
        ShadowBluetoothDevice.newInstance(address).also { shadowOf(it).setName(name); shadowOf(it).setType(type) }

    // ---- helpers

    @Test
    fun uuidsAndDeviceTypesReadBothWays() {
        assertEquals("00002a37-0000-1000-8000-00805f9b34fb", MiniAppBluetooth.uuid("0x2a37").toString())
        assertEquals("00002a37-0000-1000-8000-00805f9b34fb", MiniAppBluetooth.uuid("2A37").toString())
        assertEquals("00001101-0000-1000-8000-00805f9b34fb", MiniAppBluetooth.uuid("00001101-0000-1000-8000-00805F9B34FB").toString())
        val refusal = runCatching { MiniAppBluetooth.uuid("nope") }.exceptionOrNull() as MiniAppRefusal
        assertEquals("Give a UUID, like 0x2a37.", refusal.message)
        assertEquals("classic", MiniAppBluetooth.deviceType(BluetoothDevice.DEVICE_TYPE_CLASSIC))
        assertEquals("le", MiniAppBluetooth.deviceType(BluetoothDevice.DEVICE_TYPE_LE))
        assertEquals("dual", MiniAppBluetooth.deviceType(BluetoothDevice.DEVICE_TYPE_DUAL))
        assertEquals("unknown", MiniAppBluetooth.deviceType(99))
    }

    // ---- paired, pick, permissions

    @Test
    fun pairedDevicesNeedConnectPermissionAndTheYes() {
        shadowAdapter.setBondedDevices(setOf(device("AA:BB:CC:DD:EE:01", "Headphones", BluetoothDevice.DEVICE_TYPE_CLASSIC)))
        val activity = runningApp()
        activity.page("""{"id":"1","device":"bluetoothConnect","options":{"op":"paired"}}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.toString().startsWith("Connect to a Bluetooth device"))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("bluetoothConnect" to false), saved.permissions)

        allow(MiniAppFeature.BLUETOOTH_CONNECT)
        replies.clear()
        activity.page("""{"id":"2","device":"bluetoothConnect","options":{"op":"paired"}}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION,
            shadowOf(activity).lastRequestedPermission.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs nearby devices access for this. You can allow it in Settings.")

        grantAndroid(Manifest.permission.BLUETOOTH_CONNECT)
        replies.clear()
        activity.page("""{"id":"3","device":"bluetoothConnect","options":{"op":"paired"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val items = replies.single().getJSONObject("value").getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals("AA:BB:CC:DD:EE:01", items.getJSONObject(0).getString("id"))
        assertEquals("Headphones", items.getJSONObject(0).getString("name"))
        assertEquals("classic", items.getJSONObject(0).getString("type"))

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.BLUETOOTH_CONNECT, false))
        replies.clear()
        activity.page("""{"id":"4","device":"bluetoothConnect","options":{"op":"paired"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
    }

    @Test
    fun pickShowsTheListAndThenAsksAboutOneDevice() {
        shadowAdapter.setBondedDevices(
            setOf(
                device("AA:BB:CC:DD:EE:01", "Headphones", BluetoothDevice.DEVICE_TYPE_CLASSIC),
                device("AA:BB:CC:DD:EE:02", "Scale"),
            ),
        )
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_CONNECT)
        grantAndroid(Manifest.permission.BLUETOOTH_CONNECT)
        activity.page("""{"id":"1","device":"bluetoothConnect","options":{"op":"pick"}}""")
        waitUntil { question != null }
        val dialog = question!!
        assertEquals("Choose a device for “Timer”", shadowOf(dialog).title.toString())
        assertFalse(dialog.listView.isEnabled)
        // The order comes from a set, so pick by the name shown.
        val names = List(dialog.listView.adapter.count) { dialog.listView.adapter.getItem(it).toString() }
        assertTrue(names.containsAll(listOf("Headphones", "Scale")))
        pickItem(names.indexOf("Scale"))
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("AA:BB:CC:DD:EE:02", replies.single().getJSONObject("value").getString("id"))
        assertEquals("Scale", replies.single().getJSONObject("value").getString("name"))

        replies.clear()
        activity.page("""{"id":"2","device":"bluetoothConnect","options":{"op":"services","id":"AA:BB:CC:DD:EE:01"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Pick that device first.")

        replies.clear()
        activity.page("""{"id":"3","device":"bluetoothConnect","options":{"op":"pick","id":"AA:BB:CC:DD:EE:01"}}""")
        waitUntil { question != null }
        assertEquals(
            "Allow “Timer” to connect to Headphones?",
            shadowOf(question!!).title.toString(),
        )
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Cancelled")

        replies.clear()
        activity.page("""{"id":"4","device":"bluetoothConnect","options":{"op":"pick","id":"AA:BB:CC:DD:EE:01"}}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("AA:BB:CC:DD:EE:01", replies.single().getJSONObject("value").getString("id"))
        assertEquals("Headphones", replies.single().getJSONObject("value").getString("name"))
    }

    @Test
    fun pickWithNoDevicesSaysToLookFirst() {
        shadowAdapter.setBondedDevices(emptySet())
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_CONNECT)
        grantAndroid(Manifest.permission.BLUETOOTH_CONNECT)
        activity.page("""{"id":"1","device":"bluetoothConnect","options":{"op":"pick"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "No Bluetooth devices found yet. Look for devices first, or pair one in your phone's Bluetooth settings.")
    }

    @Test
    fun badAddressAndUnknownOptionsAreRefused() {
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_CONNECT)
        grantAndroid(Manifest.permission.BLUETOOTH_CONNECT)
        activity.page("""{"id":"1","device":"bluetoothConnect","options":{"op":"pick","id":"nope"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the address of a Bluetooth device, like aa:bb:cc:dd:ee:ff.")
        replies.clear()
        activity.page("""{"id":"2","device":"bluetoothConnect","options":{"op":"bogus"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Ask to pick, paired, pair, services, read, write, disconnect or classic.")
        replies.clear()
        activity.page("""{"id":"3","device":"bluetoothConnect","options":{"op":"services"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Pick a Bluetooth device first.")
        replies.clear()
        activity.page("""{"id":"4","device":"bluetoothConnect","options":{"op":"read","service":"0x2a37","characteristic":"0x2a38"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Pick a Bluetooth device first.")
    }

    // ---- scanning and advertising

    @Test
    fun scanAsksThenRunsUntilStopped() {
        shadowAdapter.setEnabled(true)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"bluetoothScan"}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.toString().startsWith("Look for nearby Bluetooth devices"))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        assertEquals(
            setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet(),
        )
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION,
            shadowOf(activity).lastRequestedPermission.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs nearby devices access for this. You can allow it in Settings.")

        grantAndroid(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        replies.clear()
        activity.page("""{"id":"2","device":"bluetoothScan"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getBoolean("stops"))
        val scanner = adapter.bluetoothLeScanner
        assertNotNull(scanner)
        waitUntil { shadowOf(scanner).activeScans.isNotEmpty() }
        activity.page("""{"stop":"2"}""")
        waitUntil { shadowOf(scanner).activeScans.isEmpty() }
    }

    @Test
    fun scanWithBluetoothOffSaysSo() {
        shadowAdapter.setEnabled(false)
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_SCAN)
        grantAndroid(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        activity.page("""{"id":"1","device":"bluetoothScan"}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertEquals("Turn Bluetooth on, then try again.", replies.last().getJSONObject("event").getString("error"))
    }

    @Test
    fun advertiseStartsAndStops() {
        if (adapter.bluetoothLeAdvertiser == null) return // no advertiser on this shadow: nothing to try
        shadowAdapter.setEnabled(true)
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_ADVERTISE)
        grantAndroid(Manifest.permission.BLUETOOTH_ADVERTISE)
        activity.page("""{"id":"1","device":"bluetoothAdvertise","options":{"name":"Timer"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.first())
        assertTrue(replies.first().getBoolean("stops"))
        val event = replies.last().getJSONObject("event")
        assertEquals(event.toString(), true, event.optBoolean("advertising"))
        replies.clear()
        activity.page("""{"stop":"1"}""")
        activity.page("""{"id":"2","device":"bluetoothAdvertise","options":{"services":["nope"]}}""")
        waitUntil { replies.size == 2 }
        assertEquals("Give a UUID, like 0x2a37.", replies.last().getJSONObject("event").getString("error"))
    }

    // ---- phones without Bluetooth, and the gate

    @Test
    fun aPhoneWithoutBluetoothIsToldSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH, false)
        val activity = runningApp()
        val lacking = MiniAppDevice.lacking(activity)
        assertTrue(lacking.containsAll(listOf(
            MiniAppFeature.BLUETOOTH_SCAN, MiniAppFeature.BLUETOOTH_CONNECT,
            MiniAppFeature.BLUETOOTH_NOTIFY, MiniAppFeature.BLUETOOTH_ADVERTISE,
        )))
        allow(MiniAppFeature.BLUETOOTH_SCAN)
        activity.page("""{"id":"1","device":"bluetoothScan"}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no Bluetooth")
        replies.clear()
        activity.page("""{"id":"2","device":"bluetoothConnect","options":{"op":"paired"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no Bluetooth")
    }

    @Test
    fun wrongOriginIframeAndARemovedAppGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.BLUETOOTH_CONNECT)
        grantAndroid(Manifest.permission.BLUETOOTH_CONNECT)
        val call = """{"id":"1","device":"bluetoothConnect","options":{"op":"paired"}}"""
        activity.page(call, top = false)
        activity.page(call, from = "https://example.com")
        activity.page("""{"id":"2","device":"bluetoothConnect","options":{"op":"paired"}}""")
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
