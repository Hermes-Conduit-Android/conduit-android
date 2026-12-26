package app.conduit.android.voice

import android.app.Activity
import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ClassicAudioRouteTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val audio get() = app.getSystemService(AudioManager::class.java)
    private fun device(type: Int) = AudioDeviceInfoBuilder.newBuilder().setType(type).build()

    @Test fun `external outputs take priority over either phone output`() {
        val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val ear = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        for (type in listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID,
        )) {
            val devices = listOf(speaker, ear, type)
            assertEquals(type, ClassicAudioRoute.external(devices))
        }
    }

    @Test fun `headset temporarily takes over and stop gives the route back`() {
        val speaker = device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val ear = device(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val headset = device(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        val devices = shadowOf(audio)
        devices.setAvailableCommunicationDevices(listOf(speaker, ear))
        val route = ClassicAudioRoute(app)
        route.start()
        assertSame(speaker, audio.communicationDevice)
        assertEquals(true, route.speakerOn)
        val bluetooth = device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        devices.addOutputDevice(bluetooth, true)
        assertNull(audio.communicationDevice)
        assertEquals(false, route.speakerOn)
        devices.removeOutputDevice(bluetooth, true)
        assertSame(speaker, audio.communicationDevice)
        route.toggle()
        assertSame(ear, audio.communicationDevice)
        assertEquals(false, route.speakerOn)
        devices.addAvailableCommunicationDevice(headset, true)
        assertSame(headset, audio.communicationDevice)
        assertNull(route.speakerOn)
        devices.removeAvailableCommunicationDevice(headset, true)
        assertSame(ear, audio.communicationDevice)
        route.stop()
        assertNull(audio.communicationDevice)
        devices.addAvailableCommunicationDevice(headset, true)
        assertNull(audio.communicationDevice)
        devices.setAvailableCommunicationDevices(listOf(speaker))
        route.start()
        assertSame(speaker, audio.communicationDevice)
        assertNull(route.speakerOn)
        route.stop()
    }

    @Test fun `Speaker stays usable until a connected accessory is really selected`() {
        val speaker = device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val ear = device(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val headset = device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val devices = shadowOf(audio)
        devices.setAvailableCommunicationDevices(listOf(speaker, ear))
        val route = ClassicAudioRoute(app)
        route.start()
        // Connected, but not offered for calls: the phone speaker isn't forced.
        devices.addOutputDevice(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP), true)
        assertNull(audio.communicationDevice)
        assertEquals(false, route.speakerOn)
        route.toggle()
        assertSame(speaker, audio.communicationDevice)
        assertEquals(true, route.speakerOn)
        route.toggle()
        assertSame(ear, audio.communicationDevice)
        assertEquals(false, route.speakerOn)
        devices.addAvailableCommunicationDevice(headset, true)
        assertSame(headset, audio.communicationDevice)
        assertNull(route.speakerOn)
        route.stop()
    }

    @Test @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun `legacy speaker follows wired devices and restores volume keys and route`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { owner ->
            val activity = owner.get()
            val manager = activity.getSystemService(AudioManager::class.java)
            val devices = shadowOf(manager)
            devices.setOutputDevices(listOf(device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), device(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)))
            activity.volumeControlStream = AudioManager.STREAM_MUSIC
            val route = ClassicAudioRoute(activity)
            route.start()
            assertEquals(AudioManager.STREAM_VOICE_CALL, activity.volumeControlStream)
            assertEquals(true, manager.isSpeakerphoneOn)
            val headset = device(AudioDeviceInfo.TYPE_USB_HEADSET)
            devices.addOutputDevice(headset, true)
            assertEquals(false, manager.isSpeakerphoneOn)
            devices.removeOutputDevice(headset, true)
            assertEquals(true, manager.isSpeakerphoneOn)
            // Music-only Bluetooth can't carry a call, so the loudspeaker and its button stay.
            devices.addOutputDevice(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP), true)
            assertEquals(true, manager.isSpeakerphoneOn)
            assertEquals(true, route.speakerOn)
            route.stop()
            assertEquals(false, manager.isSpeakerphoneOn)
            assertEquals(AudioManager.STREAM_MUSIC, activity.volumeControlStream)
        }
    }
}
