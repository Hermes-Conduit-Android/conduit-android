package app.conduit.android.voice

import android.app.Activity
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.voice.live.GptLiveAudioRoute

/**
 * Hold one communication route across capture, silence and every piece of a Classic reply.
 * One per conversation: the person's choice outlasts [stop], so "Try again" keeps it.
 */
@Suppress("DEPRECATION") // Speakerphone and SCO switches are needed before Android 12.
internal class ClassicAudioRoute(context: Context) : AudioDeviceCallback() {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val activity = context as? Activity
    private var previousMode: Int? = null
    private var previousStream: Int? = null
    private var previousSpeaker = false
    private var previousSco = false
    private var selected: AudioDeviceInfo? = null
    private var wantsSpeaker = true
    /** The person used Speaker while an accessory was connected but not confirmed for calls. */
    private var phoneChosen = false

    /** Null once a headset is selected, or without both phone outputs. False too while no output is confirmed. */
    var speakerOn by mutableStateOf<Boolean?>(null)
        private set

    /** Whether this route holds call audio, so capture must use the call microphone too. */
    val isActive: Boolean get() = previousMode != null

    fun start() {
        if (previousMode != null) return
        previousMode = audio.mode
        previousStream = activity?.volumeControlStream
        if (Build.VERSION.SDK_INT < 31) {
            previousSpeaker = audio.isSpeakerphoneOn
            previousSco = audio.isBluetoothScoOn
        }
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            activity?.volumeControlStream = AudioManager.STREAM_VOICE_CALL
            audio.registerAudioDeviceCallback(this, Handler(Looper.getMainLooper()))
            update()
        } catch (_: RuntimeException) {
            stop()
        }
    }

    fun stop() {
        val mode = previousMode ?: return
        previousMode = null
        speakerOn = null
        runCatching { audio.unregisterAudioDeviceCallback(this) }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                if (selected != null) audio.clearCommunicationDevice()
            } else legacy(previousSpeaker, previousSco)
        }
        selected = null
        runCatching { audio.mode = mode }
        previousStream?.let { activity?.volumeControlStream = it }
    }

    fun toggle() {
        wantsSpeaker = !(speakerOn ?: return)
        phoneChosen = true
        update()
    }

    override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = update()
    override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = update()

    private fun update() {
        if (previousMode == null) return
        try {
            val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            val types: List<Int>
            val type: Int?
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = audio.availableCommunicationDevices
                types = devices.map { it.type }
                val headset = external(types)
                val accessory = external(types + outputs)
                val headsetSelected = select(devices, headset)
                if (headsetSelected || accessory == null) phoneChosen = false
                type = when {
                    headsetSelected -> headset
                    // An output can appear before Android offers it for calls. Don't force
                    // the phone speaker while Android is connecting the headset.
                    accessory != null && !phoneChosen -> null
                    select(devices, builtIn(types)) -> builtIn(types)
                    else -> null
                }
                if (type == null) {
                    if (selected != null) audio.clearCommunicationDevice()
                    selected = null
                }
            } else {
                // Calls can't play over a music-only Bluetooth output: they would move to the earpiece.
                types = outputs.filter { it != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                type = external(types) ?: builtIn(types)
                legacy(type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
            speakerOn = when {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE !in types || AudioDeviceInfo.TYPE_BUILTIN_SPEAKER !in types -> null
                type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> true
                type == null || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> false
                else -> null
            }
        } catch (_: RuntimeException) {
            stop()
        }
    }

    @RequiresApi(31)
    private fun select(devices: List<AudioDeviceInfo>, type: Int?): Boolean {
        val device = devices.firstOrNull { it.type == type } ?: return false
        if (device.type == selected?.type && device.id == selected?.id) return true
        if (!audio.setCommunicationDevice(device)) return false
        selected = device
        return true
    }

    private fun legacy(speaker: Boolean, sco: Boolean) {
        if (sco != audio.isBluetoothScoOn) {
            if (sco) audio.startBluetoothSco() else audio.stopBluetoothSco()
            audio.isBluetoothScoOn = sco
        }
        if (speaker != audio.isSpeakerphoneOn) audio.isSpeakerphoneOn = speaker
    }

    private fun builtIn(types: List<Int>): Int? = when {
        !wantsSpeaker && AudioDeviceInfo.TYPE_BUILTIN_EARPIECE in types -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER in types -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        else -> null
    }

    companion object {
        fun external(types: List<Int>): Int? {
            val first = GptLiveAudioRoute.preferred(types)
            if (first != null && first != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return first
            return types.firstOrNull {
                it == AudioDeviceInfo.TYPE_USB_DEVICE || it == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                    it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || (Build.VERSION.SDK_INT >= 31 && it == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    }
}
