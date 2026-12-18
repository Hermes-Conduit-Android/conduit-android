package app.conduit.android.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionService

/** Android's default digital-assistant service; idle cost is zero. */
class ConduitVoiceInteractionService : VoiceInteractionService() {
    override fun onLaunchVoiceAssistFromKeyguard() {
        runCatching { showSession(Bundle(), 0) }
    }
}
