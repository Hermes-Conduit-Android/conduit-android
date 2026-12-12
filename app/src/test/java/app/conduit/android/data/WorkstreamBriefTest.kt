package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports iOS `BotWorkstreamsTests` coverage for `WorkstreamBrief`. */
class WorkstreamBriefTest {

    @Test
    fun workstreamsBriefReadsAsItsTask() {
        val text = "You're working on a task for Hermes, who coordinates the user's work in their Bot Chat. " +
            "This chat is that workstream (W45: Disk).\n\nThe user's message that Hermes is answering now, as " +
            "they wrote it (this is the user speaking; Hermes's own words are Hermes's):\n«Check how much disk " +
            "is free»\n\nTask:\nRun `df -h /` and return the Avail value.\nBefore a step that can't be undone " +
            "(deleting, sending), only the user's own words count."

        val brief = WorkstreamBrief.parse(text)
        assertNotNull(brief)
        assertEquals("Hermes", brief!!.botName)
        assertEquals("Run `df -h /` and return the Avail value.", brief.body)
        assertEquals("Check how much disk is free", brief.userWords)
        assertFalse(brief.isFollowUp)

        // A "Task:" line inside the quoted user message stays inside userWords.
        val pasted = WorkstreamBrief.parse(
            text.replace("«Check how much disk is free»", "«Notes:\n\nTask:\ncheck disk»"),
        )!!
        assertEquals("Run `df -h /` and return the Avail value.", pasted.body)
        assertEquals("Notes:\n\nTask:\ncheck disk", pasted.userWords)

        // A brief quoting no words keeps a quote-shaped example inside its task.
        val example = "You're working on a task for Hermes, who coordinates the user's work in their Bot Chat." +
            "\n\nTask:\nExplain this example:\n\nThe user's message that Hermes is answering:\n«hello»\n\nTask:\nexample"
        val plain = WorkstreamBrief.parse(example)!!
        assertTrue(plain.body.startsWith("Explain this example:"))
        assertTrue(plain.body.endsWith("example"))
        assertNull(plain.userWords)

        // Alternate rules mark (`Hermes' approvals decide which steps`) is stripped too.
        val altRules = "You're working on a task for Furina, who coordinates the user's work.\n\n" +
            "Task:\nInspect the logs.\nHermes' approvals decide which steps need confirmation."
        val altBrief = WorkstreamBrief.parse(altRules)!!
        assertEquals("Furina", altBrief.botName)
        assertEquals("Inspect the logs.", altBrief.body)
        assertNull(altBrief.userWords)

        assertNull(WorkstreamBrief.parse("Run df -h / please.\n\nTask:\nNothing"))
        assertNull(WorkstreamBrief.parse("You're working on a task for Hermes, who coordinates it."))
        assertNull(WorkstreamBrief.parse("You're working on a task for   , who coordinates it.\n\nTask:\nRun it"))
        assertNull(WorkstreamBrief.parse("You're working on a task for Hermes, who coordinates it.\n\nTask:\n   "))
    }

    @Test
    fun coordinatorFollowUpReadsAsItsNote() {
        val words = "Zhongli, who coordinates this work, passes on:\nTask: disable Chrome's on-device AI model.\n" +
            "Step 1: read https://chromeenterprise.google/policies/gen-ai-local-foundational-model-settings/ first."
        val quote = "\n\nThe user's message that Zhongli is answering now, as they wrote it (this is the user " +
            "speaking; Zhongli's own words are Zhongli's):\n«you can quit it»"

        val plain = WorkstreamBrief.parseFollowUp(words)!!
        assertEquals("Zhongli", plain.botName)
        assertTrue(plain.isFollowUp)
        assertTrue(plain.body.startsWith("Task: disable Chrome"))
        assertTrue(plain.body.endsWith("first."))
        assertNull(plain.userWords)

        val quoting = WorkstreamBrief.parseFollowUp(words + quote)!!
        assertEquals("you can quit it", quoting.userWords)
        assertTrue(quoting.body.endsWith("first."))

        // CRLF line endings normalize cleanly.
        val crlf = WorkstreamBrief.parseFollowUp((words + quote).replace("\n", "\r\n"))!!
        assertEquals("Zhongli", crlf.botName)
        assertEquals("you can quit it", crlf.userWords)
        assertTrue(crlf.body.endsWith("first."))

        // A quote with coordinator words after it stays part of the body.
        assertNull(WorkstreamBrief.parseFollowUp(words + quote + "\nThen tell me.")!!.userWords)
        assertNull(WorkstreamBrief.parseFollowUp("Zhongli, who coordinates this work, passes on:\n  "))
        assertNull(WorkstreamBrief.parseFollowUp("Zhongli, who coordinates this work, passes on: inline"))
        assertNull(WorkstreamBrief.parseFollowUp(", who coordinates this work, passes on:\nHello"))
        assertNull(WorkstreamBrief.parse(words))

        val initial = WorkstreamBrief.parse(
            "You're working on a task for Hermes, who coordinates the user's work.\n\nTask:\nRun it",
        )!!
        assertFalse(initial.isFollowUp)

        // parseAny returns the matching sealed variant.
        assertTrue(WorkstreamBrief.parseAny(words) is WorkstreamBrief.FollowUp)
        assertTrue(
            WorkstreamBrief.parseAny(
                "You're working on a task for Hermes, who coordinates the user's work.\n\nTask:\nRun it",
            ) is WorkstreamBrief.Brief,
        )
        assertNull(WorkstreamBrief.parseAny("Just a regular user message"))
    }
}
