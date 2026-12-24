package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Where a message was sent from (iOS `TurnSurface.swift`). `prompt.submit` refuses keys Hermes doesn't
 * know, so just before it goes the `conduit_push` plugin is told apart from it, and tells the bot. The
 * plugin finds the turn by the hash of exactly the text `prompt.submit` sends.
 */
internal object TurnSurface {
    /** The plugin takes `android` (0.338.0); it took reports and discards long before that. */
    const val CAPABILITY = "turn-surface-android"
    const val PATH = "${NotifierPluginCapabilities.CONDUIT_PUSH_PREFIX}turn-surface"
    const val DISCARD_PATH = "$PATH/discard"

    /** The longest a send waits for the plugin: without the report the bot only isn't told. */
    const val WAIT_MS = 600L

    /** Pauses before each try of a discard. */
    val DISCARD_DELAYS_MS = listOf(0L, 1_000L, 3_000L, 9_000L)

    /** [heard]: Read replies aloud will read the reply to a typed message. */
    fun report(liveId: String, text: String, spoken: Boolean, heard: Boolean): JsonObject = buildJsonObject {
        discard(liveId, text).forEach { (key, value) -> put(key, value) }
        put("surface", "android")
        put("input", if (spoken) "spoken" else "typed")
        if (heard && !spoken) put("heard", true)
    }

    fun discard(liveId: String, text: String): JsonObject = buildJsonObject {
        put("session_id", liveId)
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        put("text_sha256", hash.joinToString("") { "%02x".format(it) })
    }

    /** False once the plugin itself refused the discard. */
    fun discardMayGoLater(error: Throwable): Boolean =
        error !is DashboardHttpException || error.status !in 400..499 || error.status == 408 || error.status == 429
}
