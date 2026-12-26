package app.conduit.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceModelsTest {
    @Test fun readAloudSpeedLabelsAndChoices() {
        assertEquals(listOf("1x", "1.25x", "1.5x", "1.75x", "2x"), ReadAloudSpeed.entries.map { it.label })
        assertEquals(ReadAloudSpeed.Fast, ReadAloudSpeed.closest(1.3f))
        assertEquals(ReadAloudSpeed.Double, ReadAloudSpeed.closest(3f))
        assertEquals(ReadAloudSpeed.Normal, ReadAloudSpeed.of(null))
        assertEquals(ReadAloudSpeed.Normal, ReadAloudSpeed.of(0.9f))
        assertEquals(ReadAloudSpeed.Faster, ReadAloudSpeed.of(1.5f))
    }

    @Test fun dictationEngineResolution() {
        assertEquals(DictationEngine.Android, DictationEngine.resolved(null))
        assertEquals(DictationEngine.Android, DictationEngine.resolved("apple"))
        assertEquals(DictationEngine.Hermes, DictationEngine.resolved("hermes"))
        assertEquals(DictationEngine.Hermes, DictationEngine.forVoiceMessage(null, DictationEngine.Hermes))
        assertEquals(DictationEngine.Android, DictationEngine.forVoiceMessage("android", DictationEngine.Hermes))
        assertEquals(DictationEngine.Hermes, DictationEngine.forVoiceMessage("hermes", DictationEngine.Hermes))
        assertEquals(DictationEngine.Android, DictationEngine.forVoiceMessage("android", DictationEngine.Android))
        assertEquals(DictationEngine.Android, DictationEngine.forVoiceMessage(null, DictationEngine.Android))
        assertEquals(DictationEngine.Hermes, DictationEngine.forVoiceMessage("bogus", DictationEngine.Hermes))
        assertEquals(DictationEngine.Android, DictationEngine.forVoiceMessage("", DictationEngine.Android))
    }

    @Test fun hermesTakesOverWhenThePhonesRecognizerCannotHearTheLanguage() {
        // Every Android recognizer failed before any words, and Hermes can transcribe.
        assertEquals(DictationEngine.Hermes, DictationFallback.engine(DictationEngine.Android, hermesAvailable = true, androidUnusable = true))
        // Nothing failed yet: the person's choice stands.
        assertEquals(DictationEngine.Android, DictationFallback.engine(DictationEngine.Android, hermesAvailable = true, androidUnusable = false))
        // No Hermes to fall back to: the phone's own failure is shown, as before.
        assertEquals(DictationEngine.Android, DictationFallback.engine(DictationEngine.Android, hermesAvailable = false, androidUnusable = true))
        // A Hermes choice stands whatever the phone's recognizer state.
        assertEquals(DictationEngine.Hermes, DictationFallback.engine(DictationEngine.Hermes, hermesAvailable = true, androidUnusable = false))
        assertEquals(DictationEngine.Hermes, DictationFallback.engine(DictationEngine.Hermes, hermesAvailable = false, androidUnusable = true))
        assertEquals(DictationEngine.Hermes, DictationFallback.engine(DictationEngine.Hermes, hermesAvailable = false, androidUnusable = false))
        assertEquals(DictationEngine.Hermes, DictationFallback.engine(DictationEngine.Hermes, hermesAvailable = true, androidUnusable = true))
        // Android stays selected while usable even without Hermes.
        assertEquals(DictationEngine.Android, DictationFallback.engine(DictationEngine.Android, hermesAvailable = false, androidUnusable = false))
    }

    @Test fun narratedActionsAndEmojiAreNotSpoken() {
        assertEquals("Hello there. Fine.", SpokenText.filter("Hello there. *sets down the gavel slowly* Fine."))
        // One or two emphasised words are speech.
        assertEquals("That is *really* good", SpokenText.filter("That is *really* good"))
        assertEquals("A _b_ c", SpokenText.filter("A _b_ c"))
        // snake_case and multiplication are text.
        assertEquals("use my_var_name and 2*3", SpokenText.filter("use my_var_name and 2*3"))
        assertEquals("price * units", SpokenText.filter("price * units"))
        // An unclosed marker is text.
        assertEquals("*never closed here", SpokenText.filter("*never closed here"))
        assertEquals("Nice work", SpokenText.filter("Nice 🎉 work"))
        // Plain arrows are read; the emoji ones are not.
        assertEquals("a → b", SpokenText.filter("a → b"))
        assertEquals("Done", SpokenText.filter("Done ✅").trim())
    }

    @Test fun streamFilterMatchesWholeTextAcrossSplitActionMarkers() {
        val filter = SpokenText.StreamFilter()
        val out = buildString {
            append(filter.append("Hello. *sets down"))
            append(filter.append(" the gavel* Goodbye."))
            append(filter.finish())
        }
        assertEquals(SpokenText.filter("Hello. *sets down the gavel* Goodbye."), out)

        val unclosed = SpokenText.StreamFilter()
        val flushed = buildString {
            append(unclosed.append("Keep *this open"))
            append(unclosed.finish())
        }
        assertEquals("Keep *this open", flushed)
    }

    @Test fun aLongNarratedActionIsLeftOutAndAnUnclosedOneIsSaidAfterAThousandCharacters() {
        val narration = "looks out over the harbour ".repeat(30).trim()
        assertEquals("Well. Yes.", SpokenText.filter("Well. *$narration* Yes."))
        val filter = SpokenText.StreamFilter()
        val out = "Well. *$narration* Yes.".chunked(7).joinToString("") { filter.append(it) } + filter.finish()
        assertEquals("Well. Yes.", out)

        val unclosed = SpokenText.StreamFilter()
        assertEquals("", unclosed.append("*" + "a".repeat(998)))
        assertEquals("*" + "a".repeat(999), unclosed.append("a"))
    }

    @Test fun streamFilterMatchesWholeTextAcrossSplitMediaTagsAndBoundaries() {
        fun stream(vararg chunks: String): String {
            val f = SpokenText.StreamFilter()
            return buildString {
                chunks.forEach { append(f.append(it)) }
                append(f.finish())
            }
        }

        // Split inline MEDIA tag body and split MEDIA: prefix.
        assertEquals(
            SpokenText.filter("Hello. MEDIA:/tmp/photo.png\nDone."),
            stream("Hello. MEDIA:/tmp/", "photo.png\nDone."),
        )
        assertEquals(
            SpokenText.filter("Hello. MEDIA:/tmp/photo.png\nDone."),
            stream("Hello. MED", "IA:/tmp/", "photo.png\nDone."),
        )
        // Standalone line MEDIA tag split across indent, prefix, path, and newline.
        assertEquals(
            SpokenText.filter("Here you go.\n  MEDIA:/tmp/a.png  \nEnjoy"),
            stream("Here you go.\n  MED", "IA:/tmp/", "a.png  ", "\nEnjoy"),
        )
        // Incomplete prefix at EOF is preserved literally.
        assertEquals(
            SpokenText.filter("Hello. MED"),
            stream("Hello. MED"),
        )
        // Terminal closing marker waits for lookahead so intraword underscore is skipped.
        assertEquals(
            SpokenText.filter("_checks the foo_bar value_ Hello."),
            stream("_checks the foo_", "bar value_ Hello."),
        )
        // Closing marker at EOF resolves on finish().
        assertEquals(
            SpokenText.filter("Hello. _checks the foo_"),
            stream("Hello. _checks the foo_"),
        )
        // Emoji removal does not alter lexical boundary context for next action marker.
        assertEquals(
            SpokenText.filter("Hi🎉*sets down the gavel* Bye."),
            stream("Hi🎉", "*sets down the gavel* Bye."),
        )
    }

    @Test fun mediaTagsAreNotSpoken() {
        assertEquals("Here you go.\nEnjoy", SpokenText.dropMediaTags("Here you go.\nMEDIA:/tmp/a.png\nEnjoy"))
        assertEquals("text  more", SpokenText.dropMediaTags("text MEDIA:/x.png more"))
    }

    @Test fun markdownMarksAreNotReadByThePhonesVoice() {
        assertEquals("Québec is nice", SpokenText.forDevice("**Québec** is nice"))
        assertEquals("See the docs now", SpokenText.forDevice("See [the docs](https://example.com/a_b) now"))
        assertEquals("Title\nitem one\nitem two", SpokenText.forDevice("# Title\n- item one\n* item two"))
        // Fence lines go; the code between them is still text.
        assertEquals("before\nx = 1\nafter", SpokenText.forDevice("before\n```kotlin\nx = 1\n```\nafter"))
    }

    @Test fun copyMarkdownStripsFormattingWhilePreservingCodeBlocksAndUrls() {
        assertEquals("bold", SpokenText.copyMarkdown("**bold**"))
        assertEquals("Heading\nquoted\none\ntwo", SpokenText.copyMarkdown("# Heading\n> quoted\n- one\n* two"))
        assertEquals("plain message", SpokenText.copyMarkdown("plain message   "))
        assertEquals("", SpokenText.copyMarkdown(""))
        assertEquals(
            "See the docs (https://example.com/a__b*c) now",
            SpokenText.copyMarkdown("See [**the docs**](https://example.com/a__b*c \"Title\") now"),
        )
        assertEquals("https://example.com", SpokenText.copyMarkdown("[](https://example.com)"))
        assertEquals("label", SpokenText.copyMarkdown("[label]()"))
        assertEquals("https://example.com", SpokenText.copyMarkdown("[https://example.com](https://example.com)"))
        assertEquals(
            "before\n# keep\n  def __init__(self):\n      return 2 * 3\nafter",
            SpokenText.copyMarkdown("before\n```python\n# keep\n  def __init__(self):\n      return 2 * 3\n```\nafter"),
        )
        assertEquals("  -v --flag", SpokenText.copyMarkdown("~~~sh\n  -v --flag\n~~~"))
    }

    @Test fun titleIsTheFirstSpokenLine() {
        assertEquals("Hello world", SpokenText.title("\n## **Hello** world\nmore"))
        val long = "word ".repeat(40)
        val title = SpokenText.title(long)
        assertEquals(80, title.length)
        assertTrue(title.endsWith("…"))
    }

    @Test fun sentencesSplitAtStopsButNotInNumbersOrAbbreviations() {
        val s = SpokenText.sentences("Pi is 3.5 roughly. Dr. Who came! 1. First item\nDone? Yes and the rest")
        assertEquals(listOf("Pi is 3.5 roughly.", "Dr. Who came!", "1. First item", "Done?"), s.finished)
        assertEquals(" Yes and the rest".trim(), s.rest.trim())
    }

    @Test fun chunksStayUnderTheLimitAtSentenceEnds() {
        val text = (1..30).joinToString(" ") { "This is sentence number $it." }
        val chunks = SpokenText.chunks(text, limit = 100)
        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(text, chunks.joinToString(" "))
        val long = "word ".repeat(50).trim()
        val cut = SpokenText.chunks(long, limit = 60)
        assertTrue(cut.all { it.length <= 60 })
        assertEquals(long, cut.joinToString(" "))
        assertTrue(SpokenText.chunks("   ").isEmpty())
    }

    @Test fun wakePhraseNeedsTwoWordsAndMatchesWholeWords() {
        assertFalse(WakePhraseMatcher.isUsable("Hermes"))
        assertTrue(WakePhraseMatcher.isUsable("Hey Hermes"))
        assertTrue(WakePhraseMatcher.isUsable("小爱"))
        assertFalse(WakePhraseMatcher.isUsable("小"))
        val phrases = listOf("Hey Fam", "Hey Fam Work", "Hermes")
        assertEquals("Hey Fam", WakePhraseMatcher.match("ok hey fam what's up", phrases))
        assertNull(WakePhraseMatcher.match("hey family", phrases))
        assertEquals("Hey Fam Work", WakePhraseMatcher.match("Hey, Fam work please", phrases))
        assertNull(WakePhraseMatcher.match("hermes", phrases))
        assertEquals("Hey Hermés", WakePhraseMatcher.match("hey hermes", listOf("Hey Hermés")))
        assertEquals("小爱同学", WakePhraseMatcher.match("你好小爱同学今天", listOf("小爱同学")))
    }

    @Test fun wakePhraseMatchesSpokenOkVariants() {
        for (said in listOf("okay hermes", "OK Hermes", "O.K. Hermes", "okey hermes")) assertEquals("Ok Hermes", WakePhraseMatcher.match(said, listOf("Ok Hermes")))
        assertEquals("Okay Hermes", WakePhraseMatcher.match("ok hermes", listOf("Okay Hermes")))
        assertTrue(WakePhraseMatcher.isUsable("O.K. Hermes"))
        assertFalse(WakePhraseMatcher.isUsable("O.K."))
        for (said in listOf("book hermes", "look hermes", "o.k.a.y hermes")) assertNull(WakePhraseMatcher.match(said, listOf("Ok Hermes")))
        assertEquals(listOf("o", "k", "a", "y"), WakePhraseMatcher.tokens("o.k.a.y"))
    }

    @Test fun wakePhraseListKeepsFirstSpellingAndDropsRepeats() {
        assertEquals(listOf("Hey Fam", "Okay Fam"), WakePhraseMatcher.canonicalizedList(listOf(" Hey Fam ", "hey fam.", "", "Okay Fam")))
        assertEquals("hey fam", WakePhraseMatcher.canonicalized("  Hey Fam! "))
        assertEquals("that's all", WakePhraseMatcher.canonicalized("That’s all"))
        assertEquals("Hey Hermes", WakePhraseMatcher.suggested("Hermes"))
        assertEquals("Hey Hermes", WakePhraseMatcher.suggested("  "))
    }

    @Test fun transcriptionTimeoutScalesWithThePayload() {
        assertEquals(180_000L, HermesSpeech.transcriptionTimeoutMs(10))
        assertEquals(300_000L, HermesSpeech.transcriptionTimeoutMs(3_000_000))
        assertEquals(600_000L, HermesSpeech.transcriptionTimeoutMs(100_000_000))
    }

    @Test fun wavHasAProperHeaderAndRoundTripsAsADataUrl() {
        val pcm = ByteArray(10) { it.toByte() }
        val wav = HermesSpeech.wav(pcm, 16_000)
        assertEquals(54, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals("data", String(wav, 36, 4))
        assertEquals(46, wav[4].toInt()) // 36 + 10
        assertEquals(10, wav[40].toInt())
        assertEquals(0x80.toByte(), wav[24]) // 16000 = 0x3E80, little endian
        assertEquals(0x3E.toByte(), wav[25])
        val url = HermesSpeech.wavDataUrl(pcm)
        assertTrue(url.startsWith("data:audio/wav;base64,"))
        assertTrue(HermesSpeech.decodeDataUrl(url)!!.contentEquals(wav))
        assertNull(HermesSpeech.decodeDataUrl("not a data url"))
        assertNull(HermesSpeech.decodeDataUrl("data:audio/wav,plain"))
    }

    @Test fun providerErrorsLoseLinksAndTokens() {
        val edge = "Edge TTS failed (edge): 403, message='Invalid response status', url='wss://speech.platform.bing.com/x?Token=abc'"
        assertTrue(HermesSpeech.failureMessage(edge).startsWith("Microsoft turned away Edge TTS"))
        assertEquals("Boom at the host", HermesSpeech.failureMessage("Boom at https://x.example/a?b=c the host"))
        assertEquals("Hermes speech stream failed.", HermesSpeech.cleaned("   "))
        val long = HermesSpeech.cleaned("x".repeat(500))
        assertEquals(241, long.length)
        assertNotNull(HermesSpeech.failureMessage("plain"))
    }
}
