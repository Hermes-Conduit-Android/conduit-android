package app.conduit.android.health

import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.push.DirectPushJobService
import app.conduit.android.push.OutboxDrainJobService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #364: periodic Health Connect background sync gating and permission set. */
class HealthSyncJobServiceTest {

    @Test fun `job id is unique and preserves flex gap`() {
        assertNotEquals(DirectPushJobService.JOB_ID, HealthSyncJobService.JOB_ID)
        assertNotEquals(OutboxDrainJobService.JOB_ID, HealthSyncJobService.JOB_ID)
        assertEquals(10L * 60L * 1000L, HealthSyncJobService.BACKGROUND_MIN_GAP_MS)
    }

    @Test fun `shouldSchedule handles cold start, support, and grant`() {
        assertTrue(HealthSyncJobService.shouldSchedule(isOn = true, available = true, backgroundSupported = null, backgroundGranted = false))
        assertTrue(HealthSyncJobService.shouldSchedule(isOn = true, available = true, backgroundSupported = true, backgroundGranted = true))
        assertFalse(HealthSyncJobService.shouldSchedule(isOn = true, available = true, backgroundSupported = true, backgroundGranted = false))
        assertFalse(HealthSyncJobService.shouldSchedule(isOn = true, available = true, backgroundSupported = false, backgroundGranted = true))
        assertFalse(HealthSyncJobService.shouldSchedule(isOn = false, available = true, backgroundSupported = true, backgroundGranted = true))
        assertFalse(HealthSyncJobService.shouldSchedule(isOn = true, available = false, backgroundSupported = true, backgroundGranted = true))
    }

    @Test fun `shouldSkipPass honors minGap boundary and clock skew`() {
        val gap = HealthController.MIN_GAP_MS
        assertFalse(HealthController.shouldSkipPass(1000L, 1500L, 0L))
        assertFalse(HealthController.shouldSkipPass(null, 1500L, gap))
        assertTrue(HealthController.shouldSkipPass(1000L, 1000L + gap - 1L, gap))
        assertFalse(HealthController.shouldSkipPass(1000L, 1000L + gap, gap))
        assertFalse(HealthController.shouldSkipPass(5000L, 1000L, gap))
    }

    @Test fun `permissionsFor adds background permission only when requested`() {
        val base = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY))
        val withBg = HealthConnectSource.permissionsFor(setOf(HealthCategory.BODY), includeBackground = true)
        assertFalse(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in base)
        assertTrue(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in withBg)
        assertEquals(base + HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND, withBg)
    }
}
