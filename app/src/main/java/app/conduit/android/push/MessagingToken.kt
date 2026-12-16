package app.conduit.android.push

import android.content.Context
import app.conduit.android.data.tr
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The push token the messaging library assigns this install (iOS
 * `requestDeviceToken`).
 */
interface MessagingToken {
    /** Whether this messaging provider (e.g. Firebase) is available in this build/device. */
    fun isAvailable(): Boolean = true

    /** Whether this build carries a baked-in Firebase project (`google-services.json`). */
    fun hasBakedConfig(): Boolean = false

    /** The token this install registers with the relay. */
    suspend fun token(): String

    /** Forgets the token, so the relay's registration can't reach this phone again. */
    suspend fun delete()
}

/**
 * [MessagingToken] over Firebase Cloud Messaging.
 *
 * A build without `google-services.json` has no baked-in Firebase config, so
 * asking for a token throws a clear [PushException] instead of crashing: the
 * app still compiles and runs, notifications just can't use FCM unless the
 * user supplies a runtime Firebase configuration (see [FirebaseRuntimeConfig]).
 * When both exist, the stored runtime configuration overrides the baked one,
 * and clearing it falls back to the baked config in the same process.
 */
class FirebaseMessagingToken(
    private val context: Context,
    private val bakedConfigProvider: () -> FirebaseRuntimeConfig?,
    private val runtimeConfigProvider: () -> FirebaseRuntimeConfig? = { null },
) : MessagingToken {

    constructor(
        context: Context,
        runtimeConfigProvider: () -> FirebaseRuntimeConfig? = { null },
    ) : this(
        context = context,
        bakedConfigProvider = { FirebaseRuntime.bakedConfig(context) },
        runtimeConfigProvider = runtimeConfigProvider,
    )

    private val bakedConfig: FirebaseRuntimeConfig? by lazy {
        runCatching { bakedConfigProvider()?.normalized()?.takeIf { it.isValid() } }.getOrNull()
    }

    override fun hasBakedConfig(): Boolean = bakedConfig != null

    override fun isAvailable(): Boolean = FirebaseRuntime.isAvailable(
        bakedDefaultPresent = bakedConfig != null,
        storedConfig = runCatching { runtimeConfigProvider() }.getOrNull(),
    )

    override suspend fun token(): String {
        val messaging = messaging() ?: throw PushException(tr(NO_FIREBASE_MESSAGE))
        return suspendCancellableCoroutine { continuation ->
            messaging.token.addOnCompleteListener { task ->
                continuation.resumeWith(resolveTokenTask(task.isSuccessful, task.exception) { task.result })
            }
        }
    }

    override suspend fun delete() {
        // Fall back to an app this process already initialized when the
        // stored config is gone: clearing the config must not strand the
        // token undeleted in the same process.
        val messaging = messaging()
            ?: runCatching {
                if (FirebaseApp.getApps(context).isEmpty()) null else FirebaseMessaging.getInstance()
            }.getOrNull()
            ?: return
        suspendCancellableCoroutine { continuation ->
            messaging.deleteToken().addOnCompleteListener { continuation.resume(Unit) }
        }
    }

    /**
     * The default Firebase app's messaging client, or null when neither a
     * baked-in config nor a stored runtime config makes Firebase available on
     * this phone.
     */
    private fun messaging(): FirebaseMessaging? {
        val storedConfig = runCatching { runtimeConfigProvider() }.getOrNull()
        FirebaseRuntime.effectiveConfig(bakedConfig, storedConfig) ?: return null
        FirebaseRuntime.ensureInitialized(context, storedConfig, bakedConfig) ?: return null
        return try {
            FirebaseMessaging.getInstance()
        } catch (_: Throwable) {
            // No default app, a manifest missing the service, or Play services too
            // old: all say the same thing to the person turning this on.
            null
        }
    }

    internal companion object {
        private const val NO_FIREBASE_MESSAGE =
            "Notifications need Firebase in this build, and it doesn't have a google-services.json. Install a build that does."
        private const val TOKEN_FAILED_MESSAGE =
            "Conduit couldn't get this phone's notification token. Check Google Play services and this device's network connection, then try again."

        // Failed or cancelled Tasks throw on getResult(); read only after success.
        fun resolveTokenTask(
            isSuccessful: Boolean,
            exception: Throwable?,
            readResult: () -> String?,
        ): Result<String> {
            fun fail(cause: Throwable? = null) =
                Result.failure<String>(PushException(tr(TOKEN_FAILED_MESSAGE), cause))
            if (!isSuccessful || exception != null) return fail(exception)
            val token = try { readResult() } catch (e: Exception) { return fail(e) }
            return if (!token.isNullOrBlank()) Result.success(token) else fail()
        }
    }
}
