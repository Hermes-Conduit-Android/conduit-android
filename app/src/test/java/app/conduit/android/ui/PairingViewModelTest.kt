package app.conduit.android.ui

import app.conduit.android.data.PulseQuietReason
import app.conduit.android.push.ActivePushTransport
import app.conduit.android.push.E2EStatusSnapshot
import app.conduit.android.push.FirebaseRuntimeConfig
import app.conduit.android.push.NotificationDetail
import app.conduit.android.push.PairedDevice
import app.conduit.android.push.PairedGatewayInfo
import app.conduit.android.push.PairingStatus
import app.conduit.android.push.ProfilePairing
import app.conduit.android.push.PushException
import app.conduit.android.push.PushPairingClient
import app.conduit.android.push.PushTransportPreference
import app.conduit.android.push.PushTransportResolver
import app.conduit.android.push.UnifiedPushDistributor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Settings > Notifications, covering original iOS `NotificationsSettingsDetail`
 * parity plus multi-transport, UnifiedPush, E2EE rotation, paired
 * gateway controls, local test notifications, and Pulse quiet-mode banner.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val profile = "work"

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun device(id: String, main: Boolean = false) =
        PairedDevice(installationId = id, name = null, isMain = main, relayRejected = false)

    private fun gateway(
        id: String,
        installId: String = "inst-$id",
        name: String? = "Pixel 9",
        main: Boolean = false,
        thisDevice: Boolean = false,
    ) = PairedGatewayInfo(
        gatewayId = id,
        installationId = installId,
        deviceName = name,
        isMain = main,
        isThisDevice = thisDevice,
    )

    // --- Existing 8 tests (preserved) ---

    @Test
    fun `pairing pairs the profile and reads the status again`() = runTest {
        val fake = FakeClient(status = PairingStatus(ProfilePairing.Unpaired))
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertEquals(listOf(profile), fake.statusCalls)

        fake.status = PairingStatus(ProfilePairing.ThisDevice, listOf(device("a", main = true)))
        vm.pair()
        advanceUntilIdle()

        assertEquals(listOf(profile), fake.pairCalls)
        assertFalse(vm.state.value.pairing)
        assertNull(vm.state.value.pairingError)
        assertTrue(vm.state.value.outcomeShownFor(profile))
        assertFalse(vm.state.value.outcomeShownFor("default"))
        assertEquals(listOf(profile, profile), fake.statusCalls)
        assertEquals(ProfilePairing.ThisDevice, vm.state.value.pairingStatus)
        assertEquals(listOf(device("a", main = true)), vm.state.value.devices)
    }

    @Test
    fun `a failed pairing shows the exception's message as is`() = runTest {
        val fake = FakeClient().apply { pairError = PushException("The dashboard isn't connected.") }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.pair()
        advanceUntilIdle()

        assertFalse(vm.state.value.pairing)
        assertEquals("The dashboard isn't connected.", vm.state.value.pairingError)
        assertTrue(vm.state.value.outcomeShownFor(profile))
    }

    @Test
    fun `a partially failed pairing reloads the status and keeps the error`() = runTest {
        val fake = FakeClient(status = PairingStatus(ProfilePairing.Unpaired))
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertEquals(listOf(profile), fake.statusCalls)

        fake.pairSideEffect = {
            fake.status = PairingStatus(ProfilePairing.ThisDevice, listOf(device("a", main = true)))
        }
        fake.pairError = PushException("Paired 1 of 2 bots. Failed: bot-b")

        vm.pair()
        advanceUntilIdle()

        assertEquals(listOf(profile), fake.pairCalls)
        assertFalse(vm.state.value.pairing)
        assertEquals("Paired 1 of 2 bots. Failed: bot-b", vm.state.value.pairingError)
        assertEquals(listOf(profile, profile), fake.statusCalls)
        assertEquals(ProfilePairing.ThisDevice, vm.state.value.pairingStatus)
        assertEquals(listOf(device("a", main = true)), vm.state.value.devices)
    }

    @Test
    fun `the Pair button does nothing with notifications off`() = runTest {
        val fake = FakeClient()
        fake.registered.value = false
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertTrue(vm.state.value.pairDisabled)

        vm.pair()
        advanceUntilIdle()

        assertTrue(fake.pairCalls.isEmpty())
        assertTrue(fake.statusCalls.isEmpty())
    }

    @Test
    fun `enable and disable follow isRegistered`() = runTest {
        val fake = FakeClient()
        fake.registered.value = false
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertFalse(vm.state.value.isRegistered)

        vm.enable()
        advanceUntilIdle()
        assertEquals(1, fake.enableCalls)
        assertTrue(vm.state.value.isRegistered)
        assertFalse(vm.state.value.working)
        // Turned on: the status is read.
        assertEquals(listOf(profile), fake.statusCalls)

        vm.disable()
        advanceUntilIdle()
        assertEquals(1, fake.disableCalls)
        assertFalse(vm.state.value.isRegistered)
        assertTrue(vm.state.value.devices.isEmpty())
    }

    @Test
    fun `a failed enable shows its message and a refused permission says denied`() = runTest {
        val fake = FakeClient().apply { enableError = PushException("Couldn't reach the push relay.") }
        fake.registered.value = false
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.enable()
        advanceUntilIdle()
        assertEquals("Couldn't reach the push relay.", vm.state.value.notificationsError)
        assertFalse(vm.state.value.working)
        assertFalse(vm.state.value.isRegistered)

        vm.onPermissionDenied()
        assertEquals("Notifications denied", vm.state.value.notificationsError)
    }

    @Test
    fun `a failed status read shows its message and Try Again reads again`() = runTest {
        val fake = FakeClient(status = PairingStatus(ProfilePairing.OtherDevice, listOf(device("a"), device("b")))).apply {
            statusError = PushException("Couldn't reach the dashboard.")
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertEquals("Couldn't reach the dashboard.", vm.state.value.statusError)
        assertTrue(vm.state.value.devices.isEmpty())
        assertFalse(vm.state.value.readingStatus)

        fake.statusError = null
        vm.loadStatus()
        advanceUntilIdle()

        assertEquals(2, vm.state.value.devices.size)
        assertEquals(ProfilePairing.OtherDevice, vm.state.value.pairingStatus)
        assertNull(vm.state.value.statusError)
    }

    @Test
    fun `the relay is saved only when valid`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setRelayDraft("http://push.example.com")
        assertTrue(vm.state.value.relayDraftUnsaved)
        vm.saveRelay()
        assertTrue(vm.state.value.relayDraftInvalid)
        assertTrue(fake.relaySaves.isEmpty())

        vm.setRelayDraft("  https://push.example.com ")
        assertFalse(vm.state.value.relayDraftInvalid)
        vm.saveRelay()
        advanceUntilIdle()

        assertEquals(listOf("https://push.example.com"), fake.relaySaves)
        assertEquals("https://push.example.com", vm.state.value.relayUrl)
        assertFalse(vm.state.value.relayDraftUnsaved)
    }

    @Test
    fun `relay input follows iOS validation`() {
        assertTrue(isValidRelayInput(""))
        assertTrue(isValidRelayInput("  "))
        assertTrue(isValidRelayInput("https://push.example.com"))
        assertTrue(isValidRelayInput("http://localhost:8080"))
        assertTrue(isValidRelayInput("http://127.0.0.1"))
        assertTrue(isValidRelayInput("http://[::1]:8080"))
        assertFalse(isValidRelayInput("http://push.example.com"))
        assertFalse(isValidRelayInput("https://"))
        assertFalse(isValidRelayInput("push.example.com"))
        assertFalse(isValidRelayInput("ftp://push.example.com"))
    }

    // --- Multi-transport, UnifiedPush, E2EE, Gateway, Test & Pulse Quiet tests ---

    @Test
    fun `switching transport preference updates active transport and clears errors`() = runTest {
        val fake = FakeClient().apply {
            firebaseAvailable = true
            distributorsList = listOf(UnifiedPushDistributor("io.heckel.ntfy", "ntfy"))
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertEquals(PushTransportPreference.AUTO, vm.state.value.transportPreference)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)

        vm.setTransportPreference(PushTransportPreference.DIRECT)
        advanceUntilIdle()
        assertEquals(PushTransportPreference.DIRECT, vm.state.value.transportPreference)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)

        vm.setTransportPreference(PushTransportPreference.UNIFIED_PUSH)
        advanceUntilIdle()
        assertEquals(PushTransportPreference.UNIFIED_PUSH, vm.state.value.transportPreference)
        assertEquals(ActivePushTransport.UNIFIED_PUSH, vm.state.value.activeTransport)

        vm.setTransportPreference(PushTransportPreference.FCM)
        advanceUntilIdle()
        assertEquals(PushTransportPreference.FCM, vm.state.value.transportPreference)
        assertEquals(ActivePushTransport.FCM, vm.state.value.activeTransport)
        assertEquals(
            listOf(
                PushTransportPreference.DIRECT,
                PushTransportPreference.UNIFIED_PUSH,
                PushTransportPreference.FCM,
            ),
            fake.transportPreferenceCalls,
        )
    }

    @Test
    fun `direct mode enables immediately with empty relay URL`() = runTest {
        val fake = FakeClient().apply {
            registered.value = false
            firebaseAvailable = false
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertEquals("", vm.state.value.relayUrl)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)
        assertFalse(vm.state.value.isRegistered)

        vm.enable()
        advanceUntilIdle()

        assertEquals(1, fake.enableCalls)
        assertTrue(vm.state.value.isRegistered)
        assertNull(vm.state.value.notificationsError)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)
    }

    @Test
    fun `UnifiedPush distributor selection updates state, handles failure, and supports disconnect`() = runTest {
        val ntfy = UnifiedPushDistributor("io.heckel.ntfy", "ntfy")
        val sunup = UnifiedPushDistributor("org.unifiedpush.distributor.sunup", "Sunup")
        val fake = FakeClient().apply {
            distributorsList = listOf(ntfy, sunup)
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertEquals(listOf(ntfy, sunup), vm.state.value.distributors)

        vm.selectUnifiedPushDistributor(ntfy.packageName)
        advanceUntilIdle()
        assertEquals(ntfy.packageName, vm.state.value.selectedDistributor)
        assertEquals(ActivePushTransport.UNIFIED_PUSH, vm.state.value.activeTransport)
        assertNull(vm.state.value.distributorError)

        fake.selectDistributorResult = false
        vm.selectUnifiedPushDistributor(sunup.packageName)
        advanceUntilIdle()
        assertEquals(ntfy.packageName, vm.state.value.selectedDistributor)
        assertNotNull(vm.state.value.distributorError)

        fake.selectDistributorResult = true
        vm.selectUnifiedPushDistributor(null)
        advanceUntilIdle()
        assertNull(vm.state.value.selectedDistributor)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)
        assertNull(vm.state.value.distributorError)
    }

    @Test
    fun `E2E key rotation handles success, unsupported 404 fallback, and errors`() = runTest {
        val fake = FakeClient().apply {
            e2e.value = E2EStatusSnapshot(
                hasKeys = true,
                activeKeyCount = 1,
                currentKid = "kid-old-12345678",
                currentKeyCreatedAtMs = 1_700_000_000_000L,
            )
            rotateResult = true
            rotatedSnapshot = E2EStatusSnapshot(
                hasKeys = true,
                activeKeyCount = 1,
                currentKid = "kid-new-98765432",
                currentKeyCreatedAtMs = 1_700_000_500_000L,
                lastRotatedAtMs = 1_700_000_500_000L,
            )
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.rotateE2EKeys()
        advanceUntilIdle()
        assertEquals(listOf(profile), fake.rotateCalls)
        assertFalse(vm.state.value.rotatingKeys)
        assertEquals("kid-new-98765432", vm.state.value.e2eStatus.currentKid)
        assertTrue(vm.state.value.e2eFeedback?.isPositive == true)
        assertFalse(vm.state.value.e2eFeedback?.isError == true)

        // Server plugin without /e2e/rotate returns false -> calm informational banner
        fake.rotateResult = false
        vm.rotateE2EKeys()
        advanceUntilIdle()
        assertFalse(vm.state.value.rotatingKeys)
        assertFalse(vm.state.value.e2eFeedback?.isPositive == true)
        assertFalse(vm.state.value.e2eFeedback?.isError == true)
        assertTrue(vm.state.value.e2eFeedback?.message?.contains("/e2e/rotate") == true)

        // Network/plugin failure throws PushException -> error banner
        fake.rotateError = PushException("Dashboard offline.")
        vm.rotateE2EKeys()
        advanceUntilIdle()
        assertFalse(vm.state.value.rotatingKeys)
        assertTrue(vm.state.value.e2eFeedback?.isError == true)
        assertEquals("Dashboard offline.", vm.state.value.e2eFeedback?.message)
    }

    @Test
    fun `paired gateways support Set Main and Remove with optimistic update and graceful fallback`() = runTest {
        val gw1 = gateway("gw-alpha-111111", installId = "inst-1", name = "Pixel 9", main = true, thisDevice = true)
        val gw2 = gateway("gw-beta-222222", installId = "inst-2", name = "Pixel Fold", main = false, thisDevice = false)
        val fake = FakeClient().apply {
            gateways.value = listOf(gw1, gw2)
            setMainResult = true
            removeResult = true
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertEquals(2, vm.state.value.pairedGateways.size)

        vm.setMainGateway(gw2)
        advanceUntilIdle()
        assertEquals(listOf(Triple(profile, gw2.gatewayId, gw2.installationId)), fake.setMainCalls)
        assertTrue(vm.state.value.pairedGateways.first { it.gatewayId == gw2.gatewayId }.isMain)
        assertFalse(vm.state.value.pairedGateways.first { it.gatewayId == gw1.gatewayId }.isMain)
        assertTrue(vm.state.value.gatewayFeedback?.isPositive == true)

        vm.removeGateway(gw1)
        advanceUntilIdle()
        assertEquals(listOf(Triple(profile, gw1.gatewayId, gw1.installationId)), fake.removeCalls)
        assertEquals(listOf(gw2.gatewayId), vm.state.value.pairedGateways.map { it.gatewayId })
        assertTrue(vm.state.value.gatewayFeedback?.isPositive == true)

        // Unsupported server returns false -> non-error notice, list unchanged
        fake.removeResult = false
        vm.removeGateway(gw2)
        advanceUntilIdle()
        assertEquals(listOf(gw2.gatewayId), vm.state.value.pairedGateways.map { it.gatewayId })
        assertFalse(vm.state.value.gatewayFeedback?.isPositive == true)
        assertFalse(vm.state.value.gatewayFeedback?.isError == true)
    }

    @Test
    fun `local test notification reports success and permission failure feedback`() = runTest {
        val fake = FakeClient().apply { localTestResult = true }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.sendTestNotification()
        assertEquals(1, fake.localTestCalls)
        assertTrue(vm.state.value.testNotificationFeedback?.isPositive == true)
        assertFalse(vm.state.value.testNotificationFeedback?.isError == true)

        fake.localTestResult = false
        vm.sendTestNotification()
        assertEquals(2, fake.localTestCalls)
        assertFalse(vm.state.value.testNotificationFeedback?.isPositive == true)
        assertTrue(vm.state.value.testNotificationFeedback?.isError == true)
    }

    @Test
    fun `Pulse quiet mode loads banner state, resumes cleanly, and never crashes when unavailable`() = runTest {
        val fake = FakeClient()
        var clearCalls = 0
        val pulseClient = object : PulseQuietClient {
            override suspend fun loadQuietState(): PulseQuietStatus =
                PulseQuietStatus(quietNow = PulseQuietReason.UNTIL, quietEndsAt = 1_800_000_000_000L)

            override suspend fun clearQuiet(): PulseQuietStatus {
                clearCalls += 1
                return PulseQuietStatus(quietNow = null, quietEndsAt = null)
            }
        }
        val vm = PairingViewModel(fake, profile, pulseClient)
        advanceUntilIdle()

        assertEquals(PulseQuietReason.UNTIL, vm.state.value.pulseQuietNow)
        assertEquals(1_800_000_000_000L, vm.state.value.pulseQuietEndsAt)

        vm.resumePulse()
        advanceUntilIdle()
        assertEquals(1, clearCalls)
        assertNull(vm.state.value.pulseQuietNow)
        assertNull(vm.state.value.pulseQuietEndsAt)
        assertNull(vm.state.value.pulseError)

        // Unavailable Pulse never crashes init
        val failingPulse = object : PulseQuietClient {
            override suspend fun loadQuietState(): PulseQuietStatus = error("404 Pulse not installed")
            override suspend fun clearQuiet(): PulseQuietStatus = error("404 Pulse not installed")
        }
        val vm2 = PairingViewModel(fake, profile, failingPulse)
        advanceUntilIdle()
        assertNull(vm2.state.value.pulseQuietNow)
        assertNull(vm2.state.value.pulseError)
    }

    // --- Per-device runtime Firebase settings ---

    @Test
    fun `firebase settings save trimmed, flip availability, then clear`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertFalse(vm.state.value.hasStoredFirebaseConfig)
        assertFalse(vm.state.value.fcmAvailable)

        vm.setFirebaseApiKeyDraft("  fake-api-key-for-tests ")
        vm.setFirebaseProjectIdDraft("fake-project-12345")
        vm.setFirebaseGcmSenderIdDraft("123456789012")
        vm.setFirebaseApplicationIdDraft("1:123456789012:android:fakeapp0123456789")
        vm.setFirebaseStorageBucketDraft(" fake-project-12345.appspot.com ")
        vm.saveFirebaseConfig()
        advanceUntilIdle()

        val saved = FirebaseRuntimeConfig(
            apiKey = "fake-api-key-for-tests",
            projectId = "fake-project-12345",
            gcmSenderId = "123456789012",
            applicationId = "1:123456789012:android:fakeapp0123456789",
            storageBucket = "fake-project-12345.appspot.com",
        )
        assertEquals(saved, fake.storedFirebaseConfig)
        assertTrue(vm.state.value.hasStoredFirebaseConfig)
        assertTrue(vm.state.value.fcmAvailable)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isPositive == true)
        assertFalse(vm.state.value.firebaseConfigFeedback?.isError == true)

        vm.clearFirebaseConfig()
        advanceUntilIdle()

        assertNull(fake.storedFirebaseConfig)
        assertFalse(vm.state.value.hasStoredFirebaseConfig)
        assertFalse(vm.state.value.fcmAvailable)
        assertEquals("", vm.state.value.firebaseApiKeyDraft)
        assertEquals("", vm.state.value.firebaseProjectIdDraft)
        assertEquals("", vm.state.value.firebaseGcmSenderIdDraft)
        assertEquals("", vm.state.value.firebaseApplicationIdDraft)
        assertEquals("", vm.state.value.firebaseStorageBucketDraft)
    }

    @Test
    fun `an incomplete firebase config saves nothing`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseApiKeyDraft("fake-api-key-for-tests")
        vm.setFirebaseProjectIdDraft("fake-project-12345")
        vm.saveFirebaseConfig()
        advanceUntilIdle()

        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
        assertFalse(vm.state.value.hasStoredFirebaseConfig)
        assertFalse(vm.state.value.fcmAvailable)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isError == true)
    }

    @Test
    fun `pasting google-services json fills the drafts and stores nothing until save`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseJsonDraft(
            """
            {
              "project_info": {
                "project_number": "123456789012",
                "project_id": "fake-project-12345",
                "storage_bucket": "fake-project-12345.appspot.com"
              },
              "client": [
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:123456789012:android:fakeapp0123456789",
                    "android_client_info": { "package_name": "app.conduit.android" }
                  },
                  "api_key": [ { "current_key": "fake-api-key-for-tests" } ]
                }
              ]
            }
            """.trimIndent(),
        )
        vm.importFirebaseConfigJson()
        advanceUntilIdle()

        assertEquals("fake-api-key-for-tests", vm.state.value.firebaseApiKeyDraft)
        assertEquals("fake-project-12345", vm.state.value.firebaseProjectIdDraft)
        assertEquals("123456789012", vm.state.value.firebaseGcmSenderIdDraft)
        assertEquals("1:123456789012:android:fakeapp0123456789", vm.state.value.firebaseApplicationIdDraft)
        assertEquals("fake-project-12345.appspot.com", vm.state.value.firebaseStorageBucketDraft)
        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isPositive == true)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)

        vm.saveFirebaseConfig()
        advanceUntilIdle()

        assertNotNull(fake.storedFirebaseConfig)
        assertTrue(vm.state.value.hasStoredFirebaseConfig)
        assertTrue(vm.state.value.fcmAvailable)
    }

    @Test
    fun `a malformed pasted json fills nothing and stores nothing`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseApiKeyDraft("keep-this-draft")
        vm.setFirebaseJsonDraft("{ not a google-services file")
        vm.importFirebaseConfigJson()
        advanceUntilIdle()

        assertEquals("keep-this-draft", vm.state.value.firebaseApiKeyDraft)
        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isError == true)
    }

    @Test
    fun `a pasted json for another package clears the json draft`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseJsonDraft(
            """
            {
              "project_info": {
                "project_number": "123456789012",
                "project_id": "fake-project-12345",
                "storage_bucket": "fake-project-12345.appspot.com"
              },
              "client": [
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:123456789012:android:fakeapp0123456789",
                    "android_client_info": { "package_name": "com.example.other" }
                  },
                  "api_key": [ { "current_key": "fake-api-key-for-tests" } ]
                }
              ]
            }
            """.trimIndent(),
        )
        vm.importFirebaseConfigJson()
        advanceUntilIdle()

        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isError == true)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
    }

    @Test
    fun `a chosen file fills the drafts and leaves the json draft empty`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseJsonDraft("pasted-draft")
        vm.importFirebaseConfigFile(
            """
            {
              "project_info": {
                "project_number": "123456789012",
                "project_id": "fake-project-12345",
                "storage_bucket": "fake-project-12345.appspot.com"
              },
              "client": [
                {
                  "client_info": {
                    "mobilesdk_app_id": "1:123456789012:android:fakeapp0123456789",
                    "android_client_info": { "package_name": "app.conduit.android" }
                  },
                  "api_key": [ { "current_key": "fake-api-key-for-tests" } ]
                }
              ]
            }
            """.trimIndent(),
        )
        advanceUntilIdle()

        assertEquals("fake-api-key-for-tests", vm.state.value.firebaseApiKeyDraft)
        assertEquals("fake-project-12345", vm.state.value.firebaseProjectIdDraft)
        assertEquals("123456789012", vm.state.value.firebaseGcmSenderIdDraft)
        assertEquals("1:123456789012:android:fakeapp0123456789", vm.state.value.firebaseApplicationIdDraft)
        assertEquals("fake-project-12345.appspot.com", vm.state.value.firebaseStorageBucketDraft)
        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isPositive == true)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
    }

    @Test
    fun `an invalid chosen file reports an error and leaves the json draft empty`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        vm.setFirebaseJsonDraft("pasted-draft")
        vm.importFirebaseConfigFile("{ not a google-services file")
        advanceUntilIdle()

        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isError == true)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
    }

    @Test
    fun `an unreadable chosen file reports an error`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        vm.setFirebaseJsonDraft("pasted-draft")

        vm.importFirebaseConfigFile(null)
        advanceUntilIdle()

        assertTrue(vm.state.value.firebaseConfigFeedback?.isError == true)
        assertEquals("", vm.state.value.firebaseJsonDraft)
        assertTrue(fake.firebaseSaves.isEmpty())
        assertNull(fake.storedFirebaseConfig)
    }

    private fun fillValidFirebaseDrafts(vm: PairingViewModel) {
        vm.setFirebaseApiKeyDraft("fake-api-key-for-tests")
        vm.setFirebaseProjectIdDraft("fake-project-12345")
        vm.setFirebaseGcmSenderIdDraft("123456789012")
        vm.setFirebaseApplicationIdDraft("1:123456789012:android:fakeapp0123456789")
    }

    @Test
    fun `saving firebase, relay, or transport reconciles while notifications are on`() = runTest {
        val fake = FakeClient()
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertTrue(vm.state.value.isRegistered)

        fillValidFirebaseDrafts(vm)
        vm.saveFirebaseConfig()
        advanceUntilIdle()
        assertEquals(1, fake.reconcileCalls)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isPositive == true)

        vm.setRelayDraft("https://push.example.com")
        vm.saveRelay()
        advanceUntilIdle()
        assertEquals(2, fake.reconcileCalls)

        vm.setTransportPreference(PushTransportPreference.FCM)
        advanceUntilIdle()
        assertEquals(3, fake.reconcileCalls)
        assertFalse(vm.state.value.working)

        vm.clearFirebaseConfig()
        advanceUntilIdle()
        assertEquals(1, fake.clearFirebaseCalls)
        assertNull(fake.storedFirebaseConfig)
        assertFalse(vm.state.value.hasStoredFirebaseConfig)
    }

    @Test
    fun `saving firebase, relay, or transport does not reconcile while notifications are off`() = runTest {
        val fake = FakeClient().apply { registered.value = false }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()
        assertFalse(vm.state.value.isRegistered)

        fillValidFirebaseDrafts(vm)
        vm.saveFirebaseConfig()
        advanceUntilIdle()
        assertEquals(0, fake.reconcileCalls)

        vm.setRelayDraft("https://push.example.com")
        vm.saveRelay()
        advanceUntilIdle()
        assertEquals(0, fake.reconcileCalls)

        vm.setTransportPreference(PushTransportPreference.FCM)
        advanceUntilIdle()
        assertEquals(0, fake.reconcileCalls)

        // Clearing still goes through the client so a stale registration retires.
        vm.clearFirebaseConfig()
        advanceUntilIdle()
        assertEquals(1, fake.clearFirebaseCalls)
        assertNull(fake.storedFirebaseConfig)
    }

    @Test
    fun `a failed reconcile after saving firebase surfaces as notificationsError`() = runTest {
        val fake = FakeClient().apply {
            reconcileError = PushException("Couldn't reach the push relay.")
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        fillValidFirebaseDrafts(vm)
        vm.saveFirebaseConfig()
        advanceUntilIdle()

        assertEquals(1, fake.reconcileCalls)
        assertEquals("Couldn't reach the push relay.", vm.state.value.notificationsError)
        assertFalse(vm.state.value.working)
        assertTrue(vm.state.value.hasStoredFirebaseConfig)
        assertTrue(vm.state.value.firebaseConfigFeedback?.isPositive == true)
    }

    /** A [PushPairingClient] whose answers the test sets, and which records what it was asked. */
    private class FakeClient(var status: PairingStatus = PairingStatus(ProfilePairing.Unpaired)) : PushPairingClient {

        val registered = MutableStateFlow(true)
        private val relay = MutableStateFlow("")
        val transportPref = MutableStateFlow(PushTransportPreference.AUTO)
        val activeTransportFlow = MutableStateFlow(ActivePushTransport.DIRECT)
        val directFlow = MutableStateFlow(false)
        val upDistributor = MutableStateFlow<String?>(null)
        val upEndpoint = MutableStateFlow<String?>(null)
        val e2e = MutableStateFlow(E2EStatusSnapshot())
        val gateways = MutableStateFlow<List<PairedGatewayInfo>>(emptyList())

        override val relayUrl: StateFlow<String> = relay
        override val isRegistered: StateFlow<Boolean> = registered
        override val detail = MutableStateFlow(NotificationDetail.ChatNames)
        override val transportPreference: StateFlow<PushTransportPreference> = transportPref
        override val activeTransportState: StateFlow<ActivePushTransport> = activeTransportFlow
        override val directEnabled: StateFlow<Boolean> = directFlow
        override val unifiedPushDistributor: StateFlow<String?> = upDistributor
        override val unifiedPushEndpoint: StateFlow<String?> = upEndpoint
        override val e2eStatusState: StateFlow<E2EStatusSnapshot> = e2e
        override val pairedGateways: StateFlow<List<PairedGatewayInfo>> = gateways

        var firebaseAvailable = false
        var builtInFirebase = false
        var builtInFcmRelay = false
        var storedFirebaseConfig: FirebaseRuntimeConfig? = null
        val firebaseSaves = mutableListOf<FirebaseRuntimeConfig?>()
        var distributorsList: List<UnifiedPushDistributor> = emptyList()
        var selectDistributorResult = true
        var localTestResult = true
        var rotateResult = false
        var rotatedSnapshot: E2EStatusSnapshot? = null
        var rotateError: PushException? = null
        var setMainResult = false
        var removeResult = false
        var pairError: PushException? = null
        var pairSideEffect: (() -> Unit)? = null
        var enableError: PushException? = null
        var statusError: PushException? = null

        var enableCalls = 0
        var disableCalls = 0
        var localTestCalls = 0
        val pairCalls = mutableListOf<String>()
        val statusCalls = mutableListOf<String>()
        val relaySaves = mutableListOf<String>()
        val transportPreferenceCalls = mutableListOf<PushTransportPreference>()
        val rotateCalls = mutableListOf<String>()
        val setMainCalls = mutableListOf<Triple<String, String, String?>>()
        val removeCalls = mutableListOf<Triple<String, String, String?>>()

        private fun hasEffectiveFcmRelay(): Boolean =
            relay.value.isNotBlank() || (builtInFcmRelay && builtInFirebase && storedFirebaseConfig == null)

        private fun recomputeActive(): ActivePushTransport {
            val resolved = PushTransportResolver.resolve(
                preference = transportPref.value,
                fcmAvailable = firebaseAvailable,
                hasRelayUrl = hasEffectiveFcmRelay(),
                unifiedPushDistributorSelected = !upDistributor.value.isNullOrBlank(),
            )
            activeTransportFlow.value = resolved
            return resolved
        }

        override fun activeTransport(): ActivePushTransport = recomputeActive()

        override fun isFirebaseAvailable(): Boolean = firebaseAvailable

        override fun hasBuiltInFirebase(): Boolean = builtInFirebase

        override fun hasBuiltInFcmRelay(): Boolean = builtInFcmRelay && builtInFirebase

        override fun firebaseRuntimeConfig(): FirebaseRuntimeConfig? = storedFirebaseConfig

        override fun setFirebaseRuntimeConfig(config: FirebaseRuntimeConfig?): Boolean {
            firebaseSaves += config
            if (config != null && !config.isValid()) return false
            storedFirebaseConfig = config?.normalized()
            firebaseAvailable = builtInFirebase || storedFirebaseConfig != null
            recomputeActive()
            return true
        }

        var reconcileCalls = 0
        var clearFirebaseCalls = 0
        var reconcileError: PushException? = null

        override suspend fun reconcileActiveTransport() {
            reconcileCalls += 1
            reconcileError?.let { throw it }
        }

        override suspend fun clearFirebaseRuntimeConfig(): Boolean {
            clearFirebaseCalls += 1
            return setFirebaseRuntimeConfig(null)
        }

        override fun availableUnifiedPushDistributors(): List<UnifiedPushDistributor> = distributorsList

        override fun setTransportPreference(preference: PushTransportPreference) {
            transportPreferenceCalls += preference
            transportPref.value = preference
            recomputeActive()
        }

        override fun selectUnifiedPushDistributor(packageName: String?): Boolean {
            if (!selectDistributorResult) return false
            upDistributor.value = packageName?.trim()?.takeIf { it.isNotEmpty() }
            if (upDistributor.value == null) upEndpoint.value = null
            recomputeActive()
            return true
        }

        override fun sendLocalTestNotification(): Boolean {
            localTestCalls += 1
            return localTestResult
        }

        override fun e2eStatus(): E2EStatusSnapshot = e2e.value

        override fun pairedGatewaysSnapshot(): List<PairedGatewayInfo> = gateways.value

        override suspend fun setDetail(detail: NotificationDetail) {
            this.detail.value = detail
        }

        override fun setRelayUrl(url: String) {
            relaySaves += url
            relay.value = url
            recomputeActive()
        }

        override suspend fun enable() {
            enableCalls += 1
            enableError?.let { throw it }
            if (recomputeActive() == ActivePushTransport.DIRECT) {
                directFlow.value = true
            }
            registered.value = true
        }

        override suspend fun disable() {
            disableCalls += 1
            directFlow.value = false
            registered.value = false
        }

        override suspend fun status(profile: String): PairingStatus {
            statusCalls += profile
            statusError?.let { throw it }
            return status
        }

        override suspend fun pair(profile: String) {
            pairCalls += profile
            pairSideEffect?.invoke()
            pairError?.let { throw it }
        }

        override suspend fun rotateE2EKey(profile: String): Boolean {
            rotateCalls += profile
            rotateError?.let { throw it }
            if (rotateResult) {
                rotatedSnapshot?.let { e2e.value = it }
            }
            return rotateResult
        }

        override suspend fun setMainGateway(profile: String, gatewayId: String, installationId: String?): Boolean {
            setMainCalls += Triple(profile, gatewayId, installationId)
            if (setMainResult) {
                gateways.value = gateways.value.map { it.copy(isMain = it.gatewayId == gatewayId) }
            }
            return setMainResult
        }

        override suspend fun removePairing(profile: String, gatewayId: String, installationId: String?): Boolean {
            removeCalls += Triple(profile, gatewayId, installationId)
            if (removeResult) {
                gateways.value = gateways.value.filterNot { it.gatewayId == gatewayId }
            }
            return removeResult
        }
    }

    @Test
    fun `built-in FCM relay state updates across custom relay and custom Firebase overrides`() = runTest {
        val fake = FakeClient().apply {
            builtInFirebase = true
            builtInFcmRelay = true
            firebaseAvailable = true
        }
        val vm = PairingViewModel(fake, profile)
        advanceUntilIdle()

        assertTrue(vm.state.value.hasBuiltInFirebase)
        assertTrue(vm.state.value.hasBuiltInFcmRelay)
        assertTrue(vm.state.value.usingBuiltInFcmRelay)
        assertTrue(vm.state.value.hasEffectiveFcmRelay)
        assertEquals(ActivePushTransport.FCM, vm.state.value.activeTransport)

        // Custom relay URL overrides built-in relay.
        vm.setRelayDraft("https://custom.relay.example")
        vm.saveRelay()
        advanceUntilIdle()
        assertFalse(vm.state.value.usingBuiltInFcmRelay)
        assertTrue(vm.state.value.hasEffectiveFcmRelay)
        assertEquals(ActivePushTransport.FCM, vm.state.value.activeTransport)

        // Clearing custom relay URL returns to built-in relay.
        vm.setRelayDraft("")
        vm.saveRelay()
        advanceUntilIdle()
        assertTrue(vm.state.value.usingBuiltInFcmRelay)
        assertTrue(vm.state.value.hasEffectiveFcmRelay)

        // Saving custom Firebase settings without a custom relay URL requires a custom relay URL.
        fillValidFirebaseDrafts(vm)
        vm.saveFirebaseConfig()
        advanceUntilIdle()
        assertTrue(vm.state.value.hasStoredFirebaseConfig)
        assertFalse(vm.state.value.usingBuiltInFcmRelay)
        assertFalse(vm.state.value.hasEffectiveFcmRelay)
        assertEquals(ActivePushTransport.DIRECT, vm.state.value.activeTransport)

        // Clearing custom Firebase settings returns to built-in relay and FCM.
        vm.clearFirebaseConfig()
        advanceUntilIdle()
        assertFalse(vm.state.value.hasStoredFirebaseConfig)
        assertTrue(vm.state.value.usingBuiltInFcmRelay)
        assertTrue(vm.state.value.hasEffectiveFcmRelay)
        assertEquals(ActivePushTransport.FCM, vm.state.value.activeTransport)
    }
}
