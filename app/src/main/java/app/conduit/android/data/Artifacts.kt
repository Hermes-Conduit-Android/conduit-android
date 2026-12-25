package app.conduit.android.data

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Something a chat produced that the user may want to open again: a file
 * Hermes sent or wrote, an HTML page it drew, a file the user attached, or a
 * link in a reply. The host's notifier plugin lists them (plugin 0.40+,
 * capability `artifacts`) from the profile's session store. Ported from iOS
 * `ArtifactItem` (`Artifacts.swift:4-99`).
 */
data class ArtifactItem(
    val kind: ArtifactKind,
    val source: ArtifactSource,
    val name: String,
    /** The file on the Hermes host, for everything but links. */
    val path: String?,
    val url: String?,
    val host: String?,
    /** False when the host no longer has the file. */
    val exists: Boolean,
    val size: Long?,
    val sessionId: String,
    val sessionTitle: String,
    /** Hermes' `messages.id` of the message it came from. */
    val messageId: Int,
    /** Seconds since 1970, as the host sends `timestamp`. */
    val date: Double,
    /** The combined dashboard it is on, where the page lists several. */
    val dashboardId: String? = null,
) {
    /** The file to open: the original while the host has it (iOS' kept copy isn't ported). */
    val openPath: String? get() = if (exists) path else null

    /** Whether a tap can open it: a link, or a file still on the host. */
    val canOpen: Boolean get() = (url != null && path == null) || openPath != null

    /** One path or URL is one artifact, listed at its newest mention. */
    val id: String get() = dashboardId?.let { "$it|" }.orEmpty() + (path ?: url ?: "$messageId|$name")

    val isVisual: Boolean get() = kind == ArtifactKind.Image || kind == ArtifactKind.Video
}

/** A day's artifacts, under one heading (iOS `ArtifactDay`). */
data class ArtifactDay(val day: Long, val items: List<ArtifactItem>)

/** One page of artifacts and where the next one starts (iOS `ArtifactPage`). */
data class ArtifactPage(
    val items: List<ArtifactItem>,
    /** Nil once the history is read to its start. */
    val nextBefore: Int?,
)

/** The artifact's kind, as the host names it (iOS `ArtifactItem.Kind`). */
enum class ArtifactKind(val raw: String, private val titleEn: String) {
    Image("image", "Image"),
    Video("video", "Video"),
    Audio("audio", "Audio"),
    Page("page", "Page"),
    Document("document", "Document"),
    File("file", "File"),
    Link("link", "Link");

    /** The word a row says, translated like iOS' tables. */
    val title: String get() = tr(titleEn)

    companion object {
        fun from(raw: String?): ArtifactKind? = ArtifactKind.entries.firstOrNull { it.raw == raw }
    }
}

/** How the artifact reached the chat (iOS `ArtifactItem.Source`). */
enum class ArtifactSource(val raw: String) {
    /** Sent with a `MEDIA:` tag. */
    Delivered("delivered"),

    /** Drawn in place with `::preview{file=…}`. */
    Preview("preview"),

    /** Written by one of Hermes' tools. */
    Written("written"),

    /** A file the user sent. */
    Attached("attached"),

    /** A web link in a reply. */
    Link("link");

    companion object {
        fun from(raw: String?): ArtifactSource? = ArtifactSource.entries.firstOrNull { it.raw == raw }
    }
}

/**
 * The chips over an artifact list (iOS `ArtifactFilter`). iOS offers Videos
 * and Audios only once every store's plugin reports the `artifact-video-audio`
 * capability; this app doesn't read the plugin's status, so it keeps the five
 * chips a host from before those groups has (`legacy`): Images lists videos
 * and Files lists audio.
 */
enum class ArtifactFilter(val hostKind: String?, private val titleEn: String) {
    All(null, "All"),
    Images("images", "Images"),
    Videos("videos", "Videos"),
    Audios("audios", "Audios"),
    Pages("pages", "Pages"),
    Files("files", "Files"),
    Links("links", "Links");

    val title: String get() = tr(titleEn)

    /** The five chips a host from before the video and audio groups has. */
    companion object {
        val legacy: List<ArtifactFilter> = listOf(
            ArtifactFilter.All,
            ArtifactFilter.Images,
            ArtifactFilter.Pages,
            ArtifactFilter.Files,
            ArtifactFilter.Links,
        )

        fun includes(filter: ArtifactFilter, kind: ArtifactKind): Boolean = when (filter) {
            ArtifactFilter.All -> true
            ArtifactFilter.Images -> kind == ArtifactKind.Image || kind == ArtifactKind.Video
            ArtifactFilter.Videos -> kind == ArtifactKind.Video
            ArtifactFilter.Audios -> kind == ArtifactKind.Audio
            ArtifactFilter.Pages -> kind == ArtifactKind.Page
            ArtifactFilter.Files ->
                kind == ArtifactKind.Audio || kind == ArtifactKind.Document || kind == ArtifactKind.File
            ArtifactFilter.Links -> kind == ArtifactKind.Link
        }
    }
}

/** How tapping an artifact opens it (iOS `open(_:)`, V2ArtifactsViews.swift:1050-1180). */
enum class ArtifactOpenKind {
    /** A web address, opened in the browser. */
    Link,

    /** A picture, opened among the list's pictures. */
    Image,

    /** An HTML page, drawn full screen. */
    Page,

    /** Markdown, drawn in the text reader. */
    Markdown,

    /** Any other text file, with line numbers. */
    Text,

    /** Every other file: fetched and opened in whatever app takes it. */
    File,
}

/** The list's parsers and pure rules, after iOS `Artifacts.swift`. */
object ArtifactParse {

    /**
     * A page of the list; null when the answer isn't one (iOS `ArtifactsClient.parse`).
     * An older plugin lists missing files whatever it was asked, so
     * [showMissing] filters them out here too.
     */
    fun page(result: JsonElement, showMissing: Boolean = true): ArtifactPage? {
        val obj = result as? JsonObject ?: return null
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val rows = obj["items"] as? JsonArray ?: return null
        val items = rows.mapNotNull { item(it) }.filter { showMissing || it.exists }
        return ArtifactPage(
            items = merge(emptyList(), items),
            nextBefore = int(obj["next_before"]),
        )
    }

    /** One row; a file needs its path and a link needs a web address (iOS `ArtifactItem.init`). */
    fun item(row: JsonElement): ArtifactItem? {
        val obj = row as? JsonObject ?: return null
        val kind = ArtifactKind.from(text(obj["kind"])) ?: return null
        val source = ArtifactSource.from(text(obj["source"])) ?: return null
        val sessionId = text(obj["session_id"])?.takeIf { it.isNotEmpty() } ?: return null
        val messageId = int(obj["message_id"]) ?: return null
        val timestamp = number(obj["timestamp"]) ?: return null
        val path = text(obj["path"])?.takeIf { it.isNotEmpty() }
        val url = text(obj["url"])?.takeIf { it.isNotEmpty() }?.let(::webUrl)
        if (source == ArtifactSource.Link) {
            if (url == null) return null
        } else if (path == null) {
            return null
        }
        val rawName = text(obj["name"])?.trim().orEmpty()
        val name = rawName.ifEmpty {
            path?.let { WorkspacePaths.name(it) } ?: url?.let(::hostOf) ?: ""
        }
        return ArtifactItem(
            kind = kind,
            source = source,
            name = name,
            path = path,
            url = url,
            host = text(obj["host"]),
            // A link has no file to miss.
            exists = source == ArtifactSource.Link ||
                ((obj["exists"] as? JsonPrimitive)?.booleanOrNull ?: true),
            size = number(obj["size"])?.toLong(),
            sessionId = sessionId,
            sessionTitle = text(obj["session_title"]).orEmpty(),
            messageId = messageId,
            date = timestamp,
        )
    }

    /** [older] appended to [items], each artifact once (iOS `ArtifactsClient.merged`). */
    fun merge(items: List<ArtifactItem>, older: List<ArtifactItem>): List<ArtifactItem> {
        val seen = items.mapTo(HashSet()) { it.id }
        return items + older.filter { seen.add(it.id) }
    }

    /**
     * Several dashboards' lists as one, newest first. While one has older pages left, nothing older
     * than it has read shows yet, so its next page never lands above what is being read.
     */
    fun combine(lists: List<ArtifactPage>): List<ArtifactItem> {
        lists.singleOrNull()?.let { return it.items }
        val horizon = lists.filter { it.nextBefore != null }.mapNotNull { it.items.lastOrNull()?.date }.maxOrNull()
        return lists.flatMap { it.items }
            .filter { horizon == null || it.date >= horizon }
            .sortedByDescending { it.date }
    }

    /** Items grouped by the calendar day they came from, newest first (iOS `ArtifactsClient.days`). */
    fun days(
        items: List<ArtifactItem>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ArtifactDay> {
        val order = ArrayList<Long>()
        val groups = LinkedHashMap<Long, MutableList<ArtifactItem>>()
        for (item in items) {
            val day = startOfDay(item.date, zone)
            if (groups[day] == null) order.add(day)
            groups.getOrPut(day) { ArrayList() }.add(item)
        }
        return order.map { ArtifactDay(it, groups[it].orEmpty()) }
    }

    internal fun startOfDay(epochSeconds: Double, zone: ZoneId): Long =
        Instant.ofEpochMilli((epochSeconds * 1000).toLong()).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()

    /** An `http(s)` address, else null (iOS requires a web scheme). */
    fun webUrl(value: String): String? {
        val scheme = value.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        return value.takeIf { runCatching { java.net.URI(it) }.isSuccess }
    }

    private fun hostOf(value: String): String? =
        runCatching { java.net.URI(value).host }.getOrNull()

    private fun text(el: JsonElement?): String? = when (el) {
        null, JsonNull -> null
        is JsonPrimitive -> el.contentOrNull
        else -> null
    }

    private fun number(el: JsonElement?): Double? {
        val primitive = el as? JsonPrimitive ?: return null
        return primitive.doubleOrNull ?: primitive.longOrNull?.toDouble()
    }

    private fun int(el: JsonElement?): Int? {
        val primitive = el as? JsonPrimitive ?: return null
        return primitive.intOrNull ?: primitive.longOrNull?.toInt() ?: primitive.doubleOrNull?.toInt()
    }
}

/**
 * The list's reading rules that are not JSON: how a row opens, its day's
 * heading, a file's type, and a data URL's text. Ported from iOS
 * `V2ArtifactsViews.swift` and `WorkspaceFileKind`.
 */
object ArtifactLogic {

    /** iOS `WorkspaceFileKind.quickLookTypes`: files that don't read as text. */
    val binaryTypes = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "bmp", "tiff", "tif", "ico", "pdf",
        "mp3", "m2a", "m4a", "wav", "aac", "flac", "ogg", "oga", "opus", "caf", "aiff", "aif",
        "mp4", "mov", "m4v", "webm",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "key", "pages", "numbers", "rtf",
        "zip", "tar", "gz", "tgz", "7z", "rar", "dmg", "epub", "usdz",
    )

    private val markdownTypes = setOf("md", "markdown", "mdown")
    private val pageTypes = setOf("html", "htm", "xhtml")

    /** How a tap opens [item] (iOS `open(_:)`, V2ArtifactsViews.swift:1050-1120). */
    fun openKind(kind: ArtifactKind, name: String): ArtifactOpenKind {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            kind == ArtifactKind.Link -> ArtifactOpenKind.Link
            kind == ArtifactKind.Image -> ArtifactOpenKind.Image
            kind == ArtifactKind.Page -> ArtifactOpenKind.Page
            ext in markdownTypes -> ArtifactOpenKind.Markdown
            ext in pageTypes -> ArtifactOpenKind.Page
            (kind == ArtifactKind.Document || kind == ArtifactKind.File) && ext !in binaryTypes ->
                ArtifactOpenKind.Text
            else -> ArtifactOpenKind.File
        }
    }

    /**
     * A day section's heading (iOS `dayTitle`, V2ArtifactsViews.swift:820-833):
     * Today, Yesterday, else the day's name and date, in the phone's own words.
     */
    fun dayTitle(
        dayStartMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        locale: Locale = Locale.getDefault(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val day = Instant.ofEpochMilli(dayStartMillis).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return when {
            day == today -> tr("Today")
            day == today.minusDays(1) -> tr("Yesterday")
            day.year == today.year -> DateTimeFormatter.ofPattern("EEEE, MMMM d", locale).format(day)
            else -> DateTimeFormatter.ofPattern("MMMM d, y", locale).format(day)
        }
    }

    /**
     * The file's text from the host's data URL, or null when it isn't valid
     * UTF-8 text of the gateway's 16 MB read (iOS `MarkdownArtifact.loadPlainText`).
     */
    fun decodedText(dataUrl: String): String? {
        val data = DataURLLimits.decodeBase64DataUrl(dataUrl) ?: return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** The type a file is shared or saved as, from its name. */
    fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "html", "htm" -> "text/html"
        "md", "markdown" -> "text/markdown"
        "txt", "log" -> "text/plain"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }
}
