package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports iOS `BotWorkstreamsTests` coverage for `BotWorkLinks`. */
class BotWorkLinksTest {

    @Test
    fun workLinksInBotChatReplyBecomeCards() {
        val text = "Started W46 to create and delete the file. [Open W46](conduit://session/20261101_w46?profile=furina) " +
            "See [the docs](https://example.com) too."
        val split = BotWorkLinks.split(text)
        assertNotNull(split)
        assertEquals("Started W46 to create and delete the file. See [the docs](https://example.com) too.", split!!.text)
        assertEquals(listOf("W46"), split.links.map { it.ref })
        assertEquals("Open W46", split.links.first().label)
        assertEquals("20261101_w46", split.links.first().sessionId)
        assertEquals("furina", split.links.first().profile)

        val two = BotWorkLinks.split(
            "W1 is done ([Open W1](conduit://session/a)), W2 too [W2](conduit://session/b).",
        )
        assertNotNull(two)
        assertEquals("W1 is done, W2 too.", two!!.text)
        assertEquals(listOf("W1", "W2"), two.links.map { it.ref })

        assertNull(BotWorkLinks.split("Open [the file](conduit://file?path=/tmp/x)"))
        assertNull(BotWorkLinks.split("No links here."))

        // Only the link's own place changes: code elsewhere stays as written.
        val code = BotWorkLinks.split("Run `ls -a .` then f() , see [Open W3](conduit://session/c)")
        assertNotNull(code)
        assertEquals("Run `ls -a .` then f() , see [W3](conduit://session/c)", code!!.text)
    }

    @Test
    fun desktopSessionRefStrippingRules() {
        // Desktop's reference right after a matching work link goes with the link.
        val desktop = BotWorkLinks.split(
            "W12 is waiting on you ([Open W12](conduit://session/20261103_w12?profile=furina) @session:furina/20261103_w12).",
        )
        assertNotNull(desktop)
        assertEquals("W12 is waiting on you.", desktop!!.text)
        assertEquals(listOf("20261103_w12"), desktop.links.map { it.sessionId })

        // Without a work link, a reference stays untouched.
        assertNull(BotWorkLinks.split("Open it here: @session:20261103_w12"))

        // Only the one right after a work link goes: one in code or another chat's stays.
        val other = BotWorkLinks.split(
            "Join with `hermes open @session:furina/w12`, see @session:old1 or [Open W3](conduit://session/c)",
        )
        assertNotNull(other)
        assertEquals(
            "Join with `hermes open @session:furina/w12`, see @session:old1 or [W3](conduit://session/c)",
            other!!.text,
        )

        // Another session's reference after a work link, or one after an ordinary chat link, stays too.
        val unrelated = BotWorkLinks.split(
            "See [an earlier chat](conduit://session/old) @session:old and [Open W3](conduit://session/c) @session:furina/other",
        )
        assertNotNull(unrelated)
        assertEquals(
            "See [an earlier chat](conduit://session/old) @session:old and [W3](conduit://session/c) @session:furina/other",
            unrelated!!.text,
        )
    }

    @Test
    fun desktopSessionRefStrippingHandlesTruncationNewlinesParensAndStandaloneLines() {
        val fullId = "local-0fdd274d05cab31cf7a0b69e42dc143766be4c9114639f1723aabbccddeeff00"
        val truncId = "local-0fdd274d05cab31cf7a0b69e42dc143766be4c9114639f1723"
        val corruptedTail = "local-0fdd274d99999999999999999999999999999999999999999999999999999999"

        // Truncated @session: ref on same line as full URL (and vice versa).
        val truncRef = BotWorkLinks.split(
            "W5 is checking in the background.\n\n[Open W5](conduit://session/$fullId?profile=centurion) @session:$truncId",
        )!!
        assertEquals("W5 is checking in the background.", truncRef.text)
        assertEquals(listOf("W5"), truncRef.links.map { it.ref })

        val truncUrl = BotWorkLinks.split(
            "W5 is checking.\n\n[Open W5](conduit://session/$truncId) @session:$fullId",
        )!!
        assertEquals("W5 is checking.", truncUrl.text)

        // Tail-corrupted local- hash sharing the first 8 hex chars after local-.
        val tailCorrupted = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/$fullId) @session:$corruptedTail",
        )!!
        assertEquals("W5 is checking.", tailCorrupted.text)

        // Newline and blank line between work link and @session: ref.
        val nextLine = BotWorkLinks.split(
            "W5 is checking.\n\n[Open W5](conduit://session/$fullId)\n@session:$fullId",
        )!!
        assertEquals("W5 is checking.", nextLine.text)

        val blankLine = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/$fullId)\n\n@session:$truncId",
        )!!
        assertEquals("W5 is checking.", blankLine.text)

        // Closing paren around link before @session: ref.
        val parenWrapped = BotWorkLinks.split(
            "W5 is checking ([Open W5](conduit://session/$fullId)) @session:$fullId.",
        )!!
        assertEquals("W5 is checking.", parenWrapped.text)

        // Percent-encoded URL id matches unencoded @session: id.
        val encoded = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/agent%3Amain%3Alocal%3Adm%3Alocal-abc) @session:agent:main:local:dm:local-abc",
        )!!
        assertEquals("W5 is checking.", encoded.text)

        // Detached standalone @session: line for an extracted work link is stripped cleanly.
        val detached = BotWorkLinks.split(
            "W5 is checking ([Open W5](conduit://session/$fullId)) and will report back.\n\n@session:$truncId",
        )!!
        assertEquals("W5 is checking and will report back.", detached.text)

        // Detached standalone line between two paragraphs collapses cleanly without triple newlines.
        val middleStandalone = BotWorkLinks.split(
            "Started [Open W5](conduit://session/$fullId).\n\n@session:$fullId\n\nI will report back.",
        )!!
        assertEquals("Started [W5](conduit://session/$fullId).\n\nI will report back.", middleStandalone.text)

        // Completely different URL id mended via knownRefsToSessionIds still strips matching @session:.
        val viaKnown = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/bad-short-id)\n\n@session:$truncId",
            knownRefsToSessionIds = mapOf("W5" to fullId),
        )!!
        assertEquals("W5 is checking.", viaKnown.text)

        // Unrelated timestamp-prefix or different local- sessions are NOT stripped.
        val sameSecond = BotWorkLinks.split(
            "See [Open W3](conduit://session/20261009_160855_d213a4) @session:20261009_160855_f99999",
        )!!
        assertEquals(
            "See [W3](conduit://session/20261009_160855_d213a4) @session:20261009_160855_f99999",
            sameSecond.text,
        )

        val differentLocal = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/$fullId)\n\n@session:local-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        )!!
        assertTrue(differentLocal.text.contains("@session:local-aaaa"))

        // Standalone @session: line inside a fenced code block stays untouched.
        val fencedStandalone = BotWorkLinks.split(
            "W5 is checking. [Open W5](conduit://session/$fullId)\n\n```\n@session:$fullId\n```",
        )!!
        assertTrue(fencedStandalone.text.contains("@session:$fullId"))

        // Next-line prose starting with @session: is not eaten, and paragraph breaks survive.
        val nextLineProse = BotWorkLinks.split(
            "Started [Open W5](conduit://session/$fullId)\n@session:$fullId is checking the logs.",
        )!!
        assertEquals(
            "Started [W5](conduit://session/$fullId)\n@session:$fullId is checking the logs.",
            nextLineProse.text,
        )
        val keepsParagraphBreak = BotWorkLinks.split(
            "Started [Open W5](conduit://session/$fullId)\n\n@session:$fullId\nI will report back.",
        )!!
        assertEquals("Started [W5](conduit://session/$fullId)\n\nI will report back.", keepsParagraphBreak.text)

        // CRLF standalone line between paragraphs and consecutive standalone lines collapse cleanly.
        val crlfMiddle = BotWorkLinks.split(
            "Started [Open W5](conduit://session/$fullId).\r\n\r\n@session:$fullId\r\n\r\nDone.",
        )!!
        assertEquals("Started [W5](conduit://session/$fullId).\r\n\r\nDone.", crlfMiddle.text)

        val multiStandalone = BotWorkLinks.split(
            "Check [Open W5](conduit://session/sess-old) then [Open W5](conduit://session/sess-new).\n\n@session:sess-old\n@session:sess-new",
        )!!
        assertEquals(
            "Check [W5](conduit://session/sess-old) then [W5](conduit://session/sess-new).",
            multiStandalone.text,
        )

        // Cross-dashboard and already-listed IDs do not strip another dashboard/ref's @session:.
        val crossDash = BotWorkLinks.split(
            "Compare [Open W5](conduit://session/remote-w5?profile=furina&dashboard=dash-remote) with:\n\n@session:local-w5",
            knownRefsToSessionIds = mapOf("W5" to "local-w5"),
            listDashboard = "dash-local",
        )!!
        assertTrue(crossDash.text.contains("@session:local-w5"))

        val listedOther = BotWorkLinks.split(
            "See [Open W32](conduit://session/sess-w31) @session:sess-w32",
            knownRefsToSessionIds = mapOf("W32" to "sess-w32", "W31" to "sess-w31"),
        )!!
        assertTrue(listedOther.text.contains("@session:sess-w32"))

        // Non-hash local-* slugs, suffixed IDs, and slash-suffixed tokens stay untouched.
        val nonHashLocal = BotWorkLinks.split(
            "See [Open W1](conduit://session/local-workstream-1) @session:local-workstream-2",
        )!!
        assertTrue(nonHashLocal.text.contains("@session:local-workstream-2"))

        val dateLocal = BotWorkLinks.split(
            "See [Open W1](conduit://session/local-20261009-aaa) @session:local-20261009-bbb",
        )!!
        assertTrue(dateLocal.text.contains("@session:local-20261009-bbb"))

        val slashSuffix = BotWorkLinks.split(
            "See [Open W1](conduit://session/foo) @session:prof/foo/extra",
        )!!
        assertEquals(
            "See [W1](conduit://session/foo) @session:prof/foo/extra",
            slashSuffix.text,
        )
    }

    @Test
    fun titledLinksAndCodeSpans() {
        val titled = BotWorkLinks.split(
            "The build is commissioned — [W7: Provision OmniRoute LXC on seele](conduit://session/20261107_w7?profile=zhongli) " +
                "@session:zhongli/20261107_w7. The rite as ordered.",
        )
        assertNotNull(titled)
        assertEquals(
            "The build is commissioned — [W7](conduit://session/20261107_w7?profile=zhongli). The rite as ordered.",
            titled!!.text,
        )
        assertEquals(listOf("W7"), titled.links.map { it.ref })
        assertEquals("W7: Provision OmniRoute LXC on seele", titled.links.first().label)
        assertEquals("zhongli", titled.links.first().profile)

        val dashTitled = BotWorkLinks.split("Done: [W8 — Rotate keys](conduit://session/w8)")
        assertEquals(listOf("W8"), dashTitled!!.links.map { it.ref })
        assertNull(BotWorkLinks.split("See [the notes from W7](conduit://session/w7)"))

        // Links quoted in code stay as written.
        assertNull(BotWorkLinks.split("The format is `[Open W3](conduit://session/c) @session:furina/c`."))
        assertNull(BotWorkLinks.split("Like this:\n```\n[Open W3](conduit://session/c)\n```"))
        assertNull(BotWorkLinks.split("See ``a ` [Open W3](conduit://session/c) b`` for it."))

        // A fence only opens at a line's start, and a stray backtick quotes nothing.
        val stray = BotWorkLinks.split("Use ```lang to open a fence, or a ` alone.\n\n[Open W3](conduit://session/c)")
        assertEquals(listOf("W3"), stray!!.links.map { it.ref })

        // Fences: ~~~, ```` holding ```, non-closer line, fence in quote.
        assertNull(BotWorkLinks.split("~~~\n[Open W3](conduit://session/c)\n~~~"))
        assertNull(BotWorkLinks.split("````\n```\n[Open W3](conduit://session/c)\n```\n````"))
        assertNull(BotWorkLinks.split("```\n``` not a closer\n[Open W3](conduit://session/c)\n```"))
        assertNull(BotWorkLinks.split("> ```\n> [Open W3](conduit://session/c)\n> ```"))

        // A code span in a link's own title leaves it a card.
        val codeTitled = BotWorkLinks.split("Done: [W7: fix the `nil` crash](conduit://session/w7).")
        assertEquals(listOf("W7"), codeTitled!!.links.map { it.ref })

        // A CRLF fence closes, and a quoted reference after a link in prose stays with the card.
        val crlf = BotWorkLinks.split("```\r\ncode\r\n```\r\n[Open W3](conduit://session/c)")
        assertEquals(listOf("W3"), crlf!!.links.map { it.ref })

        val quotedRef = BotWorkLinks.split("[Open W3](conduit://session/c) `@session:p/c` more")
        assertEquals("`@session:p/c` more", quotedRef!!.text)
        assertEquals(listOf("W3"), quotedRef.links.map { it.ref })

        // A code span in a titled link's label: card + Desktop's reference after it goes.
        val titledRef = BotWorkLinks.split("Done: [W7: fix the `nil` crash](conduit://session/w7) @session:p/w7.")
        assertEquals("Done: [W7](conduit://session/w7).", titledRef!!.text)
        assertEquals(listOf("W7"), titledRef.links.map { it.ref })

        // A span opening in the link's title and closing after the reference quotes the reference.
        val spanRef = BotWorkLinks.split("Done: [W7: `note](conduit://session/w7) @session:p/w7`")
        assertTrue(spanRef!!.text, spanRef.text.contains("@session:p/w7`"))
        assertEquals(listOf("W7"), spanRef.links.map { it.ref })

        // A CRLF blank line ends a paragraph, so a stray backtick before it quotes nothing after.
        val crlfSpan = BotWorkLinks.split("`note\r\n\r\n[Open W3](conduit://session/c)`")
        assertEquals(listOf("W3"), crlfSpan!!.links.map { it.ref })
    }

    @Test
    fun workLinkASentenceReadsThroughKeepsItsRef() {
        val sent = BotWorkLinks.split(
            "I sent the fix to [Open W53](conduit://session/w53?profile=furina) @session:furina/w53.",
        )!!
        assertEquals("I sent the fix to [W53](conduit://session/w53?profile=furina).", sent.text)
        assertEquals(listOf("W53"), sent.links.map { it.ref })

        assertEquals(
            "- Kai took it: [W8](conduit://session/w8) and is on it.",
            BotWorkLinks.split("- Kai took it: [W8 — Rotate keys](conduit://session/w8) and is on it.")!!.text,
        )

        // Alone on its line or in a list item, after a full stop, in its own "(…)", or ref already named: card only.
        assertEquals(
            "Handed off.\n\n-",
            BotWorkLinks.split("Handed off.\n\n- [Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "Handed off.",
            BotWorkLinks.split("Handed off. [Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "Handed off.",
            BotWorkLinks.split("Handed off ([Open W53](conduit://session/w53)).")!!.text,
        )
        assertEquals(
            "Handed off.",
            BotWorkLinks.split("Handed off ( [Open W53](conduit://session/w53) ).")!!.text,
        )
        assertEquals(
            "**Handed off.**",
            BotWorkLinks.split("**Handed off.** [Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "He said \"Done.\"",
            BotWorkLinks.split("He said \"Done.\" [Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "送りました。",
            BotWorkLinks.split("送りました。[Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "Handed off (all done.)",
            BotWorkLinks.split("Handed off (all done.) [Open W53](conduit://session/w53)")!!.text,
        )
        assertEquals(
            "Handed off.",
            BotWorkLinks.split("Handed off (\t[Open W53](conduit://session/w53)).")!!.text,
        )

        // keptLink overrides the inline URL while the card retains the link as written.
        val mended = BotWorkLinks.split("I sent the fix to [Open W32](conduit://session/trunc?profile=furina).") { link ->
            assertEquals("trunc", link.sessionId)
            BotWorkLinks.sessionUrl("20261129_w32", profile = link.profile, dashboardId = "far")
        }!!
        assertEquals(
            "I sent the fix to [W32](conduit://session/20261129_w32?profile=furina&dashboard=far).",
            mended.text,
        )
        assertEquals(listOf("trunc"), mended.links.map { it.sessionId })

        assertEquals(
            "W53 has the fix:",
            BotWorkLinks.split("W53 has the fix: [Open W53](conduit://session/w53)")!!.text,
        )
        // Two links on one line read as cards, not a sentence.
        assertEquals(
            "",
            BotWorkLinks.split("[Open W1](conduit://session/a) [Open W2](conduit://session/b)")!!.text,
        )
    }

    @Test
    fun resolveTargetMendsTruncatedIdOnlyForSameDashboard() {
        val fullW32 = "local-8e11e4767d55f0ce9692dc3ea839017b33e4848fa899f893153eceebc4ef66c1"
        val known = mapOf(
            "W32" to fullW32,
            "W31" to "20261129_w31",
        )

        val bad = BotWorkLinks.split(
            "In motion: [Open W32](conduit://session/local-8e11e4767d55f0ce9692dc3ea899f893153eceebc4ef66c1)",
        )!!.links.first()
        val fixed = BotWorkLinks.resolveTarget(bad, known, listDashboard = null)
        assertEquals(fullW32, fixed.sessionId)
        assertEquals("W32", fixed.ref)
        assertEquals("conduit://session/$fullW32", fixed.url)

        // An id the list already has opens as written even under another ref.
        val listed = BotWorkLinks.split("[Open W32](conduit://session/20261129_w31)")!!.links.first()
        assertEquals(listed, BotWorkLinks.resolveTarget(listed, known, listDashboard = null))

        // A ref the list lacks opens as written.
        val unknown = BotWorkLinks.split("[Open W99](conduit://session/nowhere)")!!.links.first()
        assertEquals(unknown, BotWorkLinks.resolveTarget(unknown, known, listDashboard = null))

        // A dashboard the link was written with stays with the mended link,
        // mended only from a list read on that dashboard.
        val vps = "8F6B2C1E-0A3D-4E5F-9A7B-1C2D3E4F5A6B"
        val elsewhere = BotWorkLinks.sessionUrl("local-8e11e4767d55f0ce", profile = "nahida", dashboardId = vps)
        val far = BotWorkLinks.split("[Open W32]($elsewhere)")!!.links.first()
        assertEquals(vps, far.dashboardId)

        val mendedFar = BotWorkLinks.resolveTarget(far, known, listDashboard = vps)
        assertEquals(fullW32, mendedFar.sessionId)
        assertEquals("nahida", mendedFar.profile)
        assertEquals(vps, mendedFar.dashboardId)
        assertEquals("conduit://session/$fullW32?profile=nahida&dashboard=$vps", mendedFar.url)

        // Case-insensitive dashboard comparison.
        val mendedCase = BotWorkLinks.resolveTarget(far, known, listDashboard = vps.lowercase())
        assertEquals(fullW32, mendedCase.sessionId)

        // Another dashboard's list, no known dashboard, or sameDashboard=false leaves it as written.
        assertEquals(far, BotWorkLinks.resolveTarget(far, known, listDashboard = "0D1E2F3A-4B5C-6D7E-8F90-A1B2C3D4E5F6"))
        assertEquals(far, BotWorkLinks.resolveTarget(far, known, listDashboard = null))
        assertEquals(far, BotWorkLinks.resolveTarget(far, known, sameDashboard = false))
    }

    @Test
    fun linkingNamedRefsSkipsCodeLinksPathsAndIdentifiers() {
        val refToUrl: (String) -> String? = { ref ->
            mapOf("W50" to "a", "W51" to "b")[ref]?.let { "conduit://session/$it?profile=furina" }
        }
        assertEquals(
            "The lookups were in **[W50](conduit://session/a?profile=furina)** and " +
                "[W51](conduit://session/b?profile=furina), not W9.",
            BotWorkLinks.linkingNamedRefs("The lookups were in **W50** and W51, not W9.", refToUrl),
        )

        val untouched = "Run `echo W50` in /tmp/W50, see [W50](conduit://session/a) or XW50 and W500."
        assertEquals(untouched, BotWorkLinks.linkingNamedRefs(untouched, refToUrl))

        val links = "See [the W50 notes](https://x.dev/a), [docs](https://x.dev/search?q=W50), " +
            "https://x.dev/?ref=W51 <https://x.dev/W50> and W50.txt."
        assertEquals(links, BotWorkLinks.linkingNamedRefs(links, refToUrl))

        assertEquals(
            "See ``W50 ` b`` and [W51](conduit://session/b?profile=furina).",
            BotWorkLinks.linkingNamedRefs("See ``W50 ` b`` and W51.", refToUrl),
        )
        assertEquals("~~~\nW50\n~~~", BotWorkLinks.linkingNamedRefs("~~~\nW50\n~~~", refToUrl))
        assertEquals(
            "A ` stray, then [W51](conduit://session/b?profile=furina).",
            BotWorkLinks.linkingNamedRefs("A ` stray, then W51.", refToUrl),
        )
        assertEquals(
            "It was [W51](conduit://session/b?profile=furina).",
            BotWorkLinks.linkingNamedRefs("It was W51.", refToUrl),
        )

        // Map overload convenience check.
        assertEquals(
            "Check [W50](conduit://session/a).",
            BotWorkLinks.linkingNamedRefs("Check W50.", mapOf("W50" to "conduit://session/a")),
        )

        assertTrue(BotWorkLinks.mayNameWork("Done in W3."))
        assertFalse(BotWorkLinks.mayNameWork("Nothing running. Weather is fine."))
    }
}
