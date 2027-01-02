package app.conduit.android.health

import android.content.SharedPreferences
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.health.HealthSyncJobService.ScheduleAction
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SharingStorage
import app.conduit.android.push.DirectPushJobService
import app.conduit.android.push.OutboxDrainJobService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.ZoneId
import java.time.ZonedDateTime

/** Issue #364: periodic Health Connect background sync gating, failure retention, and pinning. */
class HealthSyncJobServiceTest {

    private val noon = ZonedDateTime.of(2026, 12, 9, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
    private val destA = LocationBinding("dash-a", "default", "a.local")
    private val destB = LocationBinding("dash-b", "default", "b.local")
    private val bodyBgPerms = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY), includeBackground = true)

    private fun memPrefs(): SharedPreferences {
        val m = HashMap<String, String>()
        lateinit var ed: SharedPreferences.Editor
        ed = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, fn, a ->
            when (fn.name) {
                "putString" -> { m[a[0] as String] = a[1] as String; ed }
                "remove" -> { m.remove(a[0] as String); ed }
                "clear" -> { m.clear(); ed }
                "commit" -> true
                "apply" -> Unit
                else -> ed
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, fn, a ->
            when (fn.name) { "getString" -> m[a[0] as String] ?: a[1]; "edit" -> ed; else -> null }
        } as SharedPreferences
    }

    private fun testController(
        scope: CoroutineScope,
        categories: Set<HealthCategory> = setOf(HealthCategory.BODY),
        bindHost: (LocationBinding) -> HostCall?,
        destination: () -> LocationBinding? = { destA },
        source: HealthDataSource = FakeSource().apply { oldest = noon - 7 * 24 * 3_600_000L },
        availability: () -> HealthAvailability = { HealthAvailability.AVAILABLE },
        bgSupported: () -> Boolean? = { true },
        granted: suspend () -> Set<String>? = { bodyBgPerms },
        keys: Keys = Keys(),
        onScheduleChanged: (HealthController) -> Unit = {},
    ): HealthController {
        val storage = SharingStorage("test_health", memPrefs(), null).apply {
            putJson("health.prefs", HealthSyncPreferences(destination = destA, categories = categories).toJson())
        }
        lateinit var c: HealthController
        c = HealthController(scope, bindHost, destination, "Pixel", storage, source, availability, bgSupported, granted, keys, { onScheduleChanged(c) }, { noon })
        return c
    }

    @Test fun `job id is unique and preserves flex gap`() {
        assertNotEquals(DirectPushJobService.JOB_ID, HealthSyncJobService.JOB_ID)
        assertNotEquals(OutboxDrainJobService.JOB_ID, HealthSyncJobService.JOB_ID)
        assertEquals(10L * 60L * 1000L, HealthSyncJobService.BACKGROUND_MIN_GAP_MS)
    }

    @Test fun `scheduleAction distinguishes unknown cold start from confirmed eligibility`() {
        assertEquals(ScheduleAction.KEEP_EXISTING, HealthSyncJobService.scheduleAction(true, true, null, null))
        assertEquals(ScheduleAction.KEEP_EXISTING, HealthSyncJobService.scheduleAction(true, true, null, false))
        assertEquals(ScheduleAction.KEEP_EXISTING, HealthSyncJobService.scheduleAction(true, true, true, null))
        assertEquals(ScheduleAction.SCHEDULE, HealthSyncJobService.scheduleAction(true, true, true, true))
        assertEquals(ScheduleAction.CANCEL, HealthSyncJobService.scheduleAction(true, true, true, false))
        assertEquals(ScheduleAction.CANCEL, HealthSyncJobService.scheduleAction(true, true, false, true))
        assertEquals(ScheduleAction.CANCEL, HealthSyncJobService.scheduleAction(false, true, null, null))
        assertEquals(ScheduleAction.CANCEL, HealthSyncJobService.scheduleAction(true, false, true, true))
    }

    @Test fun `shouldSkipPass honors minGap boundary and clock skew`() {
        val gap = HealthController.MIN_GAP_MS
        assertFalse(HealthController.shouldSkipPass(1000L, 1500L, 0L))
        assertFalse(HealthController.shouldSkipPass(null, 1500L, gap))
        assertTrue(HealthController.shouldSkipPass(1000L, 1000L + gap - 1L, gap))
        assertFalse(HealthController.shouldSkipPass(1000L, 1000L + gap, gap))
        assertFalse(HealthController.shouldSkipPass(5000L, 1000L, gap))
    }

    @Test fun `permissions helpers separate category reads from history and background`() {
        val categoryOnly = HealthConnectSource.categoryReadPermissionsFor(setOf(HealthCategory.BODY))
        val base = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY))
        val withBg = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY), includeBackground = true)
        assertFalse(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in categoryOnly)
        assertFalse(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in categoryOnly)
        assertEquals(categoryOnly + HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY, base)
        assertEquals(base + HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND, withBg)
        assertFalse(HealthConnectSource.hasAnyCategoryReadPermission(emptySet()))
        assertFalse(HealthConnectSource.hasAnyCategoryReadPermission(setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY, HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)))
        assertTrue(HealthConnectSource.hasAnyCategoryReadPermission(setOf(categoryOnly.first(), HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)))
    }

    @Test fun `transient Health Connect lookup failures skip pass and retain schedule`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = HealthHost()
            var bgResult: Boolean? = null
            var permsResult: Set<String>? = null
            val actions = ArrayList<ScheduleAction>()
            val c = testController(scope, bindHost = { host.call }, bgSupported = { bgResult }, granted = { permsResult }) {
                actions.add(it.backgroundScheduleAction())
            }
            assertEquals(ScheduleAction.KEEP_EXISTING, c.backgroundScheduleAction())

            c.syncInBackground() // feature check failed
            assertTrue(host.paths.isEmpty()); assertNull(c.state.value.backgroundSupported); assertEquals(ScheduleAction.KEEP_EXISTING, actions.last())

            bgResult = true
            c.syncInBackground() // permission check failed
            assertTrue(host.paths.isEmpty()); assertNull(c.state.value.granted); assertEquals(ScheduleAction.KEEP_EXISTING, actions.last())

            permsResult = bodyBgPerms
            c.syncInBackground() // confirmed grant syncs and arms
            assertTrue(host.batches.isNotEmpty()); assertEquals(ScheduleAction.SCHEDULE, actions.last())

            val callsAfterGood = host.paths.size
            permsResult = null
            c.syncInBackground() // transient lookup failure after arming retains schedule
            assertEquals(callsAfterGood, host.paths.size); assertEquals(ScheduleAction.SCHEDULE, actions.last())

            permsResult = HealthConnectSource.categoryReadPermissionsFor(setOf(HealthCategory.BODY))
            c.syncInBackground() // confirmed revocation cancels
            assertEquals(ScheduleAction.CANCEL, actions.last())

            bgResult = false
            c.syncInBackground() // confirmed unsupported cancels
            assertEquals(ScheduleAction.CANCEL, actions.last())
        } finally { scope.cancel() }
    }

    @Test fun `revoked category read permission with background grant skips background sync`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = HealthHost()
            var perms = HealthConnectSource.categoryReadPermissionsFor(setOf(HealthCategory.BODY)) + HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
            val c = testController(scope, categories = setOf(HealthCategory.BODY, HealthCategory.SLEEP), bindHost = { host.call }, granted = { perms })

            c.syncInBackground()
            assertTrue(host.paths.isEmpty()); assertNull(c.state.value.sync.lastSyncMillis); assertNull(c.state.value.sync.eventsUpToMillis)
            assertEquals(ScheduleAction.SCHEDULE, c.backgroundScheduleAction())

            perms = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY, HealthCategory.SLEEP), includeBackground = true)
            c.syncInBackground()
            assertTrue(host.batches.isNotEmpty()); assertEquals(noon, c.state.value.sync.lastSyncMillis)
        } finally { scope.cancel() }
    }

    @Test fun `destination switch mid-pass aborts without sending to new dashboard or advancing state`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val hostA = HealthHost(); val hostB = HealthHost(); val keys = Keys()
            var activeDest = destA
            val source = FakeSource().apply { oldest = noon - 7 * 24 * 3_600_000L; onRead = { activeDest = destB } }
            val c = testController(scope, bindHost = { if (it.dashboardId == destA.dashboardId) hostA.call else hostB.call }, destination = { activeDest }, source = source, keys = keys)

            c.syncInBackground()
            assertTrue(hostB.paths.isEmpty())
            assertTrue(hostA.batches.flatMap { it["windows"]!!.jsonArray }.isEmpty())
            assertNotNull(keys.key); assertNull(c.state.value.sync.lastSyncMillis); assertNull(c.state.value.sync.eventsUpToMillis); assertTrue(c.state.value.sync.recentWindows.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun `choices changed mid-pass stop it and the new ones go right after`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = HealthHost()
            val source = FakeSource()
            val c = testController(scope, bindHost = { host.call }, source = source)
            var sentBefore = 0
            source.onRead = { source.onRead = null; sentBefore = host.batches.size; c.setCategories(setOf(HealthCategory.SLEEP)) }

            c.syncInBackground()
            val after = host.batches.drop(sentBefore)
            assertTrue(after.isNotEmpty())
            after.forEach { assertEquals(listOf("sleep"), it["categories"]!!.jsonArray.map { c -> c.jsonPrimitive.content }) }
            assertEquals(noon, c.state.value.sync.lastSyncMillis)
        } finally { scope.cancel() }
    }

    @Test fun `availability loss clears background state and cancels schedule`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var avail = HealthAvailability.AVAILABLE
            val c = testController(scope, bindHost = { HealthHost().call }, availability = { avail })
            c.refreshEnvironment()
            assertTrue(c.state.value.backgroundSyncActive); assertEquals(ScheduleAction.SCHEDULE, c.backgroundScheduleAction())

            avail = HealthAvailability.UNAVAILABLE
            c.refreshEnvironment()
            assertNull(c.state.value.backgroundSupported); assertNull(c.state.value.granted)
            assertFalse(c.state.value.backgroundSyncActive); assertEquals(ScheduleAction.CANCEL, c.backgroundScheduleAction())
        } finally { scope.cancel() }
    }

    @Test fun `category grants are read even when background reads are unsupported`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val perms = HealthConnectSource.permissionsFor(setOf(HealthCategory.SLEEP))
            val c = testController(scope, bindHost = { HealthHost().call }, bgSupported = { false }, granted = { perms })
            c.refreshEnvironment()
            assertEquals(perms, c.state.value.granted)
            assertFalse(c.state.value.backgroundSupported == true)
            assertFalse(c.state.value.backgroundSyncActive)
        } finally { scope.cancel() }
    }

    @Test fun `cancelling stalled background pass releases health mutex`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val entered = CompletableDeferred<Unit>()
            val c = testController(scope, bindHost = { HostCall { _, _, _, _ -> entered.complete(Unit); awaitCancellation() } })
            val bgJob = scope.launch { c.syncInBackground() }
            withTimeout(2_000L) { entered.await() }
            assertTrue(c.state.value.syncing)
            bgJob.cancelAndJoin()
            assertFalse(c.state.value.syncing)
            val off = CompletableDeferred<Boolean>()
            c.turnOff(deleteFromHost = false) { off.complete(it) }
            assertTrue(withTimeout(2_000L) { off.await() })
            assertFalse(c.state.value.isOn)
        } finally { scope.cancel() }
    }

    @Test fun `a widget grant cannot enable sharing or schedule a sync`() = runBlocking {
        val steps = HealthConnectSource.readPermission(HealthMetric.STEPS)
        assertEquals("android.permission.health.READ_STEPS", steps)
        val permissions = setOf(steps, HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        val controller = testController(this, categories = emptySet(), bindHost = { error("Sharing is off") }, granted = { permissions })
        val before = controller.state.value.preferences
        controller.onAppOpened()
        controller.syncInBackground()
        assertEquals(before, controller.state.value.preferences)
        assertFalse(controller.state.value.isOn)
        assertEquals(ScheduleAction.CANCEL, controller.backgroundScheduleAction())
    }
}
