package app.conduit.android.calls

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import app.conduit.android.data.HermesCallPrefs
import app.conduit.android.proto.HermesCallOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hermes' calls as Telecom connections (iOS `CXProvider`'s calls in
 * `HermesNativeCalls`). Every incoming call is a self-managed [Connection] of
 * [ConduitCallManager]'s account: the phone rings it with the app's own
 * notification ([Connection.onShowIncomingCallUi]), and answering, declining
 * or hanging up reach the app here, which is where the call's voice
 * conversation starts and ends.
 *
 * The connection carries which call it is in the extras [ConduitCallManager]
 * rings it with (`IncomingCalls.Ring.toBundle`), so a decline or a missed call
 * is told to the host exactly as the notification's own buttons tell it.
 */
class ConduitConnectionService : ConnectionService() {

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection? {
        val ring = request?.extras?.let { IncomingCalls.Ring.fromBundle(it) } ?: return null
        return ConduitCallConnection(applicationContext, ring)
    }

    /** The phone couldn't make the connection (a refused account, a busy Telecom): ring as the notification did. */
    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        val ring = request?.extras?.let { IncomingCalls.Ring.fromBundle(it) } ?: return
        Log.w("ConduitCalls", "the phone didn't take Hermes' call, ringing its notification")
        IncomingCalls(this).showRingingUi(ring)
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection? = null

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        // The app never places outgoing calls: Settings' test call is a ring of its own.
    }
}

/**
 * One call from Hermes, ringing as a self-managed Telecom connection.
 * Answering starts the call's voice conversation ([IncomingCalls.answerIntent]
 * with a single-use answer token); the voice screen's close ends it,
 * as ending a CallKit call ends iOS' voice.
 */
class ConduitCallConnection(
    application: Context,
    internal val ring: IncomingCalls.Ring,
) : Connection() {

    private val context: Context = application.applicationContext

    /** Whether the user picked it up, so a disconnect that follows isn't a decline. */
    private var answered = false

    /** The ringing notification was posted (or the call ended before it could be). */
    private var shown = false

    /** Ended once: the call's close arrives from the phone's UI and from the voice screen. */
    private val _finished = MutableStateFlow(false)
    internal val finished = _finished.asStateFlow()
    private val ended get() = finished.value

    /** Whether speaker routing was requested for this answered call. */
    private var wantsSpeaker = false

    /** Whether a speaker route request has already been issued to Telecom. */
    private var speakerRouteRequested = false

    /** Previous audio state saved only when falling back to AudioManager directly (API < 34). */
    private var savedAudioMode: Int? = null
    private var savedSpeakerphoneOn: Boolean? = null

    /** Latest available Telecom endpoints on API 34+. */
    private var availableEndpoints: List<CallEndpoint> = emptyList()
    private var reportedEndpoint: CallEndpoint? = null

    /** Whether Telecom has already delivered a legacy audio-state callback. */
    private var sawInitialAudioCallback = false

    init {
        setConnectionProperties(PROPERTY_SELF_MANAGED)
        setConnectionCapabilities(CAPABILITY_SUPPORT_HOLD or CAPABILITY_HOLD or CAPABILITY_MUTE)
        // Hermes has no phone number: its handle is the bot, so Contacts and the
        // car show who is calling (iOS' remote handle is the bot's, too).
        setAddress(Uri.fromParts(HANDLE_SCHEME, ring.botName, null), TelecomManager.PRESENTATION_ALLOWED)
        setCallerDisplayName(ring.botName, TelecomManager.PRESENTATION_ALLOWED)
        setAudioModeIsVoip(true)
        setRinging()
        ConduitCallManager.register(ring.notificationId, this)
    }

    /** The phone wants the ringing UI drawn: today's call notification, its buttons now on the connection. */
    override fun onShowIncomingCallUi() {
        if (shown || ended) return
        shown = true
        IncomingCalls(context).showRingingUi(ring, viaTelecom = true)
    }

    /** Answer, from the phone's own call UI or the notification's Answer. */
    override fun onAnswer() {
        answerByUser()
    }

    fun answerByUser() {
        if (ended || answered) return
        answered = true
        if (!ring.isTest) {
            ConduitCallManager.markAudioPending(this)
        }
        setActive()
        IncomingCalls(context).cancelRinging(ring)
        if (ring.isTest) {
            // Settings' test call (iOS `HermesTestCall`): it says calls work, then hangs up.
            CallActionReceiver.testAnswered(context, ring)
            finish(DisconnectCause(DisconnectCause.LOCAL))
            return
        }
        startOnSpeaker()
        // Android may refuse to open an app from the background even after Telecom answered.
        try {
            context.startActivity(IncomingCalls(context).answerIntent(ring, connection = this))
        } catch (t: Throwable) {
            Log.w("ConduitCalls", "couldn't open an answered call's chat", t)
        }
    }

    /** Decline, from the phone's own call UI or the notification's Decline. */
    override fun onReject() {
        declineByUser()
    }

    fun declineByUser() {
        if (ended) return
        CallActionReceiver.report(context, ring, HermesCallOutcome.Declined)
        finish(DisconnectCause(DisconnectCause.REJECTED))
    }

    /** The call was ended from the phone's side, never answered here: a decline. */
    override fun onDisconnect() {
        if (ended) return
        if (!answered) CallActionReceiver.report(context, ring, HermesCallOutcome.Declined)
        finish(DisconnectCause(DisconnectCause.LOCAL))
    }

    /** It was withdrawn before it could ring (a timeout the phone kept, a lost connection). */
    override fun onAbort() {
        if (ended) return
        CallActionReceiver.report(context, ring, HermesCallOutcome.Missed)
        finish(DisconnectCause(DisconnectCause.MISSED))
    }

    /** Its 45 seconds ran out unanswered: missed, as the notification's alarm makes it. */
    fun missedByTimer() {
        if (ended || answered) return
        CallActionReceiver.report(context, ring, HermesCallOutcome.Missed)
        IncomingCalls(context).cancelRinging(ring)
        IncomingCalls(context).postMissed(ring)
        // The missed-call notification shares the id, so this end must not cancel it.
        finish(DisconnectCause(DisconnectCause.MISSED), cancelRinging = false)
    }

    /** The voice conversation it answered ended: the call ends too (LOCAL, as a hang-up by the user). */
    fun endFromVoice() {
        if (ended) return
        finish(DisconnectCause(DisconnectCause.LOCAL))
    }

    override fun onCallAudioStateChanged(state: CallAudioState?) {
        if (state != null) sawInitialAudioCallback = true
        if (ended || !answered || state == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (wantsSpeaker && !speakerRouteRequested) {
            if (state.route != CallAudioState.ROUTE_SPEAKER &&
                (state.supportedRouteMask and CallAudioState.ROUTE_SPEAKER) != 0
            ) {
                speakerRouteRequested = true
                @Suppress("DEPRECATION")
                setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                return
            }
        }
        if (!wantsSpeaker ||
            state.route == CallAudioState.ROUTE_SPEAKER ||
            (state.supportedRouteMask and CallAudioState.ROUTE_SPEAKER) == 0
        ) {
            ConduitCallManager.markAudioReady(this)
        }
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        this.availableEndpoints = availableEndpoints
        if (!ended && answered && wantsSpeaker && !speakerRouteRequested) {
            requestSpeakerEndpointIfAvailable(availableEndpoints)
        }
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        reportedEndpoint = callEndpoint
        if (ended || !answered) return
        val speakerUnavailable = availableEndpoints.isNotEmpty() &&
            availableEndpoints.none { it.endpointType == CallEndpoint.TYPE_SPEAKER }
        if (!wantsSpeaker || callEndpoint.endpointType == CallEndpoint.TYPE_SPEAKER || speakerUnavailable) {
            ConduitCallManager.markAudioReady(this)
        }
    }

    /**
     * "Start on the speaker" (iOS moves the answered call's route before its
     * audio starts): on Android 14+ requests [CallEndpoint.TYPE_SPEAKER] via
     * Telecom once available; on older releases uses [setAudioRoute] or saves
     * and sets [AudioManager] mode/speakerphone so [finish] restores them.
     */
    private fun startOnSpeaker() {
        wantsSpeaker = HermesCallPrefs(context).startsOnSpeaker
        if (!wantsSpeaker) {
            val settled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                reportedEndpoint != null
            } else {
                @Suppress("DEPRECATION")
                sawInitialAudioCallback || callAudioState != null
            }
            if (settled) ConduitCallManager.markAudioReady(this)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (availableEndpoints.isNotEmpty()) {
                requestSpeakerEndpointIfAvailable(availableEndpoints)
            }
            return
        }
        @Suppress("DEPRECATION")
        val audioState = callAudioState
        if (audioState != null && (audioState.supportedRouteMask and CallAudioState.ROUTE_SPEAKER) != 0) {
            speakerRouteRequested = true
            if (audioState.route == CallAudioState.ROUTE_SPEAKER) {
                ConduitCallManager.markAudioReady(this)
            } else {
                @Suppress("DEPRECATION")
                setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            }
            return
        }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (savedAudioMode == null) savedAudioMode = audio.mode
        @Suppress("DEPRECATION")
        if (savedSpeakerphoneOn == null) savedSpeakerphoneOn = audio.isSpeakerphoneOn
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = true
        ConduitCallManager.markAudioReady(this)
    }

    private fun requestSpeakerEndpointIfAvailable(endpoints: List<CallEndpoint>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || endpoints.isEmpty()) return
        val speaker = endpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_SPEAKER }
        if (speaker == null) {
            ConduitCallManager.markAudioReady(this)
            return
        }
        if (reportedEndpoint?.endpointType == CallEndpoint.TYPE_SPEAKER) {
            speakerRouteRequested = true
            ConduitCallManager.markAudioReady(this)
            return
        }
        speakerRouteRequested = true
        requestCallEndpointChange(
            speaker,
            context.mainExecutor,
            object : OutcomeReceiver<Void, CallEndpointException> {
                override fun onResult(result: Void?) {
                    ConduitCallManager.markAudioReady(this@ConduitCallConnection)
                }

                override fun onError(error: CallEndpointException) {
                    Log.w("ConduitCalls", "couldn't switch call audio to speaker: ${error.message}")
                    ConduitCallManager.markAudioReady(this@ConduitCallConnection)
                }
            },
        )
    }

    private fun restoreFallbackAudioIfNeeded() {
        val prevMode = savedAudioMode
        val prevSpeaker = savedSpeakerphoneOn
        savedAudioMode = null
        savedSpeakerphoneOn = null
        if (prevMode == null && prevSpeaker == null) return
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // Do not overwrite audio routing if another call (e.g. GSM) took over.
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return
        @Suppress("DEPRECATION")
        if (prevSpeaker != null) audio.isSpeakerphoneOn = prevSpeaker
        if (prevMode != null) audio.mode = prevMode
    }

    private fun finish(cause: DisconnectCause, cancelRinging: Boolean = true) {
        if (ended) return
        _finished.value = true
        ConduitCallManager.clearAudio(this)
        val wasCurrent = ConduitCallManager.unregister(this)
        restoreFallbackAudioIfNeeded()
        setDisconnected(cause)
        destroy()
        if (cancelRinging && wasCurrent) IncomingCalls(context).cancelRinging(ring)
    }

    private companion object {
        /** Hermes has no number: its address says the calling bot's name (`hermes://<bot>`). */
        const val HANDLE_SCHEME = "hermes"
    }
}
