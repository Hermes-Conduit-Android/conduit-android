package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The [com.google.firebase.FirebaseOptions] a runtime config maps to.
 * Building the options initializes no Firebase app; the values are
 * synthetic fakes, as in [FirebaseRuntimeConfigTest].
 */
@RunWith(RobolectricTestRunner::class)
class FirebaseRuntimeOptionsTest {

    @Test
    fun `maps every field onto FirebaseOptions`() {
        val config = FirebaseRuntimeConfig(
            apiKey = "fake-api-key-for-tests",
            projectId = "fake-project-12345",
            gcmSenderId = "123456789012",
            applicationId = "1:123456789012:android:fakeapp0123456789",
            storageBucket = "fake-project-12345.appspot.com",
        )

        val options = config.toFirebaseOptions()

        assertEquals(config.apiKey, options.apiKey)
        assertEquals(config.projectId, options.projectId)
        assertEquals(config.gcmSenderId, options.gcmSenderId)
        assertEquals(config.applicationId, options.applicationId)
        assertEquals(config.storageBucket, options.storageBucket)
    }

    @Test
    fun `leaves the storage bucket unset when there is none`() {
        val config = FirebaseRuntimeConfig(
            apiKey = "fake-api-key-for-tests",
            projectId = "fake-project-12345",
            gcmSenderId = "123456789012",
            applicationId = "1:123456789012:android:fakeapp0123456789",
            storageBucket = null,
        )

        assertNull(config.toFirebaseOptions().storageBucket)
    }
}
