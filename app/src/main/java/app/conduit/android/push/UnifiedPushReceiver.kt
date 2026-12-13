package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.conduit.android.ConduitApp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Receives UnifiedPush distributor broadcasts (`NEW_ENDPOINT`, `UNREGISTERED`,
 * `REGISTRATION_FAILED`, and `MESSAGE`) without any third-party SDK.
 *
 * Incoming push messages pass straight through [PushNotifier.handle], which
 * opens `conduit_e2e` envelopes via [NotificationE2E] (with replay and
 * downgrade protection) or renders legacy JSON payloads when keyless.
 */
class UnifiedPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? ConduitApp ?: return
        handleBroadcast(
            context,
            intent,
            app.pushStore,
            onEndpoint = { endpoint ->
                val pending = goAsync()
                app.appScope.launch {
                    try {
                        app.pushService.onUnifiedPushEndpoint(endpoint)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed handling UnifiedPush endpoint update: ${t.javaClass.simpleName}")
                    } finally {
                        pending.finish()
                    }
                }
            },
            onUnregistered = app.pushService::onUnifiedPushUnregistered,
            onRegistrationFailed = app.pushService::onUnifiedPushRegistrationFailed,
            onTokenChallenge = app.pushService::onTokenChallenge,
            onMessage = { payload, collapseId -> app.pushNotifier.handle(payload, collapseId = collapseId) },
        )
    }

    internal fun handleBroadcast(
        context: Context,
        intent: Intent,
        store: PushStore,
        onEndpoint: (String) -> Unit,
        onUnregistered: () -> Unit,
        onRegistrationFailed: (String?) -> Unit,
        onTokenChallenge: (String) -> Unit,
        onMessage: (JsonObject, String?) -> Unit,
    ) {
        val action = intent.action?.takeIf { it in KNOWN_ACTIONS } ?: return
        val distributor = store.unifiedPushDistributor?.takeIf { it.isNotBlank() }
        if (distributor == null) {
            Log.w(TAG, "Ignored UnifiedPush broadcast while no distributor is configured")
            return
        }
        val incomingToken = intent.getStringExtra(UnifiedPushProtocol.EXTRA_TOKEN)
        if (!UnifiedPushProtocol.tokenMatches(store.unifiedPushToken, incomingToken)) {
            Log.w(TAG, "Ignored UnifiedPush broadcast with unexpected token")
            return
        }

        val messageId = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val event = UnifiedPushProtocol.parseEvent(
            action = action,
            token = incomingToken,
            endpoint = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ENDPOINT),
            messageBytes = intent.getByteArrayExtra(UnifiedPushProtocol.EXTRA_BYTES_MESSAGE),
            messageText = intent.getStringExtra(UnifiedPushProtocol.EXTRA_MESSAGE),
            id = messageId,
            reason = intent.getStringExtra(UnifiedPushProtocol.EXTRA_REASON),
            webPushKeys = store.unifiedPushWebPushKeys,
        )
        if (messageId != null && (action == UnifiedPushProtocol.ACTION_MESSAGE || event is UnifiedPushProtocol.Event.NewEndpoint)) {
            UnifiedPushConnector.sendMessageAck(context, distributor, incomingToken!!, messageId)
        }
        if (event == null) return
        when (event) {
            is UnifiedPushProtocol.Event.NewEndpoint -> onEndpoint(event.endpoint)
            is UnifiedPushProtocol.Event.Unregistered -> onUnregistered()
            is UnifiedPushProtocol.Event.RegistrationFailed -> {
                if (!store.unifiedPushEndpoint.isNullOrBlank()) {
                    Log.d(TAG, "Ignored UnifiedPush REGISTRATION_FAILED (${event.reason ?: "unknown"}): endpoint already received")
                    return
                }
                Log.w(TAG, "UnifiedPush registration failed: ${event.reason ?: "unknown"}")
                onRegistrationFailed(event.reason)
            }
            is UnifiedPushProtocol.Event.Message -> {
                if (TokenProofChallenges.isChallengePayload(event.payload)) {
                    TokenProofChallenges.nonceFromPayload(event.payload)?.let(onTokenChallenge)
                    return
                }
                onMessage(event.payload, event.collapseId)
            }
        }
    }

    private companion object {
        const val TAG = "ConduitUnifiedPush"
        val KNOWN_ACTIONS = setOf(
            UnifiedPushProtocol.ACTION_NEW_ENDPOINT, UnifiedPushProtocol.ACTION_REGISTRATION_FAILED,
            UnifiedPushProtocol.ACTION_UNREGISTERED, UnifiedPushProtocol.ACTION_MESSAGE,
        )
    }
}
