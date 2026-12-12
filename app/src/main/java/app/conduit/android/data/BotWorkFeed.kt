package app.conduit.android.data

import kotlinx.serialization.json.JsonObject

/**
 * One bot's work as the notifier plugin lists it (`GET /api/plugins/conduit_push/workstreams`,
 * iOS `BotWorkstreamsClient.list` and `BotWorkSnapshot.init(response:)`).
 *
 * Delegates to [BotWorkSnapshot.parse] in `BotWorkModels.kt` while preserving the existing
 * [PATH] constant and 1-argument [snapshot] entry point used by `BotsViewModel`, `SessionsScreen`,
 * and existing tests.
 */
object BotWorkFeed {
    const val PATH = BotWorkApi.WORKSTREAMS_PATH

    /** Null unless the answer is the plugin's list (`ok: true` and a `work` array). */
    fun snapshot(response: JsonObject, profile: String = ""): BotWorkSnapshot? =
        BotWorkSnapshot.parse(response, profile = profile)
}
