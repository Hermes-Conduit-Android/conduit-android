package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.RequestBody
import java.io.IOException

/**
 * Files sent into a group chat room (iOS `GroupRoomFilesClient`,
 * `GroupRoomFiles.swift`). A room is not a session, so a chat's attach calls
 * can't stage them: the host's notifier plugin stores each upload
 * (`POST /api/plugins/conduit_push/room-files`) and hands back the `@file:`
 * line that goes above the message text.
 *
 * Not ported: Hermes' own room attachments (`groups.attachment.upload`), which
 * iOS prefers where the host has them; every file goes through the plugin here.
 * Reading a room's pictures back (`room-files/data-url`) is also not ported yet.
 */
object RoomFiles {
    const val PATH = "/api/plugins/conduit_push/room-files"
    const val READ_PATH = "/api/plugins/conduit_push/room-files/data-url"

    /** The largest file the host's plugin takes (its `ROOM_FILE_MAX_BYTES`). */
    const val MAXIMUM_MEGABYTES = 50

    /** The largest file Linked Rooms carry to other people's hosts (the plugin's `room_files_link.MAX_FILE_BYTES`). */
    const val LINKED_MAXIMUM_MEGABYTES = 16

    /** The room composer's staging limit: the user's attachment limit, never more than the room takes. */
    fun stagingLimit(preference: Int, roomCap: Int = MAXIMUM_MEGABYTES): Int = minOf(preference, roomCap)

    /** The cap that binds: a room with other people's agents carries files to their hosts, so 16 MB. */
    fun capMegabytes(hasPeerAgents: Boolean): Int = if (hasPeerAgents) LINKED_MAXIMUM_MEGABYTES else MAXIMUM_MEGABYTES

    /**
     * What the composer says about files over its limit. When the room's cap
     * is the one that binds, raising the Settings limit can't help, so the
     * message names the room's cap and offers no setting.
     */
    fun tooLargeMessage(names: List<String>, preference: Int, roomCap: Int = MAXIMUM_MEGABYTES): String {
        if (AttachmentSizeLimit.clampedMegabytes(preference) < roomCap) {
            return AttachmentSizeLimit.tooLargeMessage(names, preference)
        }
        val limit = roomCap.toString()
        if (roomCap == LINKED_MAXIMUM_MEGABYTES) {
            return if (names.size == 1) {
                trf("%s is larger than the %s MB a room with other people's agents can share with them.", names.first(), limit)
            } else {
                trf("These files are larger than the %s MB a room with other people's agents can share with them: %s.", limit, names.joinToString(", "))
            }
        }
        return if (names.size == 1) {
            trf("%s is larger than the %s MB a group room takes.", names.first(), limit)
        } else {
            trf("These files are larger than the %s MB a group room takes: %s.", limit, names.joinToString(", "))
        }
    }

    /** A file the plugin stored: `<hermes home>/conduit/room-files/<upload>/<name>`; only these are read back. */
    fun isStoredFile(path: String): Boolean {
        if (!path.startsWith("/")) return false
        val marker = "/conduit/room-files/"
        val at = path.lastIndexOf(marker)
        if (at < 0) return false
        val parts = path.substring(at + marker.length).split("/")
        return parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()
    }

    /** `@file:` references first, a blank line, then the typed text (iOS `promptText(_:fileReferences:)`). */
    fun promptText(text: String, references: List<String>): String {
        val joined = references.joinToString("\n")
        if (joined.isEmpty()) return text
        if (text.isBlank()) return joined
        return "$joined\n\n$text"
    }

    /** The host's `ref_text`, else one built from the stored path. */
    fun reference(response: JsonObject): String {
        if ((response["ok"] as? JsonPrimitive)?.booleanOrNull != true) throw RoomFileFailure.Malformed()
        return app.conduit.android.proto.Parse.fileAttachmentReference(response) ?: throw RoomFileFailure.Malformed()
    }
}

/** Why a room file didn't go (iOS `GroupRoomFilesClient.Failure`). */
sealed class RoomFileFailure(message: String) : IOException(message) {
    class Unreadable(name: String) : RoomFileFailure(trf("Could not prepare %s for upload.", name))
    class TooLarge(message: String) : RoomFileFailure(message)

    /** Nothing over the plugin's own cap is sent, so this is a proxy's. */
    class OverServerLimit(name: String) : RoomFileFailure(
        trf("%s is larger than your server takes in one upload. If Hermes is behind a proxy, raise the proxy's upload limit.", name),
    )
    class Malformed : RoomFileFailure(tr("The host's answer couldn't be read. Update the Conduit plugin and try again."))
    class NotConnected : RoomFileFailure(tr("Connect to Hermes to send files to this room."))
}

/** Sends one upload's body and returns the host's answer. */
fun interface RoomFileRequest {
    suspend fun post(path: String, body: RequestBody): JsonObject
}

/** Uploads a room message's staged files through the plugin (iOS `GroupRoomFilesClient.upload`). */
class RoomFilesClient(private val request: RoomFileRequest) {
    /**
     * Each attachment in order; returns their `@file:` references. Sends none when one is over
     * [capMegabytes], which drops when someone else's agent joins after the files were picked.
     */
    suspend fun upload(attachments: List<Attachment>, capMegabytes: Int = RoomFiles.MAXIMUM_MEGABYTES): List<String> {
        val tooLarge = attachments.filter { file ->
            !AttachmentSizeLimit.allows(AttachmentStaging.fileOf(file)?.length() ?: 0, capMegabytes)
        }
        if (tooLarge.isNotEmpty()) {
            throw RoomFileFailure.TooLarge(RoomFiles.tooLargeMessage(tooLarge.map { it.name }, capMegabytes, capMegabytes))
        }
        val references = ArrayList<String>()
        for (attachment in attachments) {
            val file = AttachmentStaging.fileOf(attachment)?.takeIf { it.length() > 0 }
                ?: throw RoomFileFailure.Unreadable(attachment.name)
            val body = Base64FileBody(buildJsonObject { put("name", attachment.name) }, "data_base64", file)
            val answer = try {
                request.post(RoomFiles.PATH, body)
            } catch (e: DashboardHttpException) {
                throw if (e.status == 413) RoomFileFailure.OverServerLimit(attachment.name) else e
            }
            references += RoomFiles.reference(answer)
        }
        return references
    }

    /** The text a room gets: references, a blank line, then what was typed. */
    suspend fun messageText(
        text: String, attachments: List<Attachment>, capMegabytes: Int = RoomFiles.MAXIMUM_MEGABYTES,
    ): String {
        if (attachments.isEmpty()) return text
        return RoomFiles.promptText(text.trim(), upload(attachments, capMegabytes))
    }
}
