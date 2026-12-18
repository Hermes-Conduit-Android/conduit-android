package app.conduit.android.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class DictationFormatterTest {
    private val en = Locale.US

    @Test fun punctuatesLongDictatedQuestionsAndStatements() {
        assertEquals(
            "Hello, are you there?",
            DictationFormatter.format("hello are you there", locale = en),
        )
        assertEquals(
            "Hey, can you check my calendar tomorrow and see if I have any meetings after three?",
            DictationFormatter.format(
                "hey can you check my calendar tomorrow and see if i have any meetings after three",
                locale = en,
            ),
        )
        assertEquals(
            "Hey Hermes, what's on my schedule today?",
            DictationFormatter.format(
                "hey hermes what's on my schedule today",
                customWords = listOf("Hermes"),
                locale = en,
            ),
        )
        assertEquals(
            "Actually wait, can you check my email instead?",
            DictationFormatter.format("actually wait can you check my email instead", locale = en),
        )
        assertEquals(
            "I wanted to go to the gym, but I think I have a meeting at three.",
            DictationFormatter.format("i wanted to go to the gym but i think i have a meeting at three", locale = en),
        )
        assertEquals(
            "Do the build first, and then let me know if anything fails.",
            DictationFormatter.format("do the build first and then let me know if anything fails", locale = en),
        )
    }

    @Test fun splitsMidSentencePivotsIntoCleanSentences() {
        assertEquals(
            "Okay, thanks. Also, can you remind me to buy milk when I get home?",
            DictationFormatter.format(
                "okay thanks also can you remind me to buy milk when i get home",
                locale = en,
            ),
        )
        assertEquals(
            "I think it's broken. However, it worked yesterday.",
            DictationFormatter.format("i think it's broken however it worked yesterday", locale = en),
        )
        assertEquals(
            "Check my calendar tomorrow. By the way, did I get an email from Alex?",
            DictationFormatter.format(
                "check my calendar tomorrow by the way did i get an email from alex",
                customWords = listOf("Alex"),
                locale = en,
            ),
        )
    }

    @Test fun distinguishesQuestionsFromImperativesAndStatements() {
        assertEquals(
            "Don't forget to update the docs before opening the PR.",
            DictationFormatter.format(
                "don't forget to update the docs before opening the pr",
                customWords = listOf("PR"),
                locale = en,
            ),
        )
        assertEquals(
            "Don't you think that's better?",
            DictationFormatter.format("don't you think that's better", locale = en),
        )
        assertEquals(
            "Do the laundry before noon.",
            DictationFormatter.format("do the laundry before noon", locale = en),
        )
        assertEquals(
            "Do you know when the package arrives?",
            DictationFormatter.format("do you know when the package arrives", locale = en),
        )
        assertEquals(
            "Is the server running right now?",
            DictationFormatter.format("is the server running right now", locale = en),
        )
        assertEquals(
            "What a great idea.",
            DictationFormatter.format("what a great idea", locale = en),
        )
        assertEquals(
            "How to fix the build.",
            DictationFormatter.format("how to fix the build", locale = en),
        )
        assertEquals(
            "You're free tomorrow, right?",
            DictationFormatter.format("you're free tomorrow right", locale = en),
        )
        assertEquals(
            "Turn right at the corner.",
            DictationFormatter.format("turn right at the corner", locale = en),
        )
        assertEquals(
            "Yes, that sounds good.",
            DictationFormatter.format("yes that sounds good", locale = en),
        )
        assertEquals(
            "No problem at all.",
            DictationFormatter.format("no problem at all", locale = en),
        )
    }

    @Test fun preservesExistingPunctuationUrlsCamelCaseSlashCommandsAndNonEnglish() {
        assertEquals(
            "Already punctuated! Don't touch this, please?",
            DictationFormatter.format("Already punctuated! Don't touch this, please?", locale = en),
        )
        assertEquals(
            "/model sonnet",
            DictationFormatter.format(" /model sonnet ", locale = en),
        )
        assertEquals(
            "Check https://example.com/foo.bar and v0.2.12.",
            DictationFormatter.format("check https://example.com/foo.bar and v0.2.12", locale = en),
        )
        assertEquals(
            "iOS and iPhone work with OpenAI.",
            DictationFormatter.format("iOS and iPhone work with openai", customWords = listOf("OpenAI"), locale = en),
        )
        // Non-English locales must not capitalize standalone "i" (e.g. Polish "i" = "and").
        assertEquals(
            "Kawa i herbata",
            DictationFormatter.format("kawa i herbata", locale = Locale.forLanguageTag("pl-PL")),
        )
    }

    @Test fun handlesSpecialEdgeCasesCleanly() {
        // Punctuation-only and trailing comma inputs.
        assertEquals("", DictationFormatter.format("   ", locale = en))
        assertEquals(",", DictationFormatter.format(",", locale = en))
        assertEquals("Hello.", DictationFormatter.format("hello,", locale = en))
        assertEquals("Hey Hermes.", DictationFormatter.format("Hey Hermes,", locale = en))

        // Multi-label domains, emails, abbreviations, URL /i/ paths, and newlines.
        assertEquals(
            "Visit www.example.com and sub.domain.dev or email john.doe@example.com at 3 p.m.",
            DictationFormatter.format(
                "visit www.example.com and sub.domain.dev or email john.doe@example.com at 3 p.m.",
                locale = en,
            ),
        )
        assertEquals(
            "Check https://example.com/i/test for e.g. logs.",
            DictationFormatter.format("check https://example.com/i/test for e.g. logs", locale = en),
        )
        assertEquals(
            "Hello\nWorld.",
            DictationFormatter.format("hello\nWorld", locale = en),
        )

        // Custom words containing regex-special replacement chars ($ / \).
        assertEquals(
            "Export \$HERMES and C\\D now.",
            DictationFormatter.format("export \$hermes and c\\d now", customWords = listOf("\$HERMES", "C\\D"), locale = en),
        )

        // Multi-sentence trailing question, WH contractions, "what if", and custom-word proper nouns.
        assertEquals(
            "Hello. How are you?",
            DictationFormatter.format("hello. how are you", locale = en),
        )
        assertEquals(
            "Where'd you go?",
            DictationFormatter.format("where'd you go", locale = en),
        )
        assertEquals(
            "What if the build fails?",
            DictationFormatter.format("what if the build fails", locale = en),
        )
        assertEquals(
            "Is Hermes running?",
            DictationFormatter.format("is hermes running", customWords = listOf("Hermes"), locale = en),
        )
    }
}
