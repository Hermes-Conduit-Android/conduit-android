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
 * decrypts and draws it itself ([PushNotifier]).
 */
class ConduitMessagingService : FirebaseMessagingService() {

    override fun onCreate() {
        // A push can be what starts this process (app killed, FCM wakes
        // it): the superclass looks up the default Firebase app as it is
        // created, so a stored runtime config gets its chance to become
        // that app first. Application startup already does this when a
        // config is stored; this is the same idempotent call for a
        // service that starts any other way. With neither a baked-in app
        // nor a stored config there is nothing to initialize — the
        // superclass then has no app to find, exactly as before.
        val app = application as? ConduitApp
        val storedConfig = try {
            app?.pushStore?.firebaseRuntimeConfig
        } catch (t: Throwable) {
            null
        }
        FirebaseRuntime.ensureInitialized(applicationContext, storedConfig)
        try {
            super.onCreate()
        } catch (t: Throwable) {
            // No Firebase app in this build: there is no messaging client
            // to prepare, and nothing about the failure may carry a
            // configuration value into the log.
            Log.w("ConduitPush", "Firebase messaging is not available in this build")
        }
    }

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
