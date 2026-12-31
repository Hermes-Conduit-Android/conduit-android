package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Looper
import app.conduit.android.ConduitApp
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.File
import java.net.InetAddress
import java.time.Duration
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowWifiInfo
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppWifiTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val wifiManager get() = context.getSystemService(WifiManager::class.java)
    private val shadowWifi get() = shadowOf(wifiManager)

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI, true)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_DIRECT, true)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CONSUMER_IR, true)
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

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun ok(reply: JSONObject) = assertTrue(reply.optString("text", reply.toString()), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun scan(ssid: String, level: Int, capabilities: String): ScanResult =
        Shadow.newInstanceOf(ScanResult::class.java).also {
            it.SSID = ssid
            it.BSSID = "11:22:33:44:55:66"
            it.level = level
            it.frequency = 2437
            it.capabilities = capabilities
        }

    private fun connectedInfo(): WifiInfo {
        val info = ShadowWifiInfo.newInstance()
        val shadow = Shadow.extract<ShadowWifiInfo>(info)
        shadow.setSSID("Home Wi-Fi")
        shadow.setBSSID("aa:bb:cc:dd:ee:ff")
        shadow.setRssi(-50)
        shadow.setFrequency(2412)
        shadow.setLinkSpeed(72)
        shadow.setNetworkId(1)
        shadow.setInetAddress(InetAddress.getByName("192.168.1.20"))
        return info
    }

    // ---- Wi-Fi

    @Test
    fun wifiAsksThenListsNetworksAndTheConnectedOne() {
        shadowWifi.setScanResults(
            listOf(
                scan("Home Wi-Fi", -45, "[WPA2-PSK-CCMP][ESS]"),
                scan("Cafe", -70, "[ESS]"),
                scan("", -30, "[ESS]"),
            ),
        )
        shadowWifi.setConnectionInfo(connectedInfo())
        val activity = runningApp()
        activity.page("""{"id":"1","device":"wifi","options":{"op":"scan"}}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.toString().startsWith("See the Wi-Fi networks nearby"))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(
            listOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            asked.requestedPermissions.toList(),
        )
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION,
            asked.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs nearby devices and location access for this. You can allow it in Settings.")
        assertEquals(mapOf("wifi" to true), saved.permissions)

        grantAndroid(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        replies.clear()
        activity.page("""{"id":"2","device":"wifi","options":{"op":"scan"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val items = replies.single().getJSONObject("value").getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("Home Wi-Fi", items.getJSONObject(0).getString("ssid"))
        assertEquals(4, items.getJSONObject(0).getInt("signal"))
        assertTrue(items.getJSONObject(0).getBoolean("secured"))
        assertEquals("Cafe", items.getJSONObject(1).getString("ssid"))
        assertFalse(items.getJSONObject(1).getBoolean("secured"))

        replies.clear()
        activity.page("""{"id":"3","device":"wifi","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val connected = replies.single().getJSONObject("value").getJSONObject("connected")
        assertEquals("Home Wi-Fi", connected.getString("ssid"))
        assertEquals("aa:bb:cc:dd:ee:ff", connected.getString("bssid"))
        assertEquals("192.168.1.20", connected.getString("ip"))
        assertEquals(4, connected.getInt("signal"))
    }

    @Test
    fun aRefusalLeavesTheAppWorking() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"wifi","options":{"op":"state"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        replies.clear()
        activity.page("""{"id":"2","device":"wifi","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        assertNull(question)
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
    }

    // ---- Wi-Fi Direct

    @Test
    fun wifiDirectAsksAndChecksItsOptions() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"wifiDirect","options":{"op":"state"}}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.toString().startsWith("Find and join nearby devices with Wi-Fi Direct"))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("wifiDirect" to false), saved.permissions)

        allow(MiniAppFeature.WIFI_DIRECT)
        grantAndroid(Manifest.permission.NEARBY_WIFI_DEVICES)
        replies.clear()
        activity.page("""{"id":"2","device":"wifiDirect","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getJSONObject("value").has("enabled"))

        replies.clear()
        activity.page("""{"id":"3","device":"wifiDirect","options":{"op":"connect","address":"not a mac"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the address of a nearby device, like aa:bb:cc:dd:ee:ff.")

        replies.clear()
        activity.page("""{"id":"4","device":"wifiDirect","options":{"op":"bogus"}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
    }

    @Test
    fun wifiDirectMapsPeersAndGroups() {
        val device = WifiP2pDevice().apply {
            deviceName = "TV"
            deviceAddress = "aa:bb:cc:dd:ee:ff"
            status = WifiP2pDevice.AVAILABLE
        }
        assertEquals(
            """{"name":"TV","address":"aa:bb:cc:dd:ee:ff","status":"available"}""",
            MiniAppWifi.peer(device).toString(),
        )
        assertEquals("invited", MiniAppWifi.peer(device.apply { status = WifiP2pDevice.INVITED }).getString("status"))
        assertEquals("connected", MiniAppWifi.peer(device.apply { status = WifiP2pDevice.CONNECTED }).getString("status"))
        assertEquals("unknown", MiniAppWifi.peer(device.apply { status = 99 }).getString("status"))
        assertEquals("""{"exists":false}""", MiniAppWifi.groupJson(null).toString())
    }

    @Test
    fun aPhoneWithoutWifiDirectIsToldSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_DIRECT, false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.WIFI_DIRECT in MiniAppDevice.lacking(activity))
        assertFalse(MiniAppFeature.WIFI in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.WIFI_DIRECT)
        grantAndroid(Manifest.permission.NEARBY_WIFI_DEVICES)
        activity.page("""{"id":"1","device":"wifiDirect","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't use Wi-Fi Direct")
    }

    // ---- Suggestions

    @Test
    fun wifiSuggestAddsListsAndRefusesBadDetails() {
        shadowWifi.setAddNetworkSuggestionsResult(WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"wifiSuggest","options":{"op":"add","ssid":"Home","passphrase":"secret-pass"}}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question).message.toString().startsWith("Suggest Wi-Fi networks to join"))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getJSONObject("value").getBoolean("added"))

        replies.clear()
        shadowWifi.setAddNetworkSuggestionsResult(WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE)
        activity.page("""{"id":"2","device":"wifiSuggest","options":{"op":"add","ssid":"Home","passphrase":"secret-pass"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app already suggested that network.")

        replies.clear()
        activity.page("""{"id":"3","device":"wifiSuggest","options":{"op":"add","ssid":"Home","passphrase":"short"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "A Wi-Fi password is 8 to 63 characters.")

        replies.clear()
        activity.page("""{"id":"31","device":"wifiSuggest","options":{"op":"add","ssid":"Home","passphrase":"pässword"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "A Wi-Fi password is 8 to 63 plain letters and numbers.")

        replies.clear()
        activity.page("""{"id":"4","device":"wifiSuggest","options":{"op":"add","ssid":"Home"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the network's password, or say it is open.")

        replies.clear()
        activity.page("""{"id":"5","device":"wifiSuggest","options":{"op":"list"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertNotNull(replies.single().getJSONObject("value").getJSONArray("items"))

        replies.clear()
        activity.page("""{"id":"2","device":"wifiSuggest","options":{"op":"remove","ssid":"Home"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getJSONObject("value").getBoolean("removed"))
    }

    @Test
    fun wifiSuggestKeepsEachMiniAppsSuggestionsApart() {
        val manager = context.getSystemService(WifiManager::class.java)
        shadowWifi.setAddNetworkSuggestionsResult(WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS)
        manager.addNetworkSuggestions(listOf(WifiNetworkSuggestion.Builder().setSsid("Other").build()))
        val activity = runningApp()
        allow(MiniAppFeature.WIFI_SUGGEST)
        activity.page("""{"id":"1","device":"wifiSuggest","options":{"op":"list"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("items").length())
        replies.clear()
        activity.page("""{"id":"2","device":"wifiSuggest","options":{"op":"remove","ssid":"Other"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app hasn't suggested that network.")
    }

    @Test
    fun wifiSuggestRemovesOnlyWhatItSuggested() {
        val activity = runningApp()
        allow(MiniAppFeature.WIFI_SUGGEST)
        activity.page("""{"id":"1","device":"wifiSuggest","options":{"op":"remove","ssid":"Home"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app hasn't suggested that network.")
    }

    @Config(sdk = [28])
    @Test
    fun wifiSuggestNeedsAndroid11() {
        val activity = runningApp()
        assertTrue(MiniAppFeature.WIFI_SUGGEST in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.WIFI_SUGGEST)
        activity.page("""{"id":"1","device":"wifiSuggest","options":{"op":"list"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Suggesting Wi-Fi networks needs Android 11 or newer")
    }

    // ---- Infrared

    @Test
    fun infraredChecksTheSignalBeforeSending() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"ir","options":{"carrierHz":38000,"pattern":[900,450,560]}}""")
        waitUntil { question != null }
        val message = shadowOf(question).message.toString()
        assertTrue(message, message.startsWith("Send infrared signals"))
        assertFalse(message, message.contains("The app can send what it gets to the internet."))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        // Robolectric has no infrared emitter: validated options go on to say so.
        refused(replies.single(), "This phone can't send infrared signals.")

        replies.clear()
        activity.page("""{"id":"2","device":"ir","options":{"carrierHz":100,"pattern":[9000,4500]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give an infrared frequency in hertz, such as 38000.")

        replies.clear()
        activity.page("""{"id":"3","device":"ir","options":{"carrierHz":38000,"pattern":[9000,4500]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give the pattern as on and off times in milliseconds, starting and ending with on.")

        replies.clear()
        activity.page("""{"id":"4","device":"ir","options":{"carrierHz":38000,"pattern":[1500,600,500]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Keep the whole pattern under 2 seconds.")

        replies.clear()
        activity.page("""{"id":"5","device":"ir","options":{"op":"carriers"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("items").length())
    }

    @Test
    fun infraredPatternIsMillisecondsTurnedIntoMicroseconds() {
        assertArrayEquals(
            intArrayOf(900_000, 450_000, 560_000),
            MiniAppInfrared.micros(JSONArray("[900,450,560]")),
        )
        val tooLong = runCatching { MiniAppInfrared.micros(JSONArray("[1500,600,500]")) }.exceptionOrNull() as MiniAppRefusal
        assertEquals("Keep the whole pattern under 2 seconds.", tooLong.message)
        val even = runCatching { MiniAppInfrared.micros(JSONArray("[900,450]")) }.exceptionOrNull() as MiniAppRefusal
        assertEquals("Give the pattern as on and off times in milliseconds, starting and ending with on.", even.message)
        val huge = runCatching { MiniAppInfrared.micros(JSONArray("[2000]")) }.exceptionOrNull() as MiniAppRefusal
        assertEquals("Give the pattern as on and off times in milliseconds, starting and ending with on.", huge.message)
    }

    @Test
    fun aPhoneWithoutAnEmitterIsToldSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CONSUMER_IR, false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.INFRARED in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.INFRARED)
        activity.page("""{"id":"1","device":"ir","options":{"carrierHz":38000,"pattern":[9000,4500]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't send infrared signals")
    }

    // ---- The gate

    @Test
    fun wrongOriginIframeAndARemovedAppGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.WIFI)
        grantAndroid(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val call = """{"id":"1","device":"wifi","options":{"op":"state"}}"""
        activity.page(call, top = false)
        activity.page(call, from = "https://example.com")
        activity.page("""{"id":"2","device":"wifi","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        assertEquals(listOf("2"), replies.map { it.getString("id") })
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        replies.clear()
        activity.page(call, app = old)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
    }
}
