package app.conduit.android.data

import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Which picture a bot wears (iOS `BotPictureRevisions`). Hermes' roster says only whether a bot has
 * one, and nothing is broadcast when it changes, so each roster read also asks the plugin for a
 * revision of every picture's file. A picture is read again once its revision moves.
 *
 * A host whose plugin has no such route falls back to the revision Hermes keeps for the bot's look:
 * both desktop apps write the look whenever they save a photo.
 */
object BotPictureRevisions {
    const val CAPABILITY = "bot-picture-revisions"
    const val PATH = "/api/plugins/conduit_push/profiles/avatars"

    /** The plugin's answer by bot name, or null when it isn't one. A bot without a picture is left out. */
    fun read(answer: JsonObject): Map<String, String>? = (answer["revisions"] as? JsonObject)
        ?.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { name to it } }
        ?.toMap()

    /** Each bot's revision from Hermes' own roster. */
    fun ofLooks(bots: List<BotProfile>): Map<String, String> =
        bots.mapNotNull { bot -> bot.botMetaRevision?.let { bot.name to "look:$it" } }.toMap()

    /** [snapshot] with each bot's picture named by [revisions]. */
    fun stamp(snapshot: BotRosterSnapshot, revisions: Map<String, String>): BotRosterSnapshot =
        snapshot.copy(bots = snapshot.bots.map { it.copy(pictureRevision = revisions[it.name]) })
}
