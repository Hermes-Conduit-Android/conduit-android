package app.conduit.android.voice

/** Who speaks Classic voice and Read Aloud replies (iOS `VoiceSpeechOutput`). */
enum class VoiceSpeechOutput(val key: String) {
    /** The voices built into Android, on this phone. */
    OnDevice("onDevice"),

    /** The profile's text-to-speech provider on Hermes. */
    Hermes("hermes"),

    /** The user's own speech server, over the notifier's relay. */
    SpeechServer("speechServer");

    companion object {
        /** The stored choice; anything missing or unknown reads as this phone's own. */
        fun resolved(raw: String?): VoiceSpeechOutput = entries.firstOrNull { it.key == raw } ?: OnDevice
    }
}
