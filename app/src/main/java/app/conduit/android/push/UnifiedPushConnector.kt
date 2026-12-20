package app.conduit.android.push

import android.app.BroadcastOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.conduit.android.data.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Pure-Kotlin UnifiedPush Android intent protocol constants, validation, and
 * payload decoding (`org.unifiedpush.android.*`), with zero third-party SDK
 * dependencies.
 */
object UnifiedPushProtocol {
    // Connector -> Distributor actions
    const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"
    const val ACTION_MESSAGE_ACK = "org.unifiedpush.android.distributor.MESSAGE_ACK"

    // Distributor -> Connector actions
    const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
    const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
    const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"
    const val ACTION_MESSAGE = "org.unifiedpush.android.connector.MESSAGE"
    const val ACTION_RAISE_TO_FOREGROUND = "org.unifiedpush.android.connector.RAISE_TO_FOREGROUND"

    const val ACTION_DUMMY_APP = "org.unifiedpush.dummy_app"
    const val FEATURE_BYTES_MESSAGE = "org.unifiedpush.android.distributor.feature.BYTES_MESSAGE"

    // Standard UnifiedPush extras
    const val EXTRA_TOKEN = "token"
    const val EXTRA_APPLICATION = "application"
    const val EXTRA_PI = "pi"
    const val EXTRA_FEATURES = "features"
    const val EXTRA_REASON = "reason"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_BYTES_MESSAGE = "bytesMessage"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_ID = "id"

    /** Decoded incoming UnifiedPush distributor broadcast event. */
    sealed interface Event {
        val token: String?

        data class NewEndpoint(override val token: String?, val endpoint: String, val messageId: String? = null) : Event
        data class RegistrationFailed(override val token: String?, val reason: String?) : Event
        data class Unregistered(override val token: String?) : Event
        data class Message(
            override val token: String?,
            val payload: JsonObject,
            val collapseId: String?,
            val messageId: String? = null,
        ) : Event
    }

    /**
     * Parses a raw UnifiedPush broadcast into a typed [Event], or null when
     * the action is unknown or the payload/endpoint is invalid.
     */
    fun parseEvent(
        action: String?,
        token: String?,
        endpoint: String?,
        messageBytes: ByteArray?,
        messageText: String?,
        id: String?,
        reason: String? = null,
        webPushKeys: WebPushKeyPair? = null,
    ): Event? = when (action) {
        ACTION_NEW_ENDPOINT -> {
            val valid = validateEndpoint(endpoint) ?: return null
            Event.NewEndpoint(token = token?.takeIf { it.isNotBlank() }, endpoint = valid, messageId = id?.trim()?.takeIf { it.isNotEmpty() })
        }
        ACTION_REGISTRATION_FAILED -> {
            Event.RegistrationFailed(
                token = token?.takeIf { it.isNotBlank() },
                reason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: messageText?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        ACTION_UNREGISTERED -> {
            Event.Unregistered(token = token?.takeIf { it.isNotBlank() })
        }
        ACTION_MESSAGE -> {
            val (payload, envelopeCollapseId) = parseMessageEnvelope(messageBytes, messageText, webPushKeys) ?: return null
            val cleanId = id?.trim()?.takeIf { it.isNotEmpty() }
            val collapseId = cleanId
                ?: envelopeCollapseId
                ?: (payload["collapse_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            Event.Message(
                token = token?.takeIf { it.isNotBlank() },
                payload = payload,
                collapseId = collapseId,
                messageId = cleanId,
            )
        }
        else -> null
    }

    /**
     * Parses a UnifiedPush message body (`bytesMessage` in UnifiedPush v2, or
     * string `message` in v1) into `(payload, collapseId)`, preserving any
     * outer `collapse_id` before unwrapping `"payload"` (supporting both a
     * nested JSON object and a legacy JSON-encoded string).
     */
    fun parseMessageEnvelope(bytes: ByteArray?, text: String?, webPushKeys: WebPushKeyPair? = null): Pair<JsonObject, String?>? {
        val raw = when {
            bytes != null && bytes.isNotEmpty() -> (webPushKeys?.let { WebPushCrypto.decrypt(bytes, it) } ?: bytes).toString(Charsets.UTF_8)
            !text.isNullOrBlank() -> text
            else -> return null
        }.trim()
        if (raw.isEmpty()) return null
        val outer = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null

        val outerCollapseId = (outer["collapse_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val inner = when (val wrapped = outer["payload"]) {
            is JsonObject -> wrapped
            is JsonPrimitive -> if (wrapped.isString && !wrapped.contentOrNull.isNullOrBlank()) {
                try {
                    Json.parseToJsonElement(wrapped.contentOrNull!!) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                null
            }
            else -> null
        }
        return (inner ?: outer) to outerCollapseId
    }

    /**
     * Parses a UnifiedPush message body into its unwrapped [JsonObject] payload.
     */
    fun parseMessagePayload(bytes: ByteArray?, text: String?): JsonObject? =
        parseMessageEnvelope(bytes, text)?.first

    /**
     * Validates a UnifiedPush endpoint URL: must be HTTPS (or loopback HTTP
     * for local development), matching [RelayClient.allowsCredentialTransport].
     */
    fun validateEndpoint(url: String?): String? {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        return if (RelayClient.allowsCredentialTransport(parsed)) trimmed else null
    }

    /**
     * Verifies a distributor broadcast carries our registration token, failing
     * closed when no connector token is established so unrelated apps cannot
     * spoof events when UnifiedPush is not configured.
     */
    fun tokenMatches(expected: String?, received: String?): Boolean {
        val saved = expected?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return received?.trim() == saved
    }
}

/** Seam for UnifiedPush distributor discovery and registration so [PushService] stays pure-JVM testable. */
interface UnifiedPushController {
    fun availableDistributors(): List<UnifiedPushDistributor>
    fun register(distributorPackage: String): Boolean
    fun unregister()
}

/** Default no-op controller used in pure-JVM tests without an Android [Context]. */
object NoOpUnifiedPushController : UnifiedPushController {
    override fun availableDistributors(): List<UnifiedPushDistributor> = emptyList()
    override fun register(distributorPackage: String): Boolean = false
    override fun unregister() = Unit
}

/**
 * Android intent implementation of the UnifiedPush connector spec (works with
 * ntfy, NextPush, Sunup, and any compliant distributor without an external SDK).
 */
class UnifiedPushConnector(
    private val context: Context,
    private val store: PushStore,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : UnifiedPushController {

    override fun availableDistributors(): List<UnifiedPushDistributor> {
        val pm = context.packageManager
        val intent = Intent(UnifiedPushProtocol.ACTION_REGISTER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryBroadcastReceivers(intent, 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not query UnifiedPush distributors: ${t.javaClass.simpleName}")
            return emptyList()
        }
        val seen = LinkedHashMap<String, UnifiedPushDistributor>()
        for (info in resolved) {
            val activityInfo = info.activityInfo ?: continue
            val pkg = activityInfo.packageName?.takeIf { it.isNotBlank() } ?: continue
            if (!activityInfo.exported && pkg != context.packageName) continue
            if (pkg in seen) continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: pkg
            seen[pkg] = UnifiedPushDistributor(packageName = pkg, label = label)
        }
        return seen.values.sortedBy { it.label.lowercase() }
    }

    override fun register(distributorPackage: String): Boolean {
        val target = distributorPackage.trim().takeIf { it.isNotEmpty() } ?: return false
        val previous = store.unifiedPushDistributor
        val switchingDistributor = previous != null && previous != target
        if (switchingDistributor) {
            sendUnregister(previous, store.unifiedPushToken)
            store.unifiedPushEndpoint = null
            store.unifiedPushToken = null
        }
        val token = store.unifiedPushToken?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { store.unifiedPushToken = it }
        store.unifiedPushDistributor = target
        return sendDistributorBroadcast(context, UnifiedPushProtocol.ACTION_REGISTER, target, token, sdkInt) {
            val pi = PendingIntent.getBroadcast(context, 0, Intent(UnifiedPushProtocol.ACTION_DUMMY_APP), PendingIntent.FLAG_IMMUTABLE)
            putExtra(UnifiedPushProtocol.EXTRA_APPLICATION, context.packageName)
            putExtra(UnifiedPushProtocol.EXTRA_MESSAGE, tr("Conduit notifications"))
            putExtra(UnifiedPushProtocol.EXTRA_FEATURES, arrayOf(UnifiedPushProtocol.FEATURE_BYTES_MESSAGE))
            putExtra(UnifiedPushProtocol.EXTRA_PI, pi)
        }
    }

    override fun unregister() {
        val distributor = store.unifiedPushDistributor
        val token = store.unifiedPushToken
        if (!distributor.isNullOrBlank()) {
            sendUnregister(distributor, token)
        }
        store.unifiedPushEndpoint = null
    }

    private fun sendUnregister(distributorPackage: String, token: String?) {
        sendDistributorBroadcast(context, UnifiedPushProtocol.ACTION_UNREGISTER, distributorPackage, token, sdkInt) {
            putExtra(UnifiedPushProtocol.EXTRA_APPLICATION, context.packageName)
        }
    }

    companion object {
        private const val TAG = "ConduitUnifiedPush"

        /** Sends `MESSAGE_ACK` (`token`, `id`) to [distributorPackage] per UnifiedPush AND_3. */
        fun sendMessageAck(context: Context, distributorPackage: String, token: String, messageId: String): Boolean {
            val cleanId = messageId.trim().takeIf { it.isNotEmpty() } ?: return false
            return sendDistributorBroadcast(context, UnifiedPushProtocol.ACTION_MESSAGE_ACK, distributorPackage, token) {
                putExtra(UnifiedPushProtocol.EXTRA_ID, cleanId)
            }
        }

        internal fun sendDistributorBroadcast(
            context: Context,
            action: String,
            distributorPackage: String,
            token: String?,
            sdkInt: Int = Build.VERSION.SDK_INT,
            configure: Intent.() -> Unit = {},
        ): Boolean {
            val target = distributorPackage.trim().takeIf { it.isNotEmpty() } ?: return false
            val cleanToken = token?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return try {
                val intent = Intent(action)
                    .setPackage(target)
                    .putExtra(UnifiedPushProtocol.EXTRA_TOKEN, cleanToken)
                    .apply(configure)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
                } else {
                    context.sendBroadcast(intent)
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "UnifiedPush $action broadcast failed: ${t.javaClass.simpleName}")
                false
            }
        }
    }
}
