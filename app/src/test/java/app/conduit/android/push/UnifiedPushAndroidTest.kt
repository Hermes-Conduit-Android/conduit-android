package app.conduit.android.push

import android.app.Application
import android.app.BroadcastOptions
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Bundle
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Robolectric verification of the UnifiedPush Android manifest entries,
 * distributor discovery, API 34+ `BroadcastOptions` identity sharing, AND_2
 * fallback `PendingIntent`, `MESSAGE_ACK`, `REGISTRATION_FAILED` handling,
 * `UnifiedPushRaiseService`, and RFC 8291 `aes128gcm` broadcast decryption.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UnifiedPushAndroidTest {

    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    private class CapturingBroadcastContext(base: Context) : ContextWrapper(base) {
        data class SentBroadcast(
            val intent: Intent,
            val permission: String?,
            val options: Bundle?,
        )

        val broadcasts = mutableListOf<SentBroadcast>()

        override fun sendBroadcast(intent: Intent) {
            broadcasts += SentBroadcast(intent, null, null)
            super.sendBroadcast(intent)
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
            broadcasts += SentBroadcast(intent, receiverPermission, null)
            super.sendBroadcast(intent, receiverPermission)
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) {
            broadcasts += SentBroadcast(intent, receiverPermission, options)
            super.sendBroadcast(intent, receiverPermission, options)
        }
    }

    @Test
    fun manifestDeclaresExactUnifiedPushQueriesReceiverAndRaiseService() {
        val pm = app.packageManager

        // 1. Verify <queries> in source AndroidManifest.xml uses exact spec action (no ACTION_ prefix).
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifestFile)
        val queriesNodes = doc.getElementsByTagName("queries")
        assertTrue("AndroidManifest.xml must declare <queries>", queriesNodes.length == 1)
        val queriedActions = mutableSetOf<String>()
        val actionNodes = doc.getElementsByTagName("action")
        for (i in 0 until actionNodes.length) {
            val node = actionNodes.item(i)
            var parent = node.parentNode
            var insideQueries = false
            while (parent != null) {
                if (parent.nodeName == "queries") {
                    insideQueries = true
                    break
                }
                parent = parent.parentNode
            }
            if (insideQueries) {
                val name = node.attributes.getNamedItemNS("http://schemas.android.com/apk/res/android", "name")?.nodeValue
                if (name != null) queriedActions += name
            }
        }
        assertTrue(
            "Expected <queries> to include org.unifiedpush.android.distributor.REGISTER",
            "org.unifiedpush.android.distributor.REGISTER" in queriedActions,
        )
        assertFalse(
            "<queries> must not use broken ACTION_REGISTER string",
            "org.unifiedpush.android.distributor.ACTION_REGISTER" in queriedActions,
        )

        // 2. Verify UnifiedPushReceiver resolves exact literal connector actions and is exported.
        val expectedConnectorActions = listOf(
            "org.unifiedpush.android.connector.NEW_ENDPOINT",
            "org.unifiedpush.android.connector.MESSAGE",
            "org.unifiedpush.android.connector.REGISTRATION_FAILED",
            "org.unifiedpush.android.connector.UNREGISTERED",
        )
        for (action in expectedConnectorActions) {
            val matches = pm.queryBroadcastReceivers(
                Intent(action).setPackage(app.packageName),
                PackageManager.ResolveInfoFlags.of(0L),
            )
            val receiver = matches.firstOrNull {
                it.activityInfo?.name == UnifiedPushReceiver::class.java.name
            }
            assertNotNull("UnifiedPushReceiver must match $action", receiver)
            assertTrue("UnifiedPushReceiver must be exported", receiver!!.activityInfo.exported)
        }

        // Old broken ACTION_* actions must NOT match UnifiedPushReceiver.
        val brokenActions = listOf(
            "org.unifiedpush.android.connector.ACTION_NEW_ENDPOINT",
            "org.unifiedpush.android.connector.ACTION_MESSAGE",
            "org.unifiedpush.android.connector.ACTION_REGISTRATION_FAILED",
            "org.unifiedpush.android.connector.ACTION_UNREGISTERED",
        )
        for (broken in brokenActions) {
            val matches = pm.queryBroadcastReceivers(
                Intent(broken).setPackage(app.packageName),
                PackageManager.ResolveInfoFlags.of(0L),
            )
            assertTrue("UnifiedPushReceiver must not match broken action $broken", matches.isEmpty())
        }

        // 3. Verify UnifiedPushRaiseService resolves RAISE_TO_FOREGROUND, is exported, and binds cleanly.
        val raiseIntent = Intent("org.unifiedpush.android.connector.RAISE_TO_FOREGROUND")
            .setPackage(app.packageName)
        val services = pm.queryIntentServices(raiseIntent, PackageManager.ResolveInfoFlags.of(0L))
        val raiseServiceInfo = services.firstOrNull {
            it.serviceInfo?.name == UnifiedPushRaiseService::class.java.name
        }
        assertNotNull("UnifiedPushRaiseService must match RAISE_TO_FOREGROUND", raiseServiceInfo)
        assertTrue("UnifiedPushRaiseService must be exported", raiseServiceInfo!!.serviceInfo.exported)

        val service = Robolectric.buildService(UnifiedPushRaiseService::class.java).create().get()
        assertNotNull("UnifiedPushRaiseService.onBind must return a Binder", service.onBind(raiseIntent))
    }

    @Test
    fun availableDistributorsFiltersUnexportedExternalReceiversAndSortsByLabel() {
        val shadowPm = shadowOf(app.packageManager)

        fun addDistributor(pkg: String, cls: String, label: String, exported: Boolean) {
            val info = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = pkg
                    name = cls
                    nonLocalizedLabel = label
                    this.exported = exported
                }
                nonLocalizedLabel = label
            }
            @Suppress("DEPRECATION")
            shadowPm.addResolveInfoForIntent(
                Intent("org.unifiedpush.android.distributor.REGISTER"),
                info,
            )
        }

        addDistributor("org.unifiedpush.distributor.sunup", "org.unifiedpush.distributor.sunup.RegisterReceiver", "Sunup", exported = true)
        addDistributor("io.heckel.ntfy", "io.heckel.ntfy.up.BroadcastReceiver", "ntfy", exported = true)
        addDistributor("com.example.private", "com.example.private.HiddenReceiver", "Hidden", exported = false)
        addDistributor(app.packageName, "${app.packageName}.LocalReceiver", "LocalSamePkg", exported = false)

        val connector = UnifiedPushConnector(app, InMemoryPushStore())
        val found = connector.availableDistributors()
        assertEquals(
            listOf(
                UnifiedPushDistributor(app.packageName, "LocalSamePkg"),
                UnifiedPushDistributor("io.heckel.ntfy", "ntfy"),
                UnifiedPushDistributor("org.unifiedpush.distributor.sunup", "Sunup"),
            ),
            found,
        )
    }

    @Test
    fun registerAndUnregisterOnApi34PlusShareIdentityAndSendSpecExtras() {
        assertTrue("Expected SDK >= 34 for this test", Build.VERSION.SDK_INT >= 34)
        val ctx = CapturingBroadcastContext(app)
        val store = InMemoryPushStore()
        val connector = UnifiedPushConnector(ctx, store)

        assertTrue(connector.register("org.unifiedpush.distributor.sunup"))
        assertEquals(1, ctx.broadcasts.size)

        val reg = ctx.broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.REGISTER", reg.intent.action)
        assertEquals("org.unifiedpush.distributor.sunup", reg.intent.`package`)
        assertEquals(store.unifiedPushToken, reg.intent.getStringExtra("token"))
        assertEquals(app.packageName, reg.intent.getStringExtra("application"))
        assertArrayEquals(
            arrayOf("org.unifiedpush.android.distributor.feature.BYTES_MESSAGE"),
            reg.intent.getStringArrayExtra("features"),
        )
        assertNotNull("Expected non-null PendingIntent extra", reg.intent.getParcelableExtra("pi", PendingIntent::class.java))
        assertNotNull("Expected BroadcastOptions bundle on API 34+", reg.options)
        assertTrue(
            "Expected BroadcastOptions to enable identity sharing",
            BroadcastOptions.fromBundle(reg.options!!).isShareIdentityEnabled,
        )

        connector.unregister()
        assertEquals(2, ctx.broadcasts.size)
        val unreg = ctx.broadcasts[1]
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", unreg.intent.action)
        assertEquals("org.unifiedpush.distributor.sunup", unreg.intent.`package`)
        assertEquals(store.unifiedPushToken, unreg.intent.getStringExtra("token"))
        assertEquals(app.packageName, unreg.intent.getStringExtra("application"))
        assertNotNull("Expected BroadcastOptions bundle on UNREGISTER for API 34+", unreg.options)
        assertTrue(
            "Expected BroadcastOptions on UNREGISTER to enable identity sharing",
            BroadcastOptions.fromBundle(unreg.options!!).isShareIdentityEnabled,
        )
    }

    @Test
    fun registerOnApiBelow34UsesPlainBroadcastWithDummyAppPendingIntent() {
        val ctx = CapturingBroadcastContext(app)
        val store = InMemoryPushStore()
        val connector = UnifiedPushConnector(ctx, store, sdkInt = android.os.Build.VERSION_CODES.TIRAMISU)

        assertTrue(connector.register("io.heckel.ntfy"))
        assertEquals(1, ctx.broadcasts.size)
        val reg = ctx.broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.REGISTER", reg.intent.action)
        assertNull("API < 34 must not pass BroadcastOptions", reg.options)
        @Suppress("DEPRECATION")
        val pi = reg.intent.getParcelableExtra<PendingIntent>("pi")
        assertNotNull("API < 34 must include EXTRA_PI", pi)
        assertEquals("org.unifiedpush.dummy_app", shadowOf(pi).savedIntent.action)
    }

    @Test
    fun receiverSendsMessageAckDecryptsAes128GcmAndHandlesRegistrationFailedPerSpec() {
        val ctx = CapturingBroadcastContext(app)
        val rfcKeys = rfc8291TestKeyPair()
        val encryptedEnvelope = NotificationE2E.base64UrlDecoded(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
                "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_e3ctUG771d0We" +
                "6fVbu1VMvz__97pZD9uRsSIHw675X_jaHGJhKGvIWwThjFONglQdFqdCoy22hqd6" +
                "tc2KdSSsi3K3ytYATrWQLaksWDhd9_h3nGRYpqMH_pBGPBt_RMVuql3ETGgi8XkS" +
                "Y4d5gg3ieiErxqIWT5KGmHASKoomcdn_PdVc8LXrXwf5DOhlepLUizAC4VhKo148" +
                "VDaHK4qxADOcQtmX8nARoxus6wA9jzPdaymjHfjEf-eZYrbEIDdy4Nkl0Uw2Wsgwjw",
        )!!

        val store = InMemoryPushStore().apply {
            unifiedPushDistributor = "org.unifiedpush.distributor.sunup"
            unifiedPushToken = "tok-initial"
            unifiedPushWebPushKeys = rfcKeys
        }
        val receiver = UnifiedPushReceiver()

        // 1. REGISTRATION_FAILED before any endpoint is received clears token so next register mints a fresh one.
        val failedReasons = mutableListOf<String?>()
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.REGISTRATION_FAILED").apply {
                putExtra("token", "tok-initial")
                putExtra("reason", "NETWORK")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = { reason ->
                failedReasons += reason
                store.unifiedPushToken = null
            },
            onTokenChallenge = {},
            onMessage = { _, _ -> },
        )
        assertEquals(listOf("NETWORK"), failedReasons)
        assertNull(store.unifiedPushToken)

        // Re-registering generates a fresh token distinct from tok-initial.
        val connector = UnifiedPushConnector(ctx, store)
        assertTrue(connector.register("org.unifiedpush.distributor.sunup"))
        val freshToken = store.unifiedPushToken
        assertNotNull(freshToken)
        assertNotEquals("tok-initial", freshToken)
        ctx.broadcasts.clear()

        // 2. NEW_ENDPOINT with non-blank id sends MESSAGE_ACK and records endpoint.
        val endpoints = mutableListOf<String>()
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.NEW_ENDPOINT").apply {
                putExtra("token", freshToken)
                putExtra("endpoint", "https://updates.push.services.mozilla.com/wpush/v1/abc")
                putExtra("id", "ep-msg-1")
            },
            store = store,
            onEndpoint = { ep ->
                endpoints += ep
                store.unifiedPushEndpoint = ep
            },
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { _, _ -> },
        )
        assertEquals(listOf("https://updates.push.services.mozilla.com/wpush/v1/abc"), endpoints)
        assertEquals(1, ctx.broadcasts.size)
        val epAck = ctx.broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.MESSAGE_ACK", epAck.intent.action)
        assertEquals("org.unifiedpush.distributor.sunup", epAck.intent.`package`)
        assertEquals(freshToken, epAck.intent.getStringExtra("token"))
        assertEquals("ep-msg-1", epAck.intent.getStringExtra("id"))
        assertNotNull(epAck.options)
        ctx.broadcasts.clear()

        // 3. REGISTRATION_FAILED AFTER endpoint was already received is ignored per AND_3.0.0.
        var lateFailureCalled = false
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.REGISTRATION_FAILED").apply {
                putExtra("token", freshToken)
                putExtra("reason", "INTERNAL_ERROR")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = { lateFailureCalled = true },
            onTokenChallenge = {},
            onMessage = { _, _ -> },
        )
        assertFalse("Late REGISTRATION_FAILED must be ignored once endpoint exists", lateFailureCalled)
        assertEquals(freshToken, store.unifiedPushToken)

        // 4. MESSAGE with aes128gcm bytesMessage + non-blank id decrypts and sends MESSAGE_ACK.
        val messages = mutableListOf<Pair<JsonObject, String?>>()
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", freshToken)
                putExtra("bytesMessage", encryptedEnvelope)
                putExtra("id", "push-msg-99")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { payload, collapseId -> messages += payload to collapseId },
        )
        assertEquals(1, messages.size)
        assertEquals("push-msg-99", messages[0].second)
        assertEquals("response.ready", messages[0].first["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(1, ctx.broadcasts.size)
        val msgAck = ctx.broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.MESSAGE_ACK", msgAck.intent.action)
        assertEquals(freshToken, msgAck.intent.getStringExtra("token"))
        assertEquals("push-msg-99", msgAck.intent.getStringExtra("id"))
        ctx.broadcasts.clear()

        // 5. MESSAGE without id sends NO MESSAGE_ACK and still supports plaintext JSON fallback.
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", freshToken)
                putExtra("bytesMessage", """{"conduit":{"type":"turn.failed"}}""".toByteArray(Charsets.UTF_8))
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { payload, collapseId -> messages += payload to collapseId },
        )
        assertEquals(2, messages.size)
        assertEquals("turn.failed", messages[1].first["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue("No MESSAGE_ACK should be sent when id extra is absent", ctx.broadcasts.isEmpty())
    }

    @Test
    fun distributorSwitchingSpoofedBroadcastsEncryptedChallengesAndMalformedAckWorkSafely() {
        val ctx = CapturingBroadcastContext(app)
        val rfcKeys = rfc8291TestKeyPair()
        val encryptedChallengeWire = NotificationE2E.base64UrlDecoded(
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
                "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_e3ctUG771d0We" +
                "6fVbu1VMvz__97haBN2A_WxRgKzxQvjeXDQmQjSLS02wzRDBhE4QG9oM7g62hJR2" +
                "_cqUdiziv2L7hYRjUYuNPfkcGx1K3b1nlUBXk7g0qoBPQURbVfYw9h3-T1sl0yxZ" +
                "cvR2sArSKzVoio0KWNjjznpPPN1yJsuzb5xG__a8QRaoGbViUo8NpZvnWMLoU01149AI",
        )!!

        val store = InMemoryPushStore().apply {
            unifiedPushWebPushKeys = rfcKeys
        }
        val connector = UnifiedPushConnector(ctx, store)
        val receiver = UnifiedPushReceiver()

        // 1. unregister() without a token must NOT broadcast UNREGISTER.
        store.unifiedPushDistributor = "io.heckel.ntfy"
        store.unifiedPushToken = null
        connector.unregister()
        assertTrue("UNREGISTER must not be sent without a token", ctx.broadcasts.isEmpty())

        // 2. Register distA, record endpoint, then switch to distB.
        assertTrue(connector.register("io.heckel.ntfy"))
        val tokenA = store.unifiedPushToken!!
        store.unifiedPushEndpoint = "https://ntfy.sh/topic-a"
        ctx.broadcasts.clear()

        assertTrue(connector.register("org.unifiedpush.distributor.sunup"))
        assertEquals(2, ctx.broadcasts.size)
        val unregA = ctx.broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", unregA.intent.action)
        assertEquals("io.heckel.ntfy", unregA.intent.`package`)
        assertEquals(tokenA, unregA.intent.getStringExtra("token"))

        val regB = ctx.broadcasts[1]
        assertEquals("org.unifiedpush.android.distributor.REGISTER", regB.intent.action)
        assertEquals("org.unifiedpush.distributor.sunup", regB.intent.`package`)
        val tokenB = store.unifiedPushToken!!
        assertNotEquals(tokenA, tokenB)
        assertNull("Switching distributor must clear previous endpoint", store.unifiedPushEndpoint)
        ctx.broadcasts.clear()

        // Late UNREGISTERED from distA carrying old tokenA must be ignored.
        var unregCalled = false
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.UNREGISTERED").apply {
                putExtra("token", tokenA)
            },
            store = store,
            onEndpoint = {},
            onUnregistered = { unregCalled = true },
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { _, _ -> },
        )
        assertFalse("Late UNREGISTERED for old distributor token must be ignored", unregCalled)

        // 3. Spoofed broadcast with wrong token or without configured distributor is ignored with NO MESSAGE_ACK.
        var msgCalled = false
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", "wrong-token")
                putExtra("bytesMessage", """{"conduit":{"type":"response.ready"}}""".toByteArray())
                putExtra("id", "spoof-1")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { _, _ -> msgCalled = true },
        )
        assertFalse(msgCalled)
        assertTrue("Wrong token must not send MESSAGE_ACK", ctx.broadcasts.isEmpty())

        val noDistStore = InMemoryPushStore().apply { unifiedPushToken = tokenB }
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", tokenB)
                putExtra("bytesMessage", """{"conduit":{"type":"response.ready"}}""".toByteArray())
                putExtra("id", "spoof-2")
            },
            store = noDistStore,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { _, _ -> msgCalled = true },
        )
        assertFalse(msgCalled)
        assertTrue("Missing distributor must not send MESSAGE_ACK", ctx.broadcasts.isEmpty())

        // 4. aes128gcm-encrypted token_proof challenge routes to onTokenChallenge + sends MESSAGE_ACK without invoking onMessage.
        val challenges = mutableListOf<String>()
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", tokenB)
                putExtra("bytesMessage", encryptedChallengeWire)
                putExtra("id", "ch-ack-1")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = { challenges += it },
            onMessage = { _, _ -> msgCalled = true },
        )
        assertEquals(listOf("AbC123_-AbC123_-AbC123_-AbC123_-AbC123_-AbC"), challenges)
        assertFalse("Token challenge must not invoke onMessage", msgCalled)
        assertEquals(1, ctx.broadcasts.size)
        assertEquals("org.unifiedpush.android.distributor.MESSAGE_ACK", ctx.broadcasts[0].intent.action)
        assertEquals("ch-ack-1", ctx.broadcasts[0].intent.getStringExtra("id"))
        ctx.broadcasts.clear()

        // 5. Malformed ACTION_MESSAGE with valid token + id still sends MESSAGE_ACK so distributor doesn't drop endpoint.
        receiver.handleBroadcast(
            context = ctx,
            intent = Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", tokenB)
                putExtra("bytesMessage", "not-valid-json-or-ciphertext".toByteArray())
                putExtra("id", "bad-msg-7")
            },
            store = store,
            onEndpoint = {},
            onUnregistered = {},
            onRegistrationFailed = {},
            onTokenChallenge = {},
            onMessage = { _, _ -> msgCalled = true },
        )
        assertFalse(msgCalled)
        assertEquals(1, ctx.broadcasts.size)
        assertEquals("org.unifiedpush.android.distributor.MESSAGE_ACK", ctx.broadcasts[0].intent.action)
        assertEquals("bad-msg-7", ctx.broadcasts[0].intent.getStringExtra("id"))
        assertEquals(tokenB, ctx.broadcasts[0].intent.getStringExtra("token"))
    }
}
