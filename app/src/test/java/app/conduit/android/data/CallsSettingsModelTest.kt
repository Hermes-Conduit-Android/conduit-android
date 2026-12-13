package app.conduit.android.data

import app.conduit.android.proto.HermesCallSettings
import app.conduit.android.proto.HermesCallsStatus
import app.conduit.android.proto.HermesTestCallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CallsSettingsModelTest {

    private class Fake(var host: HermesCallSettings = HermesCallSettings(enabled = true)) : CallsBackend {
        val saves = mutableListOf<HermesCallSettings>()
        val profiles = mutableListOf<String>()
        /** Backend and rings-poll calls in order, as `test:<profile>` / `poll:<profile>`. */
        val events = mutableListOf<String>()
        var failStatus = false
        var failSave = false
        var test: HermesTestCallResult? = HermesTestCallResult(HermesTestCallResult.Outcome.Rang, deviceName = "Pixel")
        override suspend fun status(profile: String): HermesCallsStatus {
            profiles += profile
            if (failStatus) throw IOException("down")
            return HermesCallsStatus(paired = true, settings = host)
        }
        override suspend fun save(settings: HermesCallSettings, profile: String): HermesCallSettings {
            profiles += profile
            if (failSave) throw IOException("refused")
            saves += settings
            host = settings
            return settings
        }
        override suspend fun testCall(profile: String): HermesTestCallResult {
            profiles += profile
            events += "test:$profile"
            return test ?: throw IOException("down")
        }
    }

    private fun TestScope.model(fake: Fake) = CallsSettingsModel(this, fake, "default", debounceMillis = 500)

    @Test
    fun `the model reads and saves the profile it was given, not the default`() = runTest {
        val fake = Fake()
        val m = CallsSettingsModel(this, fake, "conduit-chan", debounceMillis = 500)
        m.load()
        advanceUntilIdle()
        m.change { it.copy(perHour = 3) }
        advanceUntilIdle()
        m.testCall("abcd1234")
        advanceUntilIdle()
        assertEquals(listOf("conduit-chan", "conduit-chan", "conduit-chan"), fake.profiles)
    }

    @Test
    fun `load shows the host's settings`() = runTest {
        val m = model(Fake(HermesCallSettings(enabled = true, perHour = 9)))
        m.load()
        advanceUntilIdle()
        assertEquals(9, m.state.value.draft.perHour)
        assertNotNull(m.state.value.status)
        assertFalse(m.state.value.loadFailed)
    }

    @Test
    fun `a host that can't be read says so, and load can be tried again`() = runTest {
        val fake = Fake().apply { failStatus = true }
        val m = model(fake)
        m.load()
        advanceUntilIdle()
        assertTrue(m.state.value.loadFailed)
        assertNull(m.state.value.status)
        fake.failStatus = false
        m.load()
        advanceUntilIdle()
        assertFalse(m.state.value.loadFailed)
        assertNotNull(m.state.value.status)
    }

    @Test
    fun `a run of taps is one save, of the last value`() = runTest {
        val fake = Fake()
        val m = model(fake)
        m.load(); advanceUntilIdle()
        repeat(4) { m.change { it.copy(perHour = it.perHour + 1) } }
        advanceTimeBy(400)
        assertEquals(0, fake.saves.size)
        advanceUntilIdle()
        assertEquals(1, fake.saves.size)
        assertEquals(10, fake.saves.single().perHour)
        assertEquals(10, m.state.value.draft.perHour)
    }

    @Test
    fun `a change the host refuses puts back what it holds`() = runTest {
        val fake = Fake(HermesCallSettings(enabled = true, perHour = 6)).apply { failSave = true }
        val m = model(fake)
        m.load(); advanceUntilIdle()
        m.change { it.copy(perHour = 20) }
        assertEquals(20, m.state.value.draft.perHour)
        advanceUntilIdle()
        assertEquals(6, m.state.value.draft.perHour)
        assertTrue(m.state.value.saveFailed)
        m.change { it.copy(perDay = 3) }
        assertFalse(m.state.value.saveFailed)
    }

    @Test
    fun `a Direct test call polls this profile's rings before and after the host rings`() = runTest {
        val fake = Fake().apply {
            test = HermesTestCallResult(HermesTestCallResult.Outcome.Computer)
        }
        val m = CallsSettingsModel(
            this, fake, "conduit-chan", debounceMillis = 500,
            directArmed = { true },
            pollRingsNow = { p -> fake.events += "poll:$p"; 1 },
        )
        m.testCall(null)
        advanceUntilIdle()
        // Before: notes this phone as asking, so the host records the ring
        // at all. After: carries the recorded ring to the phone at once.
        assertEquals(listOf("poll:conduit-chan", "test:conduit-chan", "poll:conduit-chan"), fake.events)
        assertTrue(m.state.value.testRang)
        assertEquals("Rang this phone. Answer it to hear that calls work.", m.state.value.testMessage)
    }

    @Test
    fun `a computer test call without Direct keeps the computer words and polls nothing`() = runTest {
        val fake = Fake().apply {
            test = HermesTestCallResult(HermesTestCallResult.Outcome.Computer)
        }
        val m = CallsSettingsModel(
            this, fake, "conduit-chan", debounceMillis = 500,
            directArmed = { false },
            pollRingsNow = { p -> fake.events += "poll:$p"; 1 },
        )
        m.testCall(null)
        advanceUntilIdle()
        assertEquals(listOf("test:conduit-chan"), fake.events)
        assertTrue(m.state.value.testRang)
        assertEquals(
            "Rang Conduit on your computer. No phone is paired with this profile.",
            m.state.value.testMessage,
        )
    }

    @Test
    fun `a test call says where it rang or why it could not`() = runTest {
        val fake = Fake()
        val m = model(fake)
        m.testCall("abcd1234")
        advanceUntilIdle()
        assertTrue(m.state.value.testRang)
        assertEquals("Rang Pixel. Calls from this profile go to that device.", m.state.value.testMessage)
        fake.test = null
        m.testCall(null)
        advanceUntilIdle()
        assertFalse(m.state.value.testRang)
        assertEquals("Couldn't reach Hermes to ring. Check your connection and try again.", m.state.value.testMessage)
        assertFalse(m.state.value.testing)
    }

    @Test
    fun `onSettingsSaved fires only after a successful save`() = runTest {
        val fake = Fake(HermesCallSettings(enabled = false))
        val savedEvents = mutableListOf<Pair<String, Boolean>>()
        val m = CallsSettingsModel(this, fake, "conduit-chan", debounceMillis = 100, onSettingsSaved = { p, s -> savedEvents += p to s.enabled })
        m.load(); advanceUntilIdle()
        fake.failSave = true; m.change { it.copy(enabled = true) }; advanceUntilIdle()
        assertTrue(savedEvents.isEmpty())
        fake.failSave = false; m.change { it.copy(enabled = true) }; advanceUntilIdle()
        assertEquals(listOf("conduit-chan" to true), savedEvents)
    }
}
