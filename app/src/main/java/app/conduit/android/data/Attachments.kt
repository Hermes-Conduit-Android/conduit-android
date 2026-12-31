package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.max

/**
 * Attachments a chat message carries, and the composer's rules for staging
 * them. Port of iOS `ComposerAttachments.swift`, `DataURLLimits.swift`,
 * `PastedTextAttachment.swift` and `AttachmentHelper.swift`.
 *
 * The policy here is pure (no Android framework classes) so it is unit
 * tested on the JVM; [AttachmentStaging] is the only part that touches
 * Android's content provider and files.
 */
enum class AttachmentKind { Image, Video, Document }

/**
 * One staged attachment: a file on this phone that a send uploads.
 * iOS `Attachment` (`Models.swift`); [uri] is an absolute `file://` URL.
 */
data class Attachment(
    val id: String,
    val name: String,
    val uri: String,
    val mimeType: String,
    val kind: AttachmentKind,
    val byteCount: Long? = null,
    /** A long paste's first words, for its chip (`PastedText.chipPreview`). */
    val preview: String? = null,
) {
    /** What the chip calls it: a long paste reads "Pasted text". */
    val displayName: String get() = AttachmentTypePolicy.displayName(this)

    /** The chip's second line, e.g. "JPG · 1.2 MB". */
    val detail: String get() = AttachmentTypePolicy.detailLabel(this)
}

/**
 * The largest file Conduit stages for upload. Device-only preference. The
 * default is all Hermes takes: iOS and Hermes Desktop start at 16 MB because
 * they hold a file in memory to send it, and here a large one is streamed.
 */
object AttachmentSizeLimit {
    /**
     * The largest file sent as base64 in one JSON-RPC frame (`Connection.attachFile`). OkHttp
     * closes the socket on a message over 16 MB, which base64 fills with 12 MB of file.
     */
    const val INLINE_MAXIMUM_MEGABYTES = 11

    /** What the upload route for larger files takes (`Connection.uploadFile`); iOS sends 256 MB in one frame. */
    const val HOST_MAXIMUM_MEGABYTES = 100
    const val DEFAULT_MEGABYTES = HOST_MAXIMUM_MEGABYTES
    val CHOICES = listOf(8, 16, 32, 64, 100)

    fun clampedMegabytes(value: Int): Int =
        if (value <= 0) DEFAULT_MEGABYTES else minOf(value, HOST_MAXIMUM_MEGABYTES)

    fun byteLimit(megabytes: Int = DEFAULT_MEGABYTES): Long =
        clampedMegabytes(megabytes).toLong() * 1024L * 1024L

    fun allows(byteCount: Long, megabytes: Int = DEFAULT_MEGABYTES): Boolean =
        byteCount <= byteLimit(megabytes)

    /** Binary, like the limit, so a file at exactly 16 MB reads "16 MB". */
    fun formattedSize(byteCount: Long): String {
        if (byteCount < 0) return "0 bytes"
        val kilobyte = 1024.0
        val megabyte = kilobyte * 1024
        val gigabyte = megabyte * 1024
        return when {
            byteCount >= gigabyte -> oneDecimal(byteCount / gigabyte) + " GB"
            byteCount >= megabyte -> oneDecimal(byteCount / megabyte) + " MB"
            byteCount >= kilobyte -> Math.round(byteCount / kilobyte).toString() + " KB"
            byteCount == 1L -> "1 byte"
            else -> "$byteCount bytes"
        }
    }

    private fun oneDecimal(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        return if (rounded == Math.floor(rounded)) rounded.toInt().toString()
        else String.format(Locale.US, "%.1f", rounded)
    }

    /**
     * iOS' words for a refused file (`tooLargeMessage`, ComposerAttachments.swift:51-60),
     * copied verbatim. At the highest limit there is nothing left to raise, so
     * the Settings › Chat pointer goes.
     */
    fun tooLargeMessage(names: List<String>, megabytes: Int = DEFAULT_MEGABYTES): String {
        val limit = clampedMegabytes(megabytes)
        val canRaise = limit < HOST_MAXIMUM_MEGABYTES
        if (names.size == 1) {
            val name = names.first()
            return if (canRaise) trf("%s is larger than the %s MB attachment limit. You can raise the limit in Settings › Chat.", name, limit)
            else trf("%s is larger than the %s MB Hermes takes.", name, limit)
        }
        val list = names.joinToString(", ")
        return if (canRaise) trf("These files are larger than the %s MB attachment limit: %s. You can raise the limit in Settings › Chat.", limit, list)
        else trf("These files are larger than the %s MB Hermes takes: %s.", limit, list)
    }

    /** iOS `AttachmentError.unreadableFile` (`AttachmentHelper.swift:76-83`). */
    fun unreadableMessage(name: String): String = "Could not read $name."
}

/**
 * How a picked or imported file is named, typed and sent, from iOS
 * `AttachmentTypePolicy` (`ComposerAttachments.swift:70-190`).
 */
object AttachmentTypePolicy {
    /** Image formats every model provider reads. Anything else is re-encoded. */
    val PROVIDER_IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

    fun kindFor(mime: String?): AttachmentKind {
        val type = mime?.substringBefore(';')?.trim()?.lowercase() ?: return AttachmentKind.Document
        return when {
            type.startsWith("video/") -> AttachmentKind.Video
            type.startsWith("image/") -> AttachmentKind.Image
            else -> AttachmentKind.Document
        }
    }

    fun needsJpegTranscode(mime: String?): Boolean {
        val type = normalized(mime) ?: return false
        if (!type.startsWith("image/")) return false
        return type !in PROVIDER_IMAGE_TYPES
    }

    /** The type sent with the bytes; a wildcard or absent type is octets. */
    fun mimeType(mime: String?): String {
        val type = normalized(mime)
        if (type == null || type.contains("*")) return "application/octet-stream"
        return type
    }

    private fun normalized(mime: String?): String? =
        mime?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** A name from the system, else "photo"/"video"/"file" plus an extension. */
    fun filename(suggested: String?, mime: String?, ordinal: Int = 1): String {
        var trimmed = (suggested ?: "").trim()
        while (trimmed.endsWith(".")) trimmed = trimmed.dropLast(1)
        val preferred = preferredExtension(mime)
        if (trimmed.isNotEmpty()) {
            if (preferred != null && !hasKnownExtension(trimmed, mime)) return "$trimmed.$preferred"
            return trimmed
        }
        val stem = when (kindFor(mime)) {
            AttachmentKind.Image -> "photo"
            AttachmentKind.Video -> "video"
            AttachmentKind.Document -> "file"
        }
        val numbered = if (ordinal > 1) "$stem-$ordinal" else stem
        return if (preferred == null) numbered else "$numbered.$preferred"
    }

    /**
     * A picture's name with an extension that says what its bytes are, from
     * iOS `pictureFilename` (`ComposerAttachments.swift:148-176`).
     */
    fun pictureFilename(name: String, mime: String?): String {
        val preferred = preferredExtension(mime) ?: return name
        if (kindFor(mime) != AttachmentKind.Image) return name
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty() && imageExtension(ext)) return name
        return pictureFilenameWithExtension(name, preferred)
    }

    /** `name` with the picture extension [ext]: a picture extension it has is replaced. */
    fun pictureFilenameWithExtension(name: String, ext: String): String {
        var trimmed = name
        while (trimmed.endsWith(".")) trimmed = trimmed.dropLast(1)
        val current = trimmed.substringAfterLast('.', "").lowercase()
        val stem = if (current.isNotEmpty() && imageExtension(current)) {
            trimmed.dropLast(current.length + 1)
        } else {
            trimmed
        }
        return "${stem.ifEmpty { "photo" }}.$ext"
    }

    fun jpegFilename(name: String): String = pictureFilenameWithExtension(name, "jpg")

    internal fun imageExtension(ext: String): Boolean =
        when (ext.lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "tif", "tiff", "bmp", "dng",
            "raw", "svg", "avif" -> true
            else -> false
        }

    private fun preferredExtension(mime: String?): String? = when (normalized(mime)) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/heic", "image/heif" -> "heic"
        "image/svg+xml" -> "svg"
        "video/mp4" -> "mp4"
        "video/quicktime" -> "mov"
        "application/pdf" -> "pdf"
        "text/plain" -> "txt"
        else -> null
    }

    /**
     * iOS `ShareDraftNames.hasKnownExtension` (`ShareDraftEnvelope.swift:265-275`):
     * a picture or video keeps a picture's or video's own kind of ending, and
     * any other file keeps whatever extension it has.
     */
    private fun hasKnownExtension(name: String, mime: String?): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return false
        val kind = kindFor(mime)
        if (kind != AttachmentKind.Image && kind != AttachmentKind.Video) return true
        val preferred = preferredExtension(mime)
        if (preferred != null && preferred == ext) return true
        return if (kind == AttachmentKind.Image) imageExtension(ext) else videoExtension(ext)
    }

    /** Whether [ext] names a video the inline player can be handed (MKV/AVI included; the player refuses what it can't decode). */
    internal fun videoExtension(ext: String): Boolean =
        ext.lowercase() in setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp")

    /** "MP4 · 21 MB"; a paste's first words stand in for its type. */
    fun detailLabel(attachment: Attachment): String {
        if (PastedText.isPastedText(attachment.name)) {
            attachment.preview?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val ext = attachment.name.substringAfterLast('.', "").uppercase()
        val typeLabel = if (ext.isNotEmpty()) {
            ext
        } else {
            when (attachment.kind) {
                AttachmentKind.Image -> tr("Image")
                AttachmentKind.Video -> tr("Video")
                AttachmentKind.Document -> tr("File")
            }
        }
        val byteCount = attachment.byteCount ?: return typeLabel
        return "$typeLabel · ${AttachmentSizeLimit.formattedSize(byteCount)}"
    }

    /** What a file is called on screen: a long paste reads "Pasted text". */
    fun displayName(attachment: Attachment): String =
        if (PastedText.isPastedText(attachment.name)) PastedText.DISPLAY_NAME else attachment.name
}

/**
 * A long paste becomes a removable text attachment, staged as a plain .txt
 * file so Hermes receives an `@file:` reference and a reopened chat shows
 * pasted content. Port of iOS `PastedTextAttachment.swift:14-150`.
 */
object PastedText {
    /**
     * Past this many characters a paste becomes an attachment, as Hermes
     * Desktop does (iOS `PastedText.characterThreshold`,
     * PastedTextAttachment.swift:18-22).
     */
    const val CHARACTER_THRESHOLD = 3_000

    val DISPLAY_NAME: String get() = tr("Pasted text")

    private val PASTE_NAME = Regex(
        """.*pasted_content_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}-\d{3}_[0-9a-f]{6}(?:-\d+)?\.txt""",
    )

    fun becomesAttachment(text: String): Boolean = text.length > CHARACTER_THRESHOLD

    /**
     * The run [newText] inserts into [oldText] — what a paste puts in the
     * field, as opposed to typing a character at the cursor.
     */
    fun inserted(oldText: String, newText: String): String? {
        if (newText.length <= oldText.length) return null
        var prefix = 0
        val maxPrefix = minOf(oldText.length, newText.length)
        while (prefix < maxPrefix && oldText[prefix] == newText[prefix]) prefix++
        var suffix = 0
        while (suffix < oldText.length - prefix &&
            suffix < newText.length - prefix &&
            oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
        ) {
            suffix++
        }
        val end = newText.length - suffix
        if (end <= prefix) return null
        return newText.substring(prefix, end)
    }

    /** Desktop's name for a saved paste: `pasted_content_<stamp>_<hex>.txt`. */
    fun filename(now: Long = System.currentTimeMillis()): String {
        val formatter = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US)
        formatter.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val stamp = formatter.format(java.util.Date(now))
        val random = String.format(Locale.US, "%06x", (now xor (now ushr 16)) and 0xFFFFFF)
        return "pasted_content_${stamp}_$random.txt"
    }

    /** Whether a name is a paste, so a picked file of the same name isn't. */
    fun isPastedText(name: String): Boolean {
        val last = name.substringAfterLast('/').substringAfterLast('\\')
        return PASTE_NAME.matches(last)
    }

    /** The first words of a paste, for its chip. */
    fun preview(text: String, limit: Int = 80): String {
        val firstLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return ""
        return if (firstLine.length <= limit) firstLine else firstLine.take(limit) + "…"
    }

    /** A short enough preview of the staged file for the chip. */
    fun chipPreview(file: File): String? {
        val text = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                val read = input.read(buffer)
                if (read <= 0) "" else String(buffer, 0, read, Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            return null
        }
        return preview(text).takeIf { it.isNotEmpty() }
    }
}

/**
 * The bounds on base64 data URLs and their decoded bytes. Port of iOS
 * `DataURLLimits.swift`: a larger picture or page is refused before anything
 * is decoded, so a reply can never OOM the phone. iOS stops at 16 MB, which is
 * also all Hermes' own file route (`/api/fs/read-data-url`) sends.
 */
object DataURLLimits {
    const val MAX_DECODED_BYTES = 32 * 1024 * 1024
    const val MAX_BASE64_CHARACTERS = ((MAX_DECODED_BYTES + 2) / 3) * 4

    fun isBase64CharacterCountWithinLimit(count: Int): Boolean =
        count in 0..MAX_BASE64_CHARACTERS

    fun isBoundedBase64DataUrl(value: String, prefix: String? = null): Boolean {
        val comma = value.indexOf(',')
        if (comma < 0) return false
        val header = value.substring(0, comma)
        if (!header.lowercase().startsWith("data:")) return false
        if (!header.contains(";base64", ignoreCase = true)) return false
        if (prefix != null && !value.startsWith(prefix, ignoreCase = true)) return false
        val characters = value.length - comma - 1
        // Line breaks don't count. They are looked for only when they could make the difference.
        return isBase64CharacterCountWithinLimit(characters) ||
            isBase64CharacterCountWithinLimit(characters - value.count { it == '\n' || it == '\r' })
    }

    fun decodeBase64DataUrl(value: String, prefix: String? = null): ByteArray? {
        if (!isBoundedBase64DataUrl(value, prefix)) return null
        // One copy of the text, its line breaks taken out in place: at the limit each copy is 43 MB.
        val encoded = value.toByteArray(Charsets.ISO_8859_1)
        val start = encoded.indexOf(','.code.toByte()) + 1
        var end = start
        for (i in start until encoded.size) {
            if (encoded[i] != '\n'.code.toByte() && encoded[i] != '\r'.code.toByte()) encoded[end++] = encoded[i]
        }
        val decoded = try {
            Base64.getDecoder().decode(ByteBuffer.wrap(encoded, start, end - start))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val bytes = decoded.array().let { if (it.size == decoded.limit()) it else it.copyOf(decoded.limit()) }
        if (bytes.isEmpty() || bytes.size > MAX_DECODED_BYTES) return null
        return bytes
    }
}

/**
 * How a picture a message sends is prepared (iOS `PictureUpload.swift:12-80`).
 * One up to 2048 px goes as it is. iOS scales a larger one to that size; here
 * it keeps up to 4096 px, so Hermes can read smaller print in it, as long as it
 * stays within [TARGET_BYTES].
 */
object PictureUpload {
    const val UNTOUCHED_PIXEL_SIZE = 2048

    /** The longest sides a larger picture is tried at, until it is within [TARGET_BYTES]. */
    val PIXEL_SIZES = listOf(4096, 3072, 2048)

    /**
     * 5 MB once in base64: providers refuse more (Hermes then shrinks it and asks again), and on
     * a slow link one long socket message keeps Hermes' ping waiting until it drops the connection.
     */
    const val TARGET_BYTES = 5L * 1024 * 1024 * 3 / 4

    /** What one message's pictures may add up to in Hermes (`gateway.max_inbound_media_bytes`). */
    private const val MESSAGE_BYTES = 128L * 1024 * 1024

    /** [TARGET_BYTES], or less for each of so many large [pictures] that Hermes would refuse the message. */
    fun targetBytes(pictures: Int): Long = minOf(TARGET_BYTES, MESSAGE_BYTES / max(1, pictures))

    /** The most pixels decoded at once, 100 MB of bitmap: a 24 MP photo whole, a larger one at half its size. */
    const val MAX_DECODED_PIXELS = 25_000_000L
    const val JPEG_QUALITY = 85

    fun shouldResize(width: Int, height: Int): Boolean =
        max(width, height) > UNTOUCHED_PIXEL_SIZE

    /** The decoder's `inSampleSize`, for a bitmap not far over [pixelSize] and within [MAX_DECODED_PIXELS]. */
    fun sampleSize(width: Int, height: Int, pixelSize: Int): Int {
        var sample = 1
        while (max(width, height) / sample > pixelSize * 3 / 2 ||
            (width / sample).toLong() * (height / sample) > MAX_DECODED_PIXELS
        ) sample *= 2
        return sample
    }

    /** A picture with see-through pixels stays a PNG; anything else is a JPEG. */
    fun outputMimeType(seeThrough: Boolean): String =
        if (seeThrough) "image/png" else "image/jpeg"

    fun outputExtension(seeThrough: Boolean): String = if (seeThrough) "png" else "jpg"

    /** Two minutes, or about 1 s per 64 KB of request if longer (iOS `uploadTimeout`). */
    fun uploadTimeoutMs(payloadCharacters: Int): Long =
        max(120_000L, payloadCharacters.toLong() * 1000L / 64_000L)
}

/**
 * A stored user prompt split into what its bubble shows and the files and
 * pictures it carried. Port of iOS `splitUserAttachmentReferences`
 * (`HermesClient.swift:7473-7505`).
 */
data class SplitPrompt(val text: String, val attachments: List<Attachment>)

/**
 * The prompt text a send builds and how its bubble reads, from iOS
 * `AppState+ChatTakeover.promptText` and
 * `HermesClient.splitUserAttachmentReferences`.
 */
object AttachmentText {
    /** The files' `@file:` references ahead of the typed words, blank line between. */
    fun promptText(text: String, fileReferences: List<String>): String {
        val references = fileReferences.joinToString("\n")
        if (references.isEmpty()) return text
        if (text.trim().isEmpty()) return references
        return "$references\n\n$text"
    }

    private val FILE_REFERENCE_LINE = Regex(
        """^@file:(?:`([^`\r\n]+)`|"([^"\r\n]+)"|'([^'\r\n]+)'|(\S+))$""",
    )

    /**
     * `@image:` tokens, quoted the way Hermes quotes one
     * (`agent/context_references.format_reference_value`, a path holding
     * spaces goes in backticks) or bare (iOS `imageReferencePattern`,
     * HermesClient.swift:7653-7655).
     */
    private val IMAGE_REFERENCE = Regex("""@image:(?:`([^`\r\n]+)`|"([^"\r\n]+)"|'([^'\r\n]+)'|(\S+))""")

    /** The gateway's note for a picture that came in without its bytes (`agent/image_routing.py`). */
    private val IMAGE_HINT = Regex("""\[Image attached at: ([^\n\]]+)]""")

    /** The caption the gateway writes for a picture that arrives without one. */
    private const val DEFAULT_IMAGE_CAPTION = "What do you see in this image?"

    /** What Hermes puts in place of a picture a transcript read leaves out (`[image]`). */
    private const val INLINE_IMAGE_MARKER = "[image]"

    /** One line Hermes writes in a stored prompt for each picture it held as a part. */
    private val STORED_PICTURE_LINE = Regex(
        """^\[screenshot(?: detail=(?:low|high|auto))?]$""",
    )

    /** A picture's name when the reference names no file (iOS "Attached image"). */
    private val ATTACHED_IMAGE: String get() = tr("Attached image")

    /**
     * What a stored prompt's bubble shows and the pictures and files it
     * carried: `@image:` references (several, quoted or bare) and the
     * gateway's `[Image attached at: …]` hint become pictures, leading
     * `@file:` lines become files, and Hermes' stand-ins and attached-context
     * footer are not the user's words.
     *
     * @param stored a persisted row, whose trailing `[image]` stand-ins are
     *   Hermes' own (a row still being typed keeps them as text, as on iOS).
     */
    fun splitUserAttachmentReferences(
        source: String,
        messageId: String,
        stored: Boolean = true,
    ): SplitPrompt {
        val pictures = splitImageReferences(source, messageId, stored)
        val files = splitLeadingFileReferences(removeContextFooter(pictures.content), messageId)
        return SplitPrompt(files.text, files.attachments + pictures.attachments)
    }

    /**
     * What a stored user prompt's bubble shows: leading `@file:` lines,
     * `@image:` references and Hermes' attached-context footer are not the
     * user's words.
     */
    fun visibleUserText(source: String): String =
        splitUserAttachmentReferences(source, messageId = "", stored = false).text

    /**
     * Hermes appends one stand-in per picture after the typed text, so only a
     * trailing run counts and a typed `[image]` inside the text stays (iOS
     * `trailingInlineImageMarkers`, HermesClient.swift:7707-7732).
     */
    private fun trailingInlineImageMarkers(text: String): Markers {
        if (!text.contains(INLINE_IMAGE_MARKER) && !text.contains("[screenshot") &&
            !text.contains("data:image/")
        ) {
            return Markers(text, 0)
        }
        val lines = text.split("\n").toMutableList()
        var count = 0
        while (lines.isNotEmpty()) {
            val line = lines.last().trim()
            if (line.isEmpty()) {
                lines.removeAt(lines.lastIndex)
            } else if (line == INLINE_IMAGE_MARKER || STORED_PICTURE_LINE.matches(line) ||
                (line.startsWith("data:image/") && line.contains(";base64,") && !line.contains(" "))
            ) {
                lines.removeAt(lines.lastIndex)
                count++
            } else {
                break
            }
        }
        if (count == 0) return Markers(text, 0)
        return Markers(lines.joinToString("\n"), count)
    }

    /** A prompt without its trailing stand-ins, and how many were cut. */
    private data class Markers(val text: String, val count: Int)

    /**
     * A prompt's pictures: every `@image:` reference (a path named twice is
     * one picture) and the gateway's hint, each an image attachment under the
     * bubble's words, plus a picture of its own for a stand-in with no path
     * (iOS `splitUserImageReferences`, HermesClient.swift:7749-7890).
     */
    private fun splitImageReferences(source: String, messageId: String, stored: Boolean): ImageSplit {
        val markers = if (stored) trailingInlineImageMarkers(source) else Markers(source, 0)
        val body = markers.text

        val matches = mutableListOf<MatchResult>()
        IMAGE_HINT.findAll(body).forEach { matches += it }
        IMAGE_REFERENCE.findAll(body).forEach { matches += it }
        if (matches.isEmpty() && markers.count == 0) return ImageSplit(source, emptyList())

        // Removed back to front, so the ranges still ahead keep their places.
        var visible = body
        matches.sortedByDescending { it.range.first }.forEach { match ->
            visible = visible.removeRange(match.range)
        }
        visible = visible
            .replace(Regex("""[ \t]+\r?\n"""), "\n")
            .replace(Regex("""(?:\r?\n){3,}"""), "\n\n")
            .trim()
        val foundHint = matches.any { it.value.startsWith("[Image attached at:") }
        if (foundHint && visible == DEFAULT_IMAGE_CAPTION) visible = ""

        val paths = matches.sortedBy { it.range.first }.mapNotNull { match ->
            (1 until match.groups.size).asSequence()
                .mapNotNull { match.groups[it]?.value }
                .firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.distinct()

        val attachments = (0 until maxOf(paths.size, markers.count)).map { index ->
            val path = paths.getOrNull(index)
            val name = path?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            Attachment(
                id = "$messageId-gateway-image-$index",
                name = name ?: ATTACHED_IMAGE,
                uri = path ?: "",
                mimeType = path?.let(::imageMimeType) ?: AttachmentTypePolicy.mimeType(null),
                kind = AttachmentKind.Image,
            )
        }
        return ImageSplit(visible, attachments)
    }

    /** A split's bubble text and its pictures. */
    private data class ImageSplit(val content: String, val attachments: List<Attachment>)

    /** iOS `imageMimeType(for:)` (HermesClient.swift:7880-7892). */
    private fun imageMimeType(path: String): String? =
        when (path.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "bmp" -> "image/bmp"
            "tif", "tiff" -> "image/tiff"
            else -> null
        }

    /**
     * The run of `@file:` lines a prompt opens with becomes document
     * attachments; a reference typed inside the text stays where it is.
     */
    private fun splitLeadingFileReferences(text: String, messageId: String): SplitPrompt {
        val lines = text.split("\n").toMutableList()
        val paths = mutableListOf<String>()
        while (lines.isNotEmpty()) {
            val line = lines.first().trimEnd()
            val match = FILE_REFERENCE_LINE.matchEntire(line) ?: break
            val path = (1 until match.groups.size)
                .mapNotNull { match.groups[it]?.value }
                .firstOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: break
            paths += path
            lines.removeAt(0)
        }
        if (paths.isEmpty()) return SplitPrompt(text.trim(), emptyList())
        val attachments = paths.mapIndexed { index, path ->
            val name = path.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: tr("Attached file")
            Attachment(
                id = "$messageId-gateway-file-$index",
                name = name,
                uri = path,
                mimeType = fileMimeType(path),
                kind = AttachmentKind.Document,
            )
        }
        return SplitPrompt(lines.joinToString("\n").trim(), attachments)
    }

    /** The type of a file a prompt names, by its ending (iOS `UTType(filenameExtension:)`). */
    private fun fileMimeType(path: String): String {
        imageMimeType(path)?.let { return it }
        return when (path.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "txt", "log" -> "text/plain"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }
    }

    /** Hermes' expansion notes below the typed text ("--- Attached Context ---"). */
    private val CONTEXT_FOOTER = Regex("""(?:^|\n)--- (?:Context Warnings|Attached Context) ---[ \t]*(?:\r?\n|$)""")

    private val REFERENCE_SHAPE = Regex("""(?<![\w/])@(?:diff\b|staged\b|[A-Za-z][A-Za-z0-9_-]*:\S)""")

    /** Only a prompt that actually carries a reference gets the footer removed. */
    private fun removeContextFooter(text: String): String {
        val match = CONTEXT_FOOTER.find(text) ?: return text
        val visible = text.substring(0, match.range.first)
        if (!REFERENCE_SHAPE.containsMatchIn(visible)) return text
        return visible.trim()
    }
}

/** What copying a file under a byte limit came to. */
sealed interface CopyOutcome {
    data object Copied : CopyOutcome
    data object TooLarge : CopyOutcome
    data object Failed : CopyOutcome
}

/**
 * Streams [input] into [output], stopping at [limitBytes] + 1. The file is
 * never held in memory whole: a 40 MB video is refused after reading at most
 * one chunk past the cap, not after allocating 40 MB.
 */
object AttachmentCopy {
    private const val CHUNK = 64 * 1024

    fun copyBounded(input: InputStream, output: OutputStream, limitBytes: Long): CopyOutcome {
        if (limitBytes < 0) return CopyOutcome.Failed
        val buffer = ByteArray(CHUNK)
        var written = 0L
        return try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (written + read > limitBytes) return CopyOutcome.TooLarge
                output.write(buffer, 0, read)
                written += read
            }
            output.flush()
            CopyOutcome.Copied
        } catch (_: Throwable) {
            CopyOutcome.Failed
        }
    }
}

/** Finds the pictures a reply's Markdown names. */
object ReplyPictures {
    /** `![alt](destination "title")`, destination possibly in angle brackets. */
    private val IMAGE = Regex("""!\[([^\]]*)]\(\s*(<[^>]*>|[^)\s]+)(?:\s+"[^"]*")?\s*\)""")

    /** The picture destinations in [markdown], in order. */
    fun urls(markdown: String): List<String> = pictures(markdown).map { it.first }

    /**
     * The pictures [markdown] names: `![alt](destination)` nodes and any
     * `MEDIA:<path>` picture tags (Hermes' own file tag), so the viewer
     * opens tagged pictures full screen like the rest.
     */
    fun pictures(markdown: String): List<Pair<String, String>> =
        IMAGE.findAll(stripCode(GatewayMediaTags.asMarkdown(markdown, videos = false))).mapNotNull { match ->
            val destination = match.groupValues[2].removeSurrounding("<", ">").trim()
            if (destination.isEmpty() || destination.startsWith("MEDIA:")) null
            else destination to match.groupValues[1]
        }.toList()

    /** Code fences and inline code are shown as code, never fetched. */
    private fun stripCode(markdown: String): String {
        val withoutFences = StringBuilder()
        var inFence = false
        markdown.lineSequence().forEach { line ->
            if (line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~")) {
                inFence = !inFence
                withoutFences.append('\n')
            } else if (inFence) {
                withoutFences.append('\n')
            } else {
                withoutFences.append(line).append('\n')
            }
        }
        return withoutFences.toString().replace(Regex("""`[^`\n]*`"""), "")
    }

    /**
     * The URL a picture is loaded and saved from: a bounded `data:` URL, an
     * absolute http(s) URL, or a path on the dashboard ([baseUrl]).
     */
    fun resolve(raw: String, baseUrl: String?): String? {
        val trimmed = raw.trim().removeSurrounding("<", ">")
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("data:", ignoreCase = true) ->
                trimmed.takeIf { DataURLLimits.isBoundedBase64DataUrl(it) }
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            // A scheme-less absolute path naming a picture is a file on the
            // Hermes host, not a dashboard route: it stays bare so Coil's
            // gateway fetcher reads it through /api/fs/read-data-url (iOS
            // `GatewayMediaDataURLResolver`). A query or fragment means a
            // dashboard route (its query may still name a picture), and
            // dashboard-relative routes keep the baseUrl join below.
            trimmed.startsWith("/") &&
                !trimmed.contains('?') && !trimmed.contains('#') &&
                (AttachmentTypePolicy.imageExtension(trimmed.substringAfterLast('.', "").lowercase()) ||
                    AttachmentTypePolicy.videoExtension(trimmed.substringAfterLast('.', "").lowercase())) ->
                trimmed
            trimmed.startsWith("/") && !baseUrl.isNullOrBlank() ->
                baseUrl.trimEnd('/') + trimmed
            else -> null
        }
    }

    /**
     * Whether [url] points at [baseUrl]'s own origin: same scheme, host and port.
     * False when either side cannot be parsed, so an unknown origin is never
     * treated as ours. Only used to decide whether a picture may be fetched
     * before the reader taps it.
     */
    fun isSameOrigin(url: String, baseUrl: String?): Boolean {
        val target = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        val base = runCatching { java.net.URI(baseUrl?.trim().orEmpty()) }.getOrNull() ?: return false
        if (target.scheme.isNullOrBlank() || base.scheme.isNullOrBlank()) return false
        if (!target.scheme.equals(base.scheme, ignoreCase = true)) return false
        if (!target.host.orEmpty().equals(base.host.orEmpty(), ignoreCase = true)) return false
        return effectivePort(target) == effectivePort(base)
    }

    private fun effectivePort(uri: java.net.URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }
}

/** What staging a picked file or paste came to. */
sealed interface StageResult {
    data class Staged(val attachment: Attachment) : StageResult
    /** [name] is the file's, when it was picked by one. */
    data class TooLarge(val message: String, val name: String = "") : StageResult
    data class Failed(val message: String) : StageResult
}

/**
 * Copies a picked, captured or pasted file into the app's staging cache,
 * size-checked while streaming. Port of iOS `AttachmentStaging`
 * (`ComposerAttachments.swift:246-450`) and `AttachmentHelper`.
 */
object AttachmentStaging {
    private const val DIR = "attachments"
    private const val CAMERA_DIR = "camera"

    /** Files reply cards downloaded, each in its own folder. */
    fun replyFilesDirectory(context: Context): File = File(context.cacheDir, "reply-files")

    fun directory(context: Context): File =
        File(context.cacheDir, DIR).apply { mkdirs() }

    /** A destination for a camera shot, before the camera app writes it. */
    fun cameraFile(context: Context): File {
        val folder = File(context.cacheDir, CAMERA_DIR).apply { mkdirs() }
        return File(folder, "photo-" + System.currentTimeMillis() + ".jpg")
    }

    /** A destination for a video the camera app records (a mini app's file input with capture on video). */
    fun cameraVideoFile(context: Context): File {
        val folder = File(context.cacheDir, CAMERA_DIR).apply { mkdirs() }
        return File(folder, "video-" + System.currentTimeMillis() + ".mp4")
    }

    fun contentUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

    /**
     * Lets the camera app write the shot's file: the system camera receives
     * the FileProvider URI in `EXTRA_OUTPUT`, and a private cache file is
     * readable only with this grant.
     */
    fun grantCameraWrite(context: Context, uri: Uri, action: String = android.provider.MediaStore.ACTION_IMAGE_CAPTURE) {
        val intent = android.content.Intent(action)
        val flags = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        context.packageManager.queryIntentActivities(intent, 0).forEach { resolved ->
            context.grantUriPermission(resolved.activityInfo.packageName, uri, flags)
        }
    }

    /** Stages a file the picker handed back (a content:// URI). */
    fun stage(
        context: Context,
        uri: Uri,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
    ): StageResult {
        val resolver = context.contentResolver
        var name = "file"
        var size: Long? = null
        try {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        } catch (_: Throwable) {
            // A provider without a name or size: the stream decides.
        }
        val mime = try {
            resolver.getType(uri)
        } catch (_: Throwable) {
            null
        }
        val fileName = AttachmentTypePolicy.filename(name, mime)
        val limit = AttachmentSizeLimit.byteLimit(limitMegabytes)
        // A provider may report no size (-1): the stream's own cap decides.
        if (size != null && size > limit) {
            return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(fileName), limitMegabytes), fileName)
        }
        val destination = destination(context, fileName)
        val outcome = try {
            resolver.openInputStream(uri)?.use { input ->
                destination.outputStream().use { output ->
                    AttachmentCopy.copyBounded(input, output, limit)
                }
            } ?: CopyOutcome.Failed
        } catch (_: Throwable) {
            CopyOutcome.Failed
        }
        if (outcome != CopyOutcome.Copied) {
            destination.delete()
            return when (outcome) {
                CopyOutcome.TooLarge ->
                    StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(fileName), limitMegabytes), fileName)
                else -> StageResult.Failed(AttachmentSizeLimit.unreadableMessage(fileName))
            }
        }
        return finishStaging(destination, fileName, mime, limitMegabytes)
    }

    /** A camera shot already written into the app's cache. */
    fun stageCameraShot(
        context: Context,
        file: File,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
    ): StageResult {
        if (!file.exists()) return StageResult.Failed(AttachmentSizeLimit.unreadableMessage("photo"))
        if (file.length() > AttachmentSizeLimit.byteLimit(limitMegabytes)) {
            file.delete()
            return StageResult.TooLarge(
                AttachmentSizeLimit.tooLargeMessage(listOf("photo"), limitMegabytes),
            )
        }
        return finishStaging(file, "photo.jpg", "image/jpeg", limitMegabytes)
    }

    /**
     * Stages a screenshot (bytes) for Ask Hermes About Screen (port of iOS
     * `AttachmentStaging.stageScreenshot`). Verifies image magic bytes, enforces
     * [limitMegabytes], and preserves PNG/JPEG/GIF/WebP losslessly without JPEG
     * re-encoding so UI text stays sharp. Non-images are refused.
     */
    fun stageScreenshot(
        context: Context,
        bytes: ByteArray,
        filename: String? = null,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
    ): StageResult = stageScreenshotToDir(directory(context), bytes, filename, limitMegabytes, allowBitmapFallback = true)

    /** Stages a screenshot already written to [file] without loading oversized files into memory. */
    fun stageScreenshot(
        context: Context,
        file: File,
        filename: String? = null,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
    ): StageResult = stageScreenshotFileToDir(directory(context), file, filename, limitMegabytes, allowBitmapFallback = true)

    internal fun stageScreenshotToDir(
        dir: File,
        bytes: ByteArray,
        filename: String? = null,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
        allowBitmapFallback: Boolean = false,
    ): StageResult = stageScreenshotStream(
        dir = dir,
        size = bytes.size.toLong(),
        header = bytes,
        filename = filename,
        limitMegabytes = limitMegabytes,
        allowBitmapFallback = allowBitmapFallback,
    ) { dest, _ ->
        try {
            dest.writeBytes(bytes)
            CopyOutcome.Copied
        } catch (_: Throwable) {
            CopyOutcome.Failed
        }
    }

    internal fun stageScreenshotFileToDir(
        dir: File,
        file: File,
        filename: String? = null,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
        allowBitmapFallback: Boolean = false,
    ): StageResult {
        if (!file.exists() || !file.isFile) return StageResult.Failed(screenshotUnreadableMessage())
        val header = try {
            file.inputStream().use { input ->
                val buf = ByteArray(16)
                val n = input.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
        } catch (_: Throwable) {
            return StageResult.Failed(screenshotUnreadableMessage())
        }
        return stageScreenshotStream(
            dir = dir,
            size = file.length(),
            header = header,
            filename = filename ?: file.name,
            limitMegabytes = limitMegabytes,
            allowBitmapFallback = allowBitmapFallback,
        ) { dest, limit ->
            try {
                file.inputStream().use { input ->
                    dest.outputStream().use { output -> AttachmentCopy.copyBounded(input, output, limit) }
                }
            } catch (_: Throwable) {
                CopyOutcome.Failed
            }
        }
    }

    private fun stageScreenshotStream(
        dir: File,
        size: Long,
        header: ByteArray,
        filename: String?,
        limitMegabytes: Int,
        allowBitmapFallback: Boolean,
        writeTo: (File, Long) -> CopyOutcome,
    ): StageResult {
        val baseName = screenshotBaseName(filename)
        if (size <= 0L) return StageResult.Failed(screenshotUnreadableMessage())
        val limit = AttachmentSizeLimit.byteLimit(limitMegabytes)
        if (size > limit) return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(baseName), limitMegabytes))
        val magicMime = sniffImageMagic(header)
        if (magicMime == null && !allowBitmapFallback) return StageResult.Failed(screenshotUnreadableMessage())
        val targetName = if (magicMime != null) AttachmentTypePolicy.pictureFilename(baseName, magicMime) else baseName
        val dest = destination(dir, targetName)
        when (writeTo(dest, limit)) {
            CopyOutcome.Copied -> Unit
            CopyOutcome.TooLarge -> {
                dest.delete()
                return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(baseName), limitMegabytes))
            }
            CopyOutcome.Failed -> {
                dest.delete()
                return StageResult.Failed(screenshotUnreadableMessage())
            }
        }
        if (magicMime != null) {
            // On Android runtime, verify BitmapFactory can parse bounds without re-encoding,
            // rejecting corrupt/truncated files that only share leading magic bytes.
            if (allowBitmapFallback && sniffImage(dest) == null) {
                dest.delete()
                return StageResult.Failed(screenshotUnreadableMessage())
            }
            return StageResult.Staged(
                Attachment(
                    id = UUID.randomUUID().toString(),
                    name = targetName,
                    uri = java.net.URI("file", "", dest.absolutePath, null).toASCIIString(),
                    mimeType = magicMime,
                    kind = AttachmentKind.Image,
                    byteCount = dest.length(),
                ),
            )
        }
        val sniffed = sniffImage(dest) ?: run {
            dest.delete()
            return StageResult.Failed(screenshotUnreadableMessage())
        }
        return when (val result = finishStaging(dest, AttachmentTypePolicy.filename(baseName, sniffed), sniffed, limitMegabytes)) {
            is StageResult.Staged -> if (result.attachment.kind == AttachmentKind.Image) {
                result
            } else {
                delete(result.attachment)
                StageResult.Failed(screenshotUnreadableMessage())
            }
            is StageResult.TooLarge -> result
            is StageResult.Failed -> StageResult.Failed(screenshotUnreadableMessage())
        }
    }

    /** Verifies leading image magic bytes for provider-native formats (PNG, JPEG, GIF, WebP). */
    internal fun sniffImageMagic(bytes: ByteArray): String? = when {
        bytes.matchesAt(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
        bytes.matchesAt(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
        bytes.matchesAt(0, 0x47, 0x49, 0x46, 0x38, 0x37, 0x61) ||
            bytes.matchesAt(0, 0x47, 0x49, 0x46, 0x38, 0x39, 0x61) -> "image/gif"
        bytes.matchesAt(0, 0x52, 0x49, 0x46, 0x46) && bytes.matchesAt(8, 0x57, 0x45, 0x42, 0x50) -> "image/webp"
        else -> null
    }

    private fun ByteArray.matchesAt(offset: Int, vararg sig: Int): Boolean =
        size >= offset + sig.size && sig.indices.all { this[offset + it] == sig[it].toByte() }

    private fun screenshotBaseName(filename: String?): String {
        val leaf = (filename ?: "").trim().substringAfterLast('/').substringAfterLast('\\')
        val stem = leaf.substringBeforeLast('.', leaf)
        return stem.trim().ifEmpty { "Screenshot" }
    }

    private fun screenshotUnreadableMessage(): String =
        tr("Conduit couldn't read that image. Ask Hermes About Screen needs a screenshot or another image.")

    /**
     * A long paste written to its own `.txt` file, checked against the
     * attachment limit like a picked file (iOS `PastedText.stage`).
     */
    fun stageText(
        context: Context,
        text: String,
        limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES,
    ): StageResult {
        val name = PastedText.filename()
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (!AttachmentSizeLimit.allows(bytes.size.toLong(), limitMegabytes)) {
            return StageResult.TooLarge(
                AttachmentSizeLimit.tooLargeMessage(listOf(PastedText.DISPLAY_NAME), limitMegabytes),
            )
        }
        val destination = destination(context, name)
        return try {
            destination.writeBytes(bytes)
            finishStaging(destination, name, "text/plain", limitMegabytes)
        } catch (_: Throwable) {
            destination.delete()
            StageResult.Failed(AttachmentSizeLimit.unreadableMessage(PastedText.DISPLAY_NAME))
        }
    }

    private fun destination(context: Context, name: String): File {
        val safeName = name.replace("/", "_")
        return File(directory(context), UUID.randomUUID().toString() + "-" + safeName)
    }

    /**
     * The composer's rules for a copied file: the limit checked before
     * anything is decoded, a JPEG re-encode for image formats providers
     * can't read, a picture's name typed by its bytes, and a "picture"
     * nothing can read sent as a file.
     */
    private fun finishStaging(file: File, name: String, mime: String?, limitMegabytes: Int): StageResult {
        var current = file
        var fileName = name
        var type = mime
        val limit = AttachmentSizeLimit.byteLimit(limitMegabytes)
        if (current.length() > limit) {
            current.delete()
            return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(fileName), limitMegabytes), fileName)
        }

        var sniffed = sniffImage(current)
        if (sniffed != null) type = sniffed
        if (sniffed != null && AttachmentTypePolicy.needsJpegTranscode(type)) {
            val jpegName = AttachmentTypePolicy.jpegFilename(fileName)
            val jpegFile = destination(current.parentFile!!, jpegName)
            val jpegMime = writeForUpload(current, jpegFile)
            if (jpegMime == null) {
                // Not a picture this phone can decode: it goes as a file.
                sniffed = null
                type = mime ?: "application/octet-stream"
            } else {
                current.delete()
                current = jpegFile
                fileName = jpegName
                type = jpegMime
                sniffed = jpegMime
            }
        }

        var kind = AttachmentTypePolicy.kindFor(type)
        if (kind == AttachmentKind.Image && sniffed == null) {
            // Bytes nothing can decode (an SVG) go as a file: sent as an
            // image, a provider refuses the whole message (iOS issue 3331).
            kind = AttachmentKind.Document
        } else if (kind == AttachmentKind.Image) {
            val typedName = AttachmentTypePolicy.pictureFilename(fileName, type)
            if (typedName != fileName) {
                val renamed = destination(current.parentFile!!, typedName)
                if (current.renameTo(renamed)) {
                    current = renamed
                    fileName = typedName
                }
            }
        }
        if (current.length() == 0L) {
            current.delete()
            return StageResult.Failed(AttachmentSizeLimit.unreadableMessage(fileName))
        }
        if (current.length() > limit) {
            current.delete()
            return StageResult.TooLarge(AttachmentSizeLimit.tooLargeMessage(listOf(fileName), limitMegabytes), fileName)
        }
        return StageResult.Staged(
            Attachment(
                id = UUID.randomUUID().toString(),
                name = fileName,
                uri = Uri.fromFile(current).toString(),
                mimeType = AttachmentTypePolicy.mimeType(type),
                kind = kind,
                byteCount = current.length(),
                preview = if (AttachmentTypePolicy.kindFor(type) == AttachmentKind.Document &&
                    PastedText.isPastedText(fileName)
                ) {
                    PastedText.chipPreview(current)
                } else {
                    null
                },
            ),
        )
    }

    private fun destination(parent: File, name: String): File =
        File(parent, UUID.randomUUID().toString() + "-" + name.replace("/", "_"))

    /** The image format the bytes actually hold, if this phone can decode it. */
    private fun sniffImage(file: File): String? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val mime = options.outMimeType ?: return null
        return mime.takeIf { it.startsWith("image/") }
    }

    /** Writes [source] at the largest of [PictureUpload.PIXEL_SIZES] within [targetBytes]; the last one may be over it. */
    internal fun writeForUpload(source: File, destination: File, targetBytes: Long = PictureUpload.TARGET_BYTES): String? {
        var mime: String? = null
        for (pixelSize in PictureUpload.PIXEL_SIZES) {
            mime = writeResized(source, destination, pixelSize, force = true)
            if (mime != null && destination.length() <= targetBytes) break
        }
        if (mime == null) destination.delete()
        return mime
    }

    /**
     * Decodes a picture sampled to [maxPixelSize] and writes it out. Nil when
     * the bytes aren't a picture this phone can read.
     */
    fun writeResized(
        source: File,
        destination: File,
        maxPixelSize: Int,
        force: Boolean = false,
    ): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (!force && !PictureUpload.shouldResize(bounds.outWidth, bounds.outHeight)) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = PictureUpload.sampleSize(bounds.outWidth, bounds.outHeight, maxPixelSize)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = try {
            BitmapFactory.decodeFile(source.absolutePath, options)
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        val target = if (max(bitmap.width, bitmap.height) > maxPixelSize) {
            val scale = maxPixelSize.toFloat() / max(bitmap.width, bitmap.height)
            try {
                Bitmap.createScaledBitmap(
                    bitmap,
                    max(1, (bitmap.width * scale).toInt()),
                    max(1, (bitmap.height * scale).toInt()),
                    true,
                )
            } catch (_: OutOfMemoryError) {
                bitmap.recycle()
                return null
            }
        } else {
            bitmap
        }
        val seeThrough = target.hasAlpha()
        val mime = PictureUpload.outputMimeType(seeThrough)
        val format = if (seeThrough) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val ok = try {
            destination.outputStream().use { out ->
                target.compress(format, PictureUpload.JPEG_QUALITY, out)
            }
            true
        } catch (_: Throwable) {
            false
        }
        if (target !== bitmap) target.recycle()
        bitmap.recycle()
        if (!ok) {
            destination.delete()
            return null
        }
        return mime
    }

    /**
     * A picture prepared for its upload: re-encoded by [writeForUpload] when it
     * is over 2048 px (iOS `PictureUpload.resized`, PictureUpload.swift:12-50),
     * its name typed by the bytes it now holds.
     */
    data class UploadFile(val bytes: ByteArray, val name: String, val mimeType: String)

    /** Null when the picture can't be read, or is still too large for one frame. [pictures] is how many the message has. */
    fun preparePicture(
        attachment: Attachment,
        pictures: Int = 1,
        limitMegabytes: Int = AttachmentSizeLimit.INLINE_MAXIMUM_MEGABYTES,
    ): UploadFile? {
        val file = fileOf(attachment) ?: return null
        if (!file.exists()) return null
        // An animation (a GIF) goes as it is: re-encoding would keep one frame.
        if (attachment.mimeType.equals("image/gif", ignoreCase = true)) {
            val bytes = readBytes(attachment, limitMegabytes) ?: return null
            return UploadFile(bytes, attachment.name, "image/gif")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val needsWork = bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
            PictureUpload.shouldResize(bounds.outWidth, bounds.outHeight)
        if (!needsWork) {
            val bytes = readBytes(attachment, limitMegabytes) ?: return null
            return UploadFile(bytes, attachment.name, AttachmentTypePolicy.mimeType(attachment.mimeType))
        }
        val temp = File(file.parentFile ?: return null, "upload-" + UUID.randomUUID())
        val mime = writeForUpload(file, temp, PictureUpload.targetBytes(pictures)) ?: return null
        val bytes = try {
            if (AttachmentSizeLimit.allows(temp.length(), limitMegabytes)) temp.readBytes() else null
        } catch (_: Throwable) {
            null
        } finally {
            temp.delete()
        }
        if (bytes == null) return null
        val name = AttachmentTypePolicy.pictureFilename(attachment.name, mime)
        return UploadFile(bytes, name, mime)
    }

    /** Staged files outlive their drafts (the bubble previews from them), so old ones go at launch. */
    fun sweepStaleFiles(context: Context, ageMs: Long = 3L * 24 * 60 * 60 * 1000) {
        val now = System.currentTimeMillis()
        for (dir in listOf(directory(context), File(context.cacheDir, CAMERA_DIR), replyFilesDirectory(context))) {
            dir.listFiles()?.forEach { file ->
                if (now - file.lastModified() > ageMs) file.deleteRecursively()
            }
        }
    }

    /** The bytes a send uploads: the file itself, bounded by the limit. */
    fun readBytes(attachment: Attachment, limitMegabytes: Int = AttachmentSizeLimit.DEFAULT_MEGABYTES): ByteArray? {
        val file = fileOf(attachment) ?: return null
        val limit = AttachmentSizeLimit.byteLimit(limitMegabytes)
        if (file.length() > limit) return null
        return try {
            file.readBytes()
        } catch (_: Throwable) {
            null
        }
    }

    fun fileOf(attachment: Attachment): File? {
        val uri = attachment.uri
        val path = when {
            uri.startsWith("file://", ignoreCase = true) -> try {
                java.net.URI(uri).path
            } catch (_: Throwable) {
                null
            }
            uri.startsWith("file:", ignoreCase = true) -> uri.substring("file:".length)
            uri.startsWith("/") -> uri
            else -> null
        }
        return path?.takeIf { it.isNotEmpty() }?.let(::File)
    }

    fun delete(attachment: Attachment) {
        fileOf(attachment)?.delete()
    }
}
