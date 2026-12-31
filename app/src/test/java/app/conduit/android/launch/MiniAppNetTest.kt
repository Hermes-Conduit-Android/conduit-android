package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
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
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowNsdManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppNetTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val cleanup = mutableListOf<() -> Unit>()

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        ShadowNsdManager.reset()
    }

    @After
    fun clean() {
        cleanup.forEach { runCatching { it() } }
        cleanup.clear()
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

    private fun ok(reply: JSONObject) = assertTrue(reply.optString("text", reply.toString()), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun event(reply: JSONObject) = reply.getJSONObject("event")

    private fun listeningPort(): Int =
        replies.first { it.has("event") && event(it).has("listening") }.let { event(it).getInt("listening") }

    // ---- Permission

    @Test
    fun localNetworkAsksOnceAndTheListenerSharesTheAnswer() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"addresses"}}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title.toString())
        val message = shadowOf(question).message.toString()
        assertTrue(message, message.startsWith("Reach devices on your network"))
        assertTrue(message, message.contains("The app can send what it gets to the internet."))
        assertTrue(message, message.contains("It can connect to devices at home or work"))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("localNetwork" to false), saved.permissions)

        // The listening half shares the answer: refused without another question.
        replies.clear()
        activity.page("""{"id":"2","device":"localNetworkWatch","options":{"op":"udp","port":0}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertNull(question)

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.LOCAL_NETWORK, true))
        replies.clear()
        activity.page("""{"id":"3","device":"localNetworkWatch","options":{"op":"udp","port":0}}""")
        waitUntil { replies.any { it.has("event") && event(it).has("listening") } }
        ok(replies.first())
        // One stored answer covers both names, so Settings shows one switch.
        assertEquals(listOf("localNetwork"), MiniAppFeature.entries.filter { it.id in saved.permissions }.map { it.id })
        activity.page("""{"stop":"3"}""")
    }

    // ---- Local network

    @Test
    fun localNetworkReportsAddresses() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"addresses"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val items = replies.single().getJSONObject("value").getJSONArray("items")
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            assertTrue(item.getString("family"), item.getString("family") in listOf("ipv4", "ipv6"))
            assertTrue(item.getString("address").isNotEmpty())
            assertTrue(!item.getString("address").startsWith("127."))
        }
    }

    @Test
    fun localNetworkTcpSendsAndReadsTheAnswer() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        cleanup += { server.close() }
        val served = CountDownLatch(1)
        Thread {
            runCatching {
                server.accept().use { socket ->
                    val got = ByteArray(4)
                    var read = 0
                    while (read < 4) read += socket.getInputStream().read(got, read, 4 - read)
                    assertEquals("ping", String(got))
                    socket.getOutputStream().write("pong".toByteArray())
                    socket.getOutputStream().flush()
                }
            }
            served.countDown()
        }.start()
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"tcp","host":"127.0.0.1","port":${server.localPort},"data":"ping","timeoutMs":3000}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("pong", replies.single().getJSONObject("value").getString("data"))
        assertTrue(served.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun localNetworkTcpReadsBinaryAsBase64() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        cleanup += { server.close() }
        Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(1))
                    socket.getOutputStream().write(byteArrayOf(0xFF.toByte(), 0x00))
                    socket.getOutputStream().flush()
                }
            }
        }.start()
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"tcp","host":"127.0.0.1","port":${server.localPort},"data":"AA==","encoding":"base64","timeoutMs":3000}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("/wA=", replies.single().getJSONObject("value").getString("data"))
    }

    @Test
    fun localNetworkUdpCollectsReplies() {
        val peer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        cleanup += { peer.close() }
        Thread {
            runCatching {
                val buffer = ByteArray(64)
                val packet = DatagramPacket(buffer, buffer.size)
                peer.receive(packet)
                if (String(packet.data, 0, packet.length) == "ping") {
                    val back = "pong".toByteArray()
                    peer.send(DatagramPacket(back, back.size, packet.address, packet.port))
                }
            }
        }.start()
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"udp","host":"127.0.0.1","port":${peer.localPort},"data":"ping","timeoutMs":1500}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val item = replies.single().getJSONObject("value").getJSONArray("items").getJSONObject(0)
        assertEquals("pong", item.getString("data"))
        assertEquals("127.0.0.1", item.getString("from"))
        assertEquals(peer.localPort, item.getInt("port"))
    }

    @Test
    fun localNetworkWatchTcpAcceptsAConnectionAndReplies() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetworkWatch","options":{"op":"tcp","port":0}}""")
        waitUntil { replies.any { it.has("event") && event(it).has("listening") } }
        ok(replies.first())
        val port = listeningPort()
        assertTrue(port > 0)
        Socket("127.0.0.1", port).use { client ->
            client.soTimeout = 4000
            client.getOutputStream().write("hi".toByteArray())
            client.getOutputStream().flush()
            waitUntil { replies.any { it.has("event") && event(it).optString("data") == "hi" } }
            val connection = replies.first { it.has("event") && event(it).has("connection") }.let { event(it).getString("connection") }
            assertEquals("127.0.0.1", event(replies.first { it.has("event") && event(it).has("connection") }).getString("from"))
            replies.clear()
            activity.page("""{"id":"2","device":"localNetwork","options":{"op":"reply","connection":"$connection","data":"ok"}}""")
            waitUntil { replies.any { it.optString("id") == "2" } }
            ok(replies.first { it.optString("id") == "2" })
            val got = ByteArray(2)
            var read = 0
            while (read < 2) read += client.getInputStream().read(got, read, 2 - read)
            assertEquals("ok", String(got))
        }
        // Stopping ends the listener.
        activity.page("""{"stop":"1"}""")
        waitUntil { runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isFailure }
    }

    @Test
    fun localNetworkWatchUdpReportsDatagrams() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetworkWatch","options":{"op":"udp","port":0}}""")
        waitUntil { replies.any { it.has("event") && event(it).has("listening") } }
        val port = listeningPort()
        DatagramSocket().use { sender ->
            sender.soTimeout = 3000
            val data = "hello".toByteArray()
            sender.send(DatagramPacket(data, data.size, InetAddress.getByName("127.0.0.1"), port))
            waitUntil { replies.any { it.has("event") && event(it).optString("data") == "hello" } }
            val got = event(replies.first { it.has("event") && event(it).optString("data") == "hello" })
            assertEquals("127.0.0.1", got.getString("from"))
            assertEquals(sender.localPort, got.getInt("port"))
        }
        activity.page("""{"stop":"1"}""")
        waitUntil { runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isFailure }
    }

    @Test
    fun localNetworkRefusesBadOptions() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        val cases = listOf(
            """{"op":"bogus"}""" to "Ask for addresses, tcp, udp, devices or reply.",
            """{"op":"tcp","host":"","port":80}""" to "Give an address on your network.",
            """{"op":"tcp","host":"127.0.0.1","port":0}""" to "Give a port number from 1 to 65535.",
            """{"op":"udp","host":"127.0.0.1","port":9,"data":""}""" to "Give something to send.",
            """{"op":"tcp","host":"127.0.0.1","port":80,"encoding":"hex"}""" to "Say text or base64 for the data.",
        )
        for ((options, message) in cases) {
            replies.clear()
            activity.page("""{"id":"1","device":"localNetwork","options":$options}""")
            waitUntil { replies.size == 1 }
            refused(replies.single(), message)
        }
        replies.clear()
        activity.page("""{"id":"2","device":"localNetworkWatch","options":{"op":"serial"}}""")
        waitUntil { replies.any { it.has("event") } }
        ok(replies.first())
        assertEquals("Ask to listen on tcp or udp.", event(replies.first { it.has("event") }).getString("error"))
    }

    @Test
    fun localNetworkDevicesRefusesABadServiceTypeAndFindsNothingOnItsOwn() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"devices","type":"printer"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Give a service type like _http._tcp or _airplay._tcp.")
        replies.clear()
        activity.page("""{"id":"2","device":"localNetwork","options":{"op":"devices","type":"_http._tcp.","timeoutMs":500}}""")
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("items").length())
    }

    // ---- The gate

    @Test
    fun takingThePermissionBackStopsAListener() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetworkWatch","options":{"op":"tcp","port":0}}""")
        waitUntil { replies.any { it.has("event") && event(it).has("listening") } }
        val port = listeningPort()
        replies.clear()
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.LOCAL_NETWORK, false))
        waitUntil { runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isFailure }
        waitUntil { replies.any { it.has("id") && !it.optBoolean("ok", true) } }
    }

    @Test
    fun wrongOriginIframeAndARemovedAppGetNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        val call = """{"id":"1","device":"localNetwork","options":{"op":"addresses"}}"""
        activity.page(call, top = false)
        activity.page(call, from = "https://example.com")
        activity.page("""{"id":"2","device":"localNetwork","options":{"op":"addresses"}}""")
        waitUntil { replies.size == 1 }
        assertEquals(listOf("2"), replies.map { it.getString("id") })
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        replies.clear()
        activity.page(call, app = old)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
    }

    @Test
    fun dataIsTextUnlessBase64IsAsked() {
        val bytes = byteArrayOf(0, 1, 2, -1)
        assertEquals("AAEC/w==", MiniAppNet.encode(bytes, MiniAppNet.BASE64))
        assertArrayEquals(bytes, MiniAppNet.decode("AAEC/w==", MiniAppNet.BASE64))
        assertEquals("hi", MiniAppNet.encode("hi".toByteArray(), MiniAppNet.TEXT))
        assertEquals("a", String(MiniAppNet.decode("YQ==", MiniAppNet.BASE64)))
        val bad = runCatching { MiniAppNet.decode("%", MiniAppNet.BASE64) }.exceptionOrNull() as MiniAppRefusal
        assertEquals("That isn't base64 data.", bad.message)
    }

    @Test
    fun malformedBase64IsRefusedBeforeAnySocketOpens() {
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"udp","host":"127.0.0.1","port":9,"data":"%","encoding":"base64"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "That isn't base64 data.")

        // TCP too: no connection is made when the data can't be decoded.
        val listener = java.net.ServerSocket(0)
        cleanup += { runCatching { listener.close() } }
        replies.clear()
        activity.page("""{"id":"2","device":"localNetwork","options":{"op":"tcp","host":"127.0.0.1","port":${listener.localPort},"data":"%","encoding":"base64","timeoutMs":2000}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "That isn't base64 data.")
        listener.soTimeout = 300
        assertFalse("no connection for bad data", runCatching { listener.accept() }.isSuccess)
    }

    @Test
    fun localNetworkUdpStopsAfterSixtyFourReplies() {
        val peer = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        cleanup += { peer.close() }
        Thread {
            runCatching {
                peer.soTimeout = 5000
                val packet = DatagramPacket(ByteArray(64), 64)
                peer.receive(packet)
                val back = ByteArray(100) { 7 }
                repeat(120) {
                    peer.send(DatagramPacket(back, back.size, packet.address, packet.port))
                    Thread.sleep(2)
                }
            }
        }.start()
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"udp","host":"127.0.0.1","port":${peer.localPort},"data":"hi","timeoutMs":5000}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val items = replies.single().getJSONObject("value").getJSONArray("items")
        assertTrue(items.length() in 1..64)
    }

    @Test
    fun leavingClosesAnInFlightTcpCall() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        cleanup += { server.close() }
        val accepted = CountDownLatch(1)
        Thread {
            runCatching { server.accept().use { accepted.countDown(); Thread.sleep(9000) } }
        }.start()
        val activity = runningApp()
        allow(MiniAppFeature.LOCAL_NETWORK)
        activity.page("""{"id":"1","device":"localNetwork","options":{"op":"tcp","host":"127.0.0.1","port":${server.localPort},"data":"ping","timeoutMs":8000}}""")
        val connecting = System.currentTimeMillis() + 5_000
        while (accepted.count > 0L && System.currentTimeMillis() < connecting) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(0L, accepted.count)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        val deadline = System.currentTimeMillis() + 2_000
        while (replies.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(1, replies.size)
        refused(replies.single(), "Open the app, then try again")
    }

    @Test
    fun aPhoneWithoutWifiMissesTheWifiFeatures() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI, false)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CONSUMER_IR, false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.WIFI in MiniAppDevice.lacking(activity))
        assertTrue(MiniAppFeature.WIFI_DIRECT in MiniAppDevice.lacking(activity))
        assertTrue(MiniAppFeature.WIFI_SUGGEST in MiniAppDevice.lacking(activity))
        assertTrue(MiniAppFeature.INFRARED in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.WIFI, MiniAppFeature.INFRARED)
        activity.page("""{"id":"1","device":"wifi","options":{"op":"state"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone has no Wi-Fi")
        replies.clear()
        activity.page("""{"id":"2","device":"ir","options":{"carrierHz":38000,"pattern":[9000,4500]}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't send infrared signals")
    }
}
