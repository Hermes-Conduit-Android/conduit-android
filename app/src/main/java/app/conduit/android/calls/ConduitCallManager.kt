package app.conduit.android.calls

import app.conduit.android.data.tr
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A call from Hermes as a real Android call, ported from the CallKit half of
 * iOS `HermesNativeCalls` (`CXProvider`/`CXCallController`): one self-managed
 * `PhoneAccount` named Hermes, whose connections are the ringing calls.
 * Answering, declining and ending go through the phone's own call UI and
 * [ConduitConnectionService]'s connection; when the phone won't take the call
 * (no permission, no registration, a second call), [addIncomingCall] says so
 * and [IncomingCalls] rings its notification instead, as it did before.
 *
 * A self-managed account, on purpose (iOS' CallKit is the system's provider
 * instead): the app shows the ringing UI and runs the audio itself, and the
 * phone still hands the call to Bluetooth, the car and the call log.
 */
object ConduitCallManager {

    private const val TAG = "ConduitCalls"
    private const val ACCOUNT_ID = "hermes"
    private const val LABEL = "Hermes"

    /** The calls ringing or on, by their notification id (the id a call's buttons share). */
    private val connections = HashMap<Int, ConduitCallConnection>()

    /** The answered call waiting for Telecom to finish initial audio-route setup, if any. */
    private val audioPendingCallId = MutableStateFlow<Int?>(null)

    /**
     * Single-use in-process tokens proving an `EXTRA_START_VOICE` intent came
     * from Conduit itself (not an external app invoking the exported
     * `MainActivity` or a replayed stale intent).
     */
    private val answerTokens = LinkedHashMap<String, Int>()

    @Volatile
    private var registered = false

    /**
     * Rings [ring] as a real call. False when the phone won't take it, so the
     * caller falls back to the notification ring (a denial, a refused
     * connection, or no Telecom at all must never lose the call).
     */
    fun addIncomingCall(context: Context, ring: IncomingCalls.Ring): Boolean {
        // The same call again while it rings or is on: one connection, not two.
        if (live(ring.notificationId) != null) return true
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return try {
            val handle = phoneAccountHandle(context)
            if (!ensureAccount(context, telecom, handle)) return false
            if (!telecom.isIncomingCallPermitted(handle)) {
                Log.w(TAG, "this phone doesn't allow Hermes' incoming calls right now")
                return false
            }
            telecom.addNewIncomingCall(handle, ring.toBundle())
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "no permission to ring a real call", e)
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "the phone refused a real call", e)
            false
        }
    }

    /** The notification's Answer on a real call: the connection answers, as the phone's own UI does. */
    fun answer(callId: Int): Boolean {
        val connection = live(callId) ?: return false
        connection.answerByUser()
        return true
    }

    /** The notification's Decline on a real call. */
    fun decline(callId: Int): Boolean {
        val connection = live(callId) ?: return false
        connection.declineByUser()
        return true
    }

    /** Its 45 seconds ran out unanswered. */
    fun missed(callId: Int): Boolean {
        val connection = live(callId) ?: return false
        connection.missedByTimer()
        return true
    }

    /** The voice conversation it answered ended: the call ends with it (iOS ends the `CXCall`). */
    fun end(callId: Int): Boolean {
        val connection = live(callId) ?: return false
        connection.endFromVoice()
        return true
    }

    /** Whether a Hermes Telecom connection is currently registered (ringing or active). */
    fun hasActiveTelecomCall(): Boolean =
        synchronized(connections) { connections.isNotEmpty() }

    /** Whether a Hermes Telecom call or any other phone call is active. */
    fun hasActiveCall(context: Context? = null): Boolean =
        hasActiveTelecomCall() ||
            (context != null && IncomingCalls(context).inCall())

    internal fun markAudioPending(callId: Int) {
        audioPendingCallId.value = callId
    }

    internal fun markAudioReady(callId: Int) {
        audioPendingCallId.compareAndSet(callId, null)
    }

    internal fun clearAudio(callId: Int) {
        markAudioReady(callId)
    }

    /** Issues a single-use token authorizing [MainActivity] to open voice for [callId]. */
    internal fun issueAnsweredCallToken(callId: Int): String {
        val token = java.util.UUID.randomUUID().toString()
        synchronized(answerTokens) {
            while (answerTokens.size >= MAX_ANSWER_TOKENS) {
                val oldest = answerTokens.entries.firstOrNull()?.key ?: break
                answerTokens.remove(oldest)
            }
            answerTokens[token] = callId
        }
        return token
    }

    /** Consumes [token] once if and only if it was issued for [callId]. */
    fun consumeAnsweredCallToken(token: String?, callId: Int?): Boolean {
        if (token.isNullOrBlank() || callId == null) return false
        return synchronized(answerTokens) {
            val expected = answerTokens.remove(token)
            expected == callId
        }
    }

    /** True while an answered Telecom call is waiting for its initial audio route to settle. */
    fun isAudioPending(): Boolean = audioPendingCallId.value != null

    /**
     * Waits briefly for an answered Telecom call's audio route to settle before
     * opening the microphone. Returns immediately when no call is pending.
     */
    suspend fun awaitAudioReady(timeoutMs: Long = AUDIO_READY_TIMEOUT_MS): Boolean {
        val pendingCallId = audioPendingCallId.value ?: return true
        return withTimeoutOrNull(timeoutMs) {
            audioPendingCallId.first { it != pendingCallId }
            audioPendingCallId.value == null
        } ?: run {
            markAudioReady(pendingCallId)
            false
        }
    }

    private const val AUDIO_READY_TIMEOUT_MS = 1_500L
    private const val MAX_ANSWER_TOKENS = 16

    private fun live(callId: Int): ConduitCallConnection? = synchronized(connections) { connections[callId] }

    internal fun register(callId: Int, connection: ConduitCallConnection) {
        synchronized(connections) { connections[callId] = connection }
    }

    internal fun unregister(callId: Int) {
        synchronized(connections) { connections.remove(callId) }
    }

    private fun phoneAccountHandle(context: Context): PhoneAccountHandle =
        PhoneAccountHandle(ComponentName(context, ConduitConnectionService::class.java), ACCOUNT_ID)

    /** Registers Hermes' account once: a self-managed one, so the app rings and answers its calls itself. */
    @Suppress("DEPRECATION") // The icon on the builder is the one phones draw beside the account.
    private fun ensureAccount(context: Context, telecom: TelecomManager, handle: PhoneAccountHandle): Boolean {
        if (registered) return true
        val account = PhoneAccount.builder(handle, LABEL)
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .setIcon(Icon.createWithResource(context.applicationContext, app.conduit.android.R.drawable.ic_stat_conduit))
            .setShortDescription(tr("Calls from Hermes"))
            .build()
        telecom.registerPhoneAccount(account)
        registered = true
        return true
    }
}

/**
 * A call this phone answered through [ConduitCallManager], held until its
 * chat's screen is composed: the voice conversation opens there once, then
 * ends the call on close (iOS keeps the CallKit call for as long as the voice
 * conversation runs). Kept here rather than on the tap because the chat may
 * already be on screen, where the tap only has to wake it.
 */
object CallVoiceStart {

    private val lock = Any()
    private val _pending = MutableStateFlow<Map<String, Int?>>(emptyMap())

    /** The answered calls still waiting for a chat, by its stored id. */
    val pending: StateFlow<Map<String, Int?>> = _pending.asStateFlow()

    /** [callId] is null for a call with no Telecom connection to end (ringing through the notification). */
    fun put(sessionId: String, callId: Int?) {
        if (sessionId.isBlank()) return
        synchronized(lock) { _pending.value = _pending.value + (sessionId to callId) }
    }

    /** Takes the call waiting for [sessionId], once; null when nothing waits. */
    fun take(sessionId: String): Pending? = synchronized(lock) {
        if (!_pending.value.containsKey(sessionId)) return null
        val callId = _pending.value[sessionId]
        _pending.value = _pending.value - sessionId
        Pending(callId)
    }

    /** Takes the first call waiting for any id in [sessionIds], once; null when nothing waits. */
    fun takeMatching(sessionIds: Collection<String>): Pending? = synchronized(lock) {
        val matched = sessionIds.firstOrNull { it.isNotBlank() && _pending.value.containsKey(it) } ?: return null
        val callId = _pending.value[matched]
        _pending.value = _pending.value - matched
        Pending(callId)
    }

    /** An answered call: [callId] null when there is no connection to end. */
    data class Pending(val callId: Int?)
}
