package app.conduit.android.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** Hosts headless [ConduitVoiceInteractionSession]s in the app's single process. */
class ConduitVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        ConduitVoiceInteractionSession(this)
}
