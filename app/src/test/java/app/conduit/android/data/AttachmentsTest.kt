package app.conduit.android.data

import app.conduit.android.proto.Parse
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The composer's attachment policy, ported from iOS (see Attachments.kt). */
class AttachmentsTest {

    // --- size limits (iOS ComposerAttachments.swift:16-68, review focus 1) ---

    @Test
    fun rejectsOversizeAttachment() {
        val fortyMegabytes = 40L * 1024 * 1024
        assertFalse(AttachmentSizeLimit.allows(fortyMegabytes, 16))
        assertEquals(
            "clip.mp4 is larger than the 16 MB attachment limit. You can raise the limit in Settings › Chat.",
            AttachmentSizeLimit.tooLargeMessage(listOf("clip.mp4"), 16),
        )
        assertEquals(
            "These files are larger than the 16 MB attachment limit: a.mov, b.pdf. " +
                "You can raise the limit in Settings › Chat.",
            AttachmentSizeLimit.tooLargeMessage(listOf("a.mov", "b.pdf"), 16),
        )
    }

    @Test
    fun aFileAtTheLimitIsAllowedAndOneByteMoreIsNot() {
        val limit = AttachmentSizeLimit.byteLimit(16)
        assertEquals(16L * 1024 * 1024, limit)
        assertTrue(AttachmentSizeLimit.allows(limit, 16))
        assertFalse(AttachmentSizeLimit.allows(limit + 1, 16))
    }

    @Test
    fun withoutAChoiceTheLimitIsAllHermesTakes() {
        val hundredMegabytes = 100L * 1024 * 1024
        assertTrue(AttachmentSizeLimit.allows(hundredMegabytes))
        assertFalse(AttachmentSizeLimit.allows(hundredMegabytes + 1))
    }

    @Test
    fun theLimitClampsToWhatHermesTakes() {
        assertEquals(100, AttachmentSizeLimit.clampedMegabytes(0))
        assertEquals(100, AttachmentSizeLimit.clampedMegabytes(-4))
        assertEquals(32, AttachmentSizeLimit.clampedMegabytes(32))
        assertEquals(100, AttachmentSizeLimit.clampedMegabytes(500))
        assertEquals(100, AttachmentSizeLimit.clampedMegabytes(1_000))
        assertEquals(listOf(8, 16, 32, 64, 100), AttachmentSizeLimit.CHOICES)
    }

    @Test
    fun atTheHighestLimitTheMessageOffersNothingToRaise() {
        assertEquals(
            "clip.mp4 is larger than the 100 MB Hermes takes.",
            AttachmentSizeLimit.tooLargeMessage(listOf("clip.mp4"), 100),
        )
        assertEquals(
            "These files are larger than the 100 MB Hermes takes: a.mov, b.pdf.",
            AttachmentSizeLimit.tooLargeMessage(listOf("a.mov", "b.pdf"), 100),
        )
    }

    @Test
    fun sizesReadBinaryLikeIos() {
        assertEquals("16 MB", AttachmentSizeLimit.formattedSize(16L * 1024 * 1024))
        assertEquals("1.5 MB", AttachmentSizeLimit.formattedSize(3L * 1024 * 1024 / 2))
        assertEquals("512 KB", AttachmentSizeLimit.formattedSize(512L * 1024))
        assertEquals("16 bytes", AttachmentSizeLimit.formattedSize(16))
        assertEquals("1 byte", AttachmentSizeLimit.formattedSize(1))
    }

    // --- streaming staging: 40 MB never lands in memory (review focus 1) ---

    @Test
    fun aFortyMegabyteStreamIsRefusedWithoutBufferingIt() {
        val limit = AttachmentSizeLimit.byteLimit(16)
        val generated = GeneratedStream(40L * 1024 * 1024)
        val output = ByteArrayOutputStream()
        val outcome = AttachmentCopy.copyBounded(generated, output, limit)
        assertEquals(CopyOutcome.TooLarge, outcome)
        // At most one 64 KB chunk past the cap was read.
        assertTrue("read ${generated.readCount}", generated.readCount <= limit + 64 * 1024)
        assertTrue(output.size() <= limit)
    }

    @Test
    fun aStreamUnderTheLimitIsCopiedWhole() {
        val source = "hello".toByteArray()
        val output = ByteArrayOutputStream()
        assertEquals(CopyOutcome.Copied, AttachmentCopy.copyBounded(source.inputStream(), output, 1024))
        assertEquals("hello", output.toString("UTF-8"))
    }

    // --- types (iOS AttachmentTypePolicy:70-190) ---

    @Test
    fun aHeicPictureNeedsAJpegTranscode() {
        assertTrue(AttachmentTypePolicy.needsJpegTranscode("image/heic"))
        assertTrue(AttachmentTypePolicy.needsJpegTranscode("image/tiff"))
        assertFalse(AttachmentTypePolicy.needsJpegTranscode("image/jpeg"))
        assertFalse(AttachmentTypePolicy.needsJpegTranscode("image/png"))
        assertFalse(AttachmentTypePolicy.needsJpegTranscode("application/pdf"))
    }

    @Test
    fun kindFollowsTheMimeType() {
        assertEquals(AttachmentKind.Image, AttachmentTypePolicy.kindFor("image/png"))
        assertEquals(AttachmentKind.Video, AttachmentTypePolicy.kindFor("video/mp4"))
        assertEquals(AttachmentKind.Document, AttachmentTypePolicy.kindFor("application/pdf"))
        assertEquals(AttachmentKind.Document, AttachmentTypePolicy.kindFor(null))
    }

    @Test
    fun aWildcardOrMissingTypeGoesAsOctets() {
        assertEquals("application/octet-stream", AttachmentTypePolicy.mimeType(null))
        assertEquals("application/octet-stream", AttachmentTypePolicy.mimeType("image/*"))
        assertEquals("image/jpeg", AttachmentTypePolicy.mimeType("image/jpeg; charset=binary"))
    }

    @Test
    fun namesKeepTheFileTypeTheSystemGave() {
        assertEquals("IMG_1234.jpg", AttachmentTypePolicy.filename("IMG_1234", "image/jpeg"))
        assertEquals("Event 8.30.jpg", AttachmentTypePolicy.filename("Event 8.30", "image/jpeg"))
        assertEquals("photo.png", AttachmentTypePolicy.filename("photo.png", "image/jpeg"))
        assertEquals("report.txt", AttachmentTypePolicy.filename("report.txt", "application/pdf"))
        assertEquals("photo.jpg", AttachmentTypePolicy.filename(null, "image/jpeg"))
        assertEquals("photo-2.jpg", AttachmentTypePolicy.filename(null, "image/jpeg", ordinal = 2))
    }

    @Test
    fun aPicturesNameSaysWhatItsBytesAre() {
        assertEquals("flyer.jpg", AttachmentTypePolicy.pictureFilename("flyer.jpg", "image/png"))
        assertEquals("Event 8.30.png", AttachmentTypePolicy.pictureFilename("Event 8.30", "image/png"))
        assertEquals("photo.png", AttachmentTypePolicy.pictureFilename("photo", "image/png"))
        assertEquals("a.jpg", AttachmentTypePolicy.jpegFilename("a.png"))
    }

    @Test
    fun aChipsSecondLineIsItsTypeAndSize() {
        val attachment = Attachment(
            id = "1",
            name = "clip.mp4",
            uri = "file:///tmp/clip.mp4",
            mimeType = "video/mp4",
            kind = AttachmentKind.Video,
            byteCount = 21L * 1024 * 1024,
        )
        assertEquals("MP4 · 21 MB", AttachmentTypePolicy.detailLabel(attachment))
        assertEquals("clip.mp4", AttachmentTypePolicy.displayName(attachment))
    }

    // --- long pastes (iOS PastedTextAttachment.swift:14-150) ---

    @Test
    fun aLongPasteBecomesATextAttachmentAndAShortOneStaysInTheField() {
        assertFalse(PastedText.becomesAttachment("a".repeat(PastedText.CHARACTER_THRESHOLD)))
        assertTrue(PastedText.becomesAttachment("a".repeat(PastedText.CHARACTER_THRESHOLD + 1)))
    }

    @Test
    fun onlyAnInsertedRunCountsAsAPaste() {
        assertEquals("world", PastedText.inserted("hello ", "hello world"))
        assertEquals("x", PastedText.inserted("ab", "axb"))
        assertEquals("d", PastedText.inserted("abc", "abcd"))
        assertNull(PastedText.inserted("abc", "ab"))
        assertNull(PastedText.inserted("abc", "abc"))
        // Replacing a selection is an insertion too.
        assertEquals("XY", PastedText.inserted("a-b", "aXY-b"))
    }

    @Test
    fun aPasteIsNamedLikeDesktopsAndReadsAsPastedText() {
        val name = PastedText.filename(now = 1_700_000_000_000)
        assertTrue(name.startsWith("pasted_content_2023-11-14_22-13-20-000_"))
        assertTrue(name.endsWith(".txt"))
        assertTrue(PastedText.isPastedText(name))
        assertTrue(PastedText.isPastedText("prefix-" + name))
        assertFalse(PastedText.isPastedText("notes.txt"))
        assertEquals(
            "Pasted text",
            AttachmentTypePolicy.displayName(
                Attachment("1", name, "file:///tmp/x", "text/plain", AttachmentKind.Document),
            ),
        )
    }

    @Test
    fun aPastesFirstLineIsItsChipAndItsPreview() {
        assertEquals("Hello there", PastedText.preview("\n  \nHello there\nsecond line"))
        assertEquals("abc…", PastedText.preview("abcdef", limit = 3))
    }

    // --- bounded data URLs (iOS DataURLLimits.swift) ---

    @Test
    fun aDataUrlIsBoundedBeforeItIsDecoded() {
        assertTrue(DataURLLimits.isBase64CharacterCountWithinLimit(DataURLLimits.MAX_BASE64_CHARACTERS))
        assertFalse(DataURLLimits.isBase64CharacterCountWithinLimit(DataURLLimits.MAX_BASE64_CHARACTERS + 1))
        assertFalse(DataURLLimits.isBoundedBase64DataUrl("data:text/plain,hello"))
        assertTrue(DataURLLimits.isBoundedBase64DataUrl("data:text/plain;base64,aGVsbG8="))
        assertFalse(DataURLLimits.isBoundedBase64DataUrl("data:text/plain;base64,aGVsbG8=", prefix = "data:image/"))
        assertEquals("hello", String(DataURLLimits.decodeBase64DataUrl("data:text/plain;base64,aGVsbG8=")!!))
        assertNull(DataURLLimits.decodeBase64DataUrl("data:text/plain;base64,!!!"))
        assertNull(DataURLLimits.decodeBase64DataUrl("data:text/plain;base64,aGVsbG8é"))
        assertEquals("hello!", String(DataURLLimits.decodeBase64DataUrl("data:a;n=\uD83D\uDE00;base64,aGVsbG8h")!!))
        assertNull(DataURLLimits.decodeBase64DataUrl("data:text/plain;base64,"))
    }

    @Test
    fun aDataUrlMayHoldThirtyTwoMegabytesAndLineBreaks() {
        assertEquals(32 * 1024 * 1024, DataURLLimits.MAX_DECODED_BYTES)
        val picture = ByteArray(DataURLLimits.MAX_DECODED_BYTES) { it.toByte() }
        val url = "data:image/png;base64," + Base64.getMimeEncoder().encodeToString(picture)
        assertArrayEquals(picture, DataURLLimits.decodeBase64DataUrl(url, prefix = "DATA:image/"))
        assertFalse("one group more", DataURLLimits.isBoundedBase64DataUrl(url + "AAAA"))
    }

    // --- picture upload (iOS PictureUpload.swift:12-30) ---

    @Test
    fun aPictureOver2048PixelsIsResized() {
        assertTrue(PictureUpload.shouldResize(4000, 3000))
        assertFalse(PictureUpload.shouldResize(2048, 1500))
        assertEquals(listOf(4096, 3072, 2048), PictureUpload.PIXEL_SIZES)
        assertEquals("image/png", PictureUpload.outputMimeType(seeThrough = true))
        assertEquals("image/jpeg", PictureUpload.outputMimeType(seeThrough = false))
    }

    @Test
    fun aMessageFullOfPicturesStaysWithinWhatHermesTakes() {
        assertEquals(3_932_160L, PictureUpload.targetBytes(1))
        assertEquals(3_932_160L, PictureUpload.targetBytes(34))
        assertTrue(100 * PictureUpload.targetBytes(100) <= 128L * 1024 * 1024)
    }

    @Test
    fun aPictureIsDecodedWithinAHundredMegabytes() {
        assertEquals("12 MP", 1, PictureUpload.sampleSize(4080, 3060, 4096))
        assertEquals("24 MP", 1, PictureUpload.sampleSize(5712, 4284, 4096))
        assertEquals("36 MP, square", 2, PictureUpload.sampleSize(6000, 6000, 4096))
        assertEquals("50 MP", 2, PictureUpload.sampleSize(8160, 6120, 4096))
        assertEquals("200 MP", 4, PictureUpload.sampleSize(16320, 12240, 4096))
        assertEquals("panorama", 2, PictureUpload.sampleSize(12000, 1000, 4096))
    }

    @Test
    fun anUploadGetsTwoMinutesOrASecondPerSixtyFourKilobytes() {
        assertEquals(120_000L, PictureUpload.uploadTimeoutMs(0))
        assertEquals(120_000L, PictureUpload.uploadTimeoutMs(1_000_000))
        assertEquals(240_000L, PictureUpload.uploadTimeoutMs(15_360_000))
    }

    // --- the prompt (iOS AppState+ChatTakeover.swift:475-480) ---

    @Test
    fun fileReferencesGoAheadOfTheWords() {
        assertEquals("hi", AttachmentText.promptText("hi", emptyList()))
        assertEquals("@file:/a.pdf", AttachmentText.promptText("  ", listOf("@file:/a.pdf")))
        assertEquals(
            "@file:/a.pdf\n@file:/b.txt\n\nhi",
            AttachmentText.promptText("hi", listOf("@file:/a.pdf", "@file:/b.txt")),
        )
    }

    @Test
    fun aStoredPromptHidesItsReferencesAndHermesFooter() {
        assertEquals(
            "look at this",
            AttachmentText.visibleUserText("@file:/tmp/a.pdf\n\nlook at this"),
        )
        assertEquals(
            "look at this",
            AttachmentText.visibleUserText(
                "@file:/tmp/a.pdf\n\nlook at this\n\n--- Attached Context ---\n[file] a.pdf",
            ),
        )
        // A heading typed in a message without a reference stays.
        assertEquals(
            "notes\n--- Attached Context ---",
            AttachmentText.visibleUserText("notes\n--- Attached Context ---"),
        )
        // A picture's reference is not the user's words either (iOS
        // `visibleUserText`, HermesClient.swift:7457-7474).
        assertEquals(
            "look at this",
            AttachmentText.visibleUserText("look at this\n@image:/x/a.png"),
        )
    }

    // --- file.attach references (iOS HermesClient.swift:5578-5608) ---

    @Test
    fun aFileAttachReplyBecomesAnAtFileReference() {
        val json = Json.parseToJsonElement(
            """{"attached":true,"path":"/ws/my file.pdf","ref_text":"@file:/ws/my file.pdf"}""",
        )
        assertEquals("@file:/ws/my file.pdf", Parse.fileAttachmentReference(json))
        val quoted = Json.parseToJsonElement("""{"path":"/ws/my file.pdf"}""")
        assertEquals("@file:`/ws/my file.pdf`", Parse.fileAttachmentReference(quoted))
        assertNull(Parse.fileAttachmentReference(Json.parseToJsonElement("""{"attached":true}""")))
    }

    // --- pictures in replies ---

    @Test
    fun aRepliesMarkdownPicturesAreFound() {
        val markdown = """
            Before ![a cat](https://example.com/cat.png) after
            ![rel](/api/fs/download?path=x.png "title")
            `![inline](https://example.com/code.png)`
            ```
            ![fenced](https://example.com/fenced.png)
            ```
        """.trimIndent()
        val pictures = ReplyPictures.pictures(markdown)
        assertEquals(
            listOf(
                "https://example.com/cat.png" to "a cat",
                "/api/fs/download?path=x.png" to "rel",
            ),
            pictures,
        )
    }

    @Test
    fun aPictureResolvesAgainstTheDashboard() {
        assertEquals(
            "https://box:9443/api/fs/download?path=x.png",
            ReplyPictures.resolve("/api/fs/download?path=x.png", "https://box:9443"),
        )
        assertEquals(
            "https://example.com/a.png",
            ReplyPictures.resolve("https://example.com/a.png", "https://box:9443"),
        )
        assertEquals(
            "data:image/png;base64,aGVsbG8=",
            ReplyPictures.resolve("data:image/png;base64,aGVsbG8=", null),
        )
        assertNull(ReplyPictures.resolve("images/a.png", "https://box"))
        assertNull(ReplyPictures.resolve("javascript:alert(1)", "https://box"))
    }

    @Test
    fun aMediaTagPictureIsFoundAndResolvedThroughTheGateway() {
        val markdown = """
            Here you go:
            MEDIA:/Users/redna/.hermes/cache/scratch/chart.png
            MEDIA:/tmp/report.pdf
        """.trimIndent()
        val pictures = ReplyPictures.pictures(markdown)
        assertEquals(
            listOf("/Users/redna/.hermes/cache/scratch/chart.png" to "chart.png"),
            pictures,
        )
        // A host picture path stays bare: Coil's gateway fetcher reads it
        // through /api/fs/read-data-url; the dashboard never serves the path.
        assertEquals(
            "/Users/redna/.hermes/cache/scratch/chart.png",
            ReplyPictures.resolve("/Users/redna/.hermes/cache/scratch/chart.png", "https://box:9443"),
        )
        // A dashboard route whose query names a picture still joins baseUrl.
        assertEquals(
            "https://box:9443/api/fs/download?path=x.png",
            ReplyPictures.resolve("/api/fs/download?path=x.png", "https://box:9443"),
        )
    }

    @Test
    fun theGalleryHasTheTaggedPicturesTheChatDraws() {
        val markdown = "See MEDIA:/tmp/my a.png here\nMEDIA:`/tmp/b c.png`\nMEDIA:https://example.com/d.png?v=1\n" +
            "MEDIA:/tmp/logo.svg\n> MEDIA:/tmp/quoted.png\n```\nMEDIA:/tmp/code.png\n```"
        assertEquals(
            listOf("/tmp/my a.png", "/tmp/b c.png", "https://example.com/d.png?v=1"),
            ReplyPictures.urls(markdown),
        )
    }

    @Test
    fun aTaggedVideoIsNotAGalleryPicture() {
        assertEquals(
            listOf("/tmp/a.png", "/tmp/hand.mp4"),
            ReplyPictures.urls("MEDIA:/v.mp4\n[Demo](MEDIA:https://example.com/w.mp4) and MEDIA:/tmp/a.png\n![hand](/tmp/hand.mp4)"),
        )
    }

    @Test
    fun aHostVideoPathStaysBareLikeAPicturePath() {
        // A MEDIA: video's host path travels the same way: bare, so the
        // bytes read (gateway data-url route) names the host file itself.
        assertEquals(
            "/home/redna/clips/demo.mp4",
            ReplyPictures.resolve("/home/redna/clips/demo.mp4", "https://box:9443"),
        )
        assertEquals(
            "https://example.com/demo.mov",
            ReplyPictures.resolve("https://example.com/demo.mov", "https://box:9443"),
        )
    }

    // --- pictures fetched before a tap (own origin only) ---

    @Test
    fun aSameOriginPictureIsOurs() {
        assertTrue(
            ReplyPictures.isSameOrigin("https://dash.example.com/api/fs/x.png", "https://dash.example.com"),
        )
        assertTrue(
            ReplyPictures.isSameOrigin("https://dash.example.com/api/fs/x.png", "https://dash.example.com/"),
        )
        assertTrue(
            ReplyPictures.isSameOrigin("https://dash.example.com/x.png", "https://dash.example.com:443"),
        )
    }

    @Test
    fun aPictureFromAnotherOriginIsNotOurs() {
        val base = "https://dash.example.com"
        assertFalse(ReplyPictures.isSameOrigin("https://other.example.com/x.png", base))
        assertFalse(ReplyPictures.isSameOrigin("https://api.dash.example.com/x.png", base))
        assertFalse(ReplyPictures.isSameOrigin("http://dash.example.com/x.png", base))
        assertFalse(ReplyPictures.isSameOrigin("https://dash.example.com:8443/x.png", base))
    }

    @Test
    fun anUnknownOriginIsNeverOurs() {
        assertFalse(ReplyPictures.isSameOrigin("https://dash.example.com/x.png", null))
        assertFalse(ReplyPictures.isSameOrigin("https://dash.example.com/x.png", "  "))
        assertFalse(ReplyPictures.isSameOrigin("/api/fs/x.png", "https://dash.example.com"))
    }

    // --- pictures a stored prompt names (iOS splitUserImageReferences) ---

    @Test
    fun aStoredPromptsPictureReferenceBecomesAPictureUnderItsWords() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "Look at this\n@image:/home/redna/.hermes/images/upload_ab12.jpg",
            messageId = "row-41",
        )
        assertEquals("Look at this", split.text)
        val picture = split.attachments.single()
        assertEquals("/home/redna/.hermes/images/upload_ab12.jpg", picture.uri)
        assertEquals("upload_ab12.jpg", picture.name)
        assertEquals("image/jpeg", picture.mimeType)
        assertEquals(AttachmentKind.Image, picture.kind)
        assertEquals("row-41-gateway-image-0", picture.id)
    }

    @Test
    fun severalPicturesKeepTheirOrderAndAPathWithSpaces() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "Two photos\n" +
                "@image:/home/redna/.hermes/images/a.png\n" +
                "@image:`/home/redna/.hermes/images/my holiday.jpg`",
            messageId = "row-7",
        )
        assertEquals("Two photos", split.text)
        assertEquals(
            listOf(
                "/home/redna/.hermes/images/a.png",
                "/home/redna/.hermes/images/my holiday.jpg",
            ),
            split.attachments.map { it.uri },
        )
        assertEquals(listOf("a.png", "my holiday.jpg"), split.attachments.map { it.name })
        assertEquals(listOf("image/png", "image/jpeg"), split.attachments.map { it.mimeType })
    }

    @Test
    fun everyQuoteFormOfAReferenceAndTheGatewaysHintAreRead() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "Compare\n" +
                "@image:\"/home/redna/.hermes/images/one.png\"\n" +
                "@image:'/home/redna/.hermes/images/two.png'\n" +
                "[Image attached at: /root/.hermes/cache/images/img_9f.jpg]",
            messageId = "row-8",
        )
        assertEquals("Compare", split.text)
        assertEquals(
            listOf(
                "/home/redna/.hermes/images/one.png",
                "/home/redna/.hermes/images/two.png",
                "/root/.hermes/cache/images/img_9f.jpg",
            ),
            split.attachments.map { it.uri },
        )
    }

    @Test
    fun aReferenceTypedInsideTheWordsLeavesTheWordsAroundIt() {
        // A reference Hermes added sits on its own line; one inside the words
        // goes where it stood and the spaces either side stay, as on iOS.
        val split = AttachmentText.splitUserAttachmentReferences(
            "Before\n@image:/x/a.png\nAfter!",
            messageId = "row-9",
        )
        assertEquals("Before\n\nAfter!", split.text)
        assertEquals(listOf("/x/a.png"), split.attachments.map { it.uri })
    }

    @Test
    fun aPromptThatIsOnlyPicturesShowsNoWords() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "@image:/root/.hermes/images/a.png\n[image]",
            messageId = "row-10",
        )
        assertEquals("", split.text)
        assertEquals(listOf("/root/.hermes/images/a.png"), split.attachments.map { it.uri })
    }

    @Test
    fun theSamePictureNamedTwiceIsOnePicture() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "Here\n@image:/root/.hermes/images/a.png\n@image:`/root/.hermes/images/a.png`",
            messageId = "row-11",
        )
        assertEquals("Here", split.text)
        assertEquals(listOf("/root/.hermes/images/a.png"), split.attachments.map { it.uri })
    }

    @Test
    fun aPictureWithoutFileNameKeepsDefaultName() {
        val split = AttachmentText.splitUserAttachmentReferences(
            "@image:/",
            messageId = "row-12",
        )
        assertEquals("Attached image", split.attachments.single().name)
    }

    /** A stream of [size] bytes that never holds more than one chunk. */
    private class GeneratedStream(private val size: Long) : InputStream() {
        var readCount = 0L

        override fun read(): Int = if (readCount < size) {
            readCount++
            'a'.code
        } else {
            -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (readCount >= size) return -1
            val count = minOf(length.toLong(), size - readCount).toInt()
            java.util.Arrays.fill(buffer, offset, offset + count, 'a'.code.toByte())
            readCount += count
            return count
        }
    }
}
