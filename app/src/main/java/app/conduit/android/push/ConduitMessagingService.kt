package app.conduit.android.push

import android.util.Log
import app.conduit.android.ConduitApp
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Firebase Cloud Messaging delivery, the Android counterpart of iOS's push
 * receipt and Notification Service Extension.
 *
 * The relay sends a data-only message (`relay/src/fcm.mjs`): `payload` is the
 * JSON of the APNs-shaped payload an iOS push would carry, so the app
 * decrypts and draws it itself ([PushNotifier]). [ConduitApp] has started
 * Firebase by the time a push creates this service.
 */
class ConduitMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val payload = data["payload"] ?: return
        val parsed = try {
            Json.parseToJsonElement(payload) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return
        val app = application as? ConduitApp ?: return
        // A token-challenge push is registration proof, never a notification:
        // its nonce completes the registration waiting on it (if any) instead
        // of being drawn, even when nobody is waiting anymore.
        if (TokenProofChallenges.isChallengePayload(parsed)) {
            TokenProofChallenges.nonceFromPayload(parsed)?.let { app.pushService.onTokenChallenge(it) }
            return
        }
        app.pushNotifier.handle(parsed, collapseId = data["collapse_id"]?.takeIf { it.isNotBlank() })
    }

    override fun onNewToken(token: String) {
        val app = application as? ConduitApp ?: return
        // A token that changes while notifications are on must reach the
        // relay, or its pushes stop arriving (iOS `didReceiveDeviceToken`).
        app.appScope.launch {
            try {
                app.pushService.tokenRefreshed(token)
            } catch (t: Throwable) {
                // The next launch's enable() sends it again.
                Log.w("ConduitPush", "couldn't tell the relay about this phone's new token", t)
            }
        }
    }
}
