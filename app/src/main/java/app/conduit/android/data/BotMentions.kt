package app.conduit.android.data

import app.conduit.android.proto.BotProfile

/**
 * Bot @mentions, ported from iOS `Conduit/Services/BotMentions.swift`
 * (itself from upstream Desktop's composer middleware).
 *
 * The user's text is sent UNCHANGED except for a trailing identification note
 * that tells the ACTIVE bot exactly which teammate each `@tag` refers to.
 * Nothing is delivered client-side: the agent composes and sends with its
 * `message_agent` tool. An unknown `@token`, an ambiguous handle and an e-mail
 * address all stay ordinary text (fail closed, never guess).
 */
object BotMentions {
    /** Tokens friendly names may never reduce to (reserved room handles and the primary identity). */
    val reservedTokens: Set<String> = setOf("all", "everyone", "user", "default", "hermes")

    private const val ANNOTATION_LEAD =
        "\n\n[@mentions resolved from the Bot Mode roster — the user is referring to: "

    /** The fixed end of the note [annotated] adds; [strippingAnnotation] needs all of it. */
    private const val ANNOTATION_TAIL =
        ". If they want one of these agents contacted, compose your own message and send it with your " +
            "message_agent tool (agents on other connected machines are reachable too — the Desktop relays it); " +
            "never forward the user’s text verbatim. If this session has no message_agent tool, agent " +
            "messaging is unavailable here — say so.]"

    /**
     * `(?<![A-Za-z0-9._:/-])@token(@qualifier)?`: the lookbehind is the e-mail guard.
     * A lookbehind rather than a capture keeps CJK prose and full-width punctuation from
     * blocking a mention, and keeps the token and qualifier in groups 1 and 2.
     */
    private val mentionScan = Regex(
        "(?<![A-Za-z0-9._:/-])@([a-z0-9][a-z0-9_-]*)(?:@([a-z0-9][a-z0-9_-]*))?",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )
    private val fencedCode = Regex("```[\\s\\S]*?```")
    private val inlineCode = Regex("`[^`\\n]*`")

    /** The quick shape test run before touching the roster. */
    fun textMightContainMention(text: String): Boolean = mentionScan.containsMatchIn(text)

    /**
     * Resolve every `@tag` in [text] against [roster], in tag order.
     * [activeProfileName] is the LISTENER: mentioning it is not a handoff.
     */
    fun resolve(text: String, roster: List<BotProfile>, activeProfileName: String?): List<BotProfile> {
        val prose = proseStrippingCode(text)
        val owners = HashMap<String, Owner>()
        val active = activeProfileName?.trim()

        for (bot in roster) {
            if (isActive(bot, active)) continue
            for (form in resolvableForms(bot)) claim(form, bot, owners)
        }
        // Previous profile names fill gaps only: a bot renamed after the tag was
        // typed still resolves, but a live name outranks another bot's rename
        // history. The listener's live names count as taken as well.
        val liveForms = roster.flatMap { resolvableForms(it) }.toSet()
        for (bot in roster) {
            if (isActive(bot, active)) continue
            for (previous in bot.previousNames) {
                for (form in mentionNameForms(previous)) {
                    if (form !in liveForms) claim(form, bot, owners)
                }
            }
        }

        val mentioned = ArrayList<BotProfile>()
        val seen = HashSet<String>()
        for (match in mentionScan.findAll(prose)) {
            // A `@tag@connection` qualifier has no meaning on a single-gateway roster: stays plain text.
            if (match.groups[2] != null) continue
            val token = match.groupValues[1].lowercase()
            val owner = owners[token] as? Owner.Bot ?: continue
            if (seen.add(owner.bot.name)) mentioned += owner.bot
        }
        return mentioned
    }

    /** The resolvable handle for a bot: the profile name, except `default`, which answers to `@hermes`. */
    fun handle(bot: BotProfile): String {
        val name = bot.name.trim()
        return if (name.lowercase() == "default") "hermes" else name
    }

    /** The tag the autocomplete inserts: the first friendly-name form when the bot has one, else the handle. */
    fun mentionTag(bot: BotProfile): String {
        for (friendly in friendlyNames(bot)) {
            mentionNameForms(friendly).firstOrNull()?.let { return it }
        }
        return handle(bot)
    }

    /**
     * Taggable forms of a friendly name: the slug ("Research Buddy" becomes
     * "research-buddy") and the collapsed form ("researchbuddy"). Reserved
     * tokens and anything outside the mention charset are dropped.
     */
    fun mentionNameForms(value: String?): List<String> {
        val name = value.orEmpty().trim().lowercase()
        if (name.isEmpty()) return emptyList()
        val slugChars = StringBuilder()
        var inReplacedRun = false
        for (c in name) {
            if (isTokenChar(c)) {
                slugChars.append(c)
                inReplacedRun = false
            } else if (!inReplacedRun) {
                slugChars.append('-')
                inReplacedRun = true
            }
        }
        val slug = slugChars.toString().trim('-')
        val collapsed = name.filter(::isTokenChar)
        val forms = ArrayList<String>()
        for (form in listOf(slug, collapsed)) {
            if (isValidMentionToken(form) && form !in reservedTokens && form !in forms) forms += form
        }
        return forms
    }

    /** `^[a-z0-9][a-z0-9_-]*$`, matched case-insensitively; the first character must be a letter or digit. */
    fun isValidMentionToken(value: String): Boolean {
        val lowered = value.lowercase()
        val first = lowered.firstOrNull() ?: return false
        if (first == '_' || first == '-') return false
        if (!isTokenChar(first)) return false
        return lowered.drop(1).all(::isTokenChar)
    }

    /** Friendly names a roster row carries, in upstream precedence: the Bot Mode title, then the display name. */
    fun friendlyNames(bot: BotProfile): List<String?> = listOf(bot.botTitle, bot.displayName)

    /**
     * The sent text: original plus the identification note, or the original
     * unchanged when nothing resolved. The note format mirrors upstream's
     * `mention-middleware` exactly, so agents' expectations don't fork.
     */
    fun annotated(text: String, mentions: List<BotProfile>): String {
        if (mentions.isEmpty()) return text
        val lines = mentions.joinToString("; ") { bot ->
            val title = bot.botTitle.orEmpty().trim()
            "@${handle(bot)} = agent profile \"${bot.name}\"" + if (title.isEmpty()) "" else " (\"$title\")"
        }
        return text + ANNOTATION_LEAD + lines + ANNOTATION_TAIL
    }

    /** The words the user wrote, without the note [annotated] added. Text that merely looks like a note is kept. */
    fun strippingAnnotation(text: String): String {
        if (!text.endsWith(ANNOTATION_TAIL)) return text
        val at = text.lastIndexOf(ANNOTATION_LEAD, text.length - ANNOTATION_TAIL.length)
        return if (at < 0) text else text.substring(0, at)
    }

    /** [text] with only the `@` of each tag left: a bot's name says nothing about what the message asks for. */
    fun withoutTagNames(text: String): String = mentionScan.replace(text, "@")

    /**
     * The composer middleware step: null means "send the text untouched" (no
     * roster, no plausible tag, or nothing resolved). Quoted lines are not
     * scanned: they are someone else's words. A mention in the user's own
     * lines still annotates the whole text.
     */
    fun middlewareAnnotation(text: String, roster: List<BotProfile>, activeProfileName: String?): String? {
        val ownWords = text.replace("\r\n", "\n").split("\n")
            .filterNot { it.trimStart(' ', '\t').startsWith(">") }
            .joinToString("\n")
        if (roster.isEmpty() || !textMightContainMention(ownWords)) return null
        val mentions = resolve(ownWords, roster, activeProfileName)
        if (mentions.isEmpty()) return null
        return annotated(text, mentions)
    }

    /** The bots whose handle starts with what follows the last `@` being typed, for the composer's suggestions. */
    fun suggestions(draft: String, roster: List<BotProfile>, activeProfileName: String?): List<BotProfile> {
        val at = draft.lastIndexOf('@')
        if (at < 0) return emptyList()
        if (at > 0 && blocksMentionBoundary(draft[at - 1])) return emptyList()
        val typed = draft.substring(at + 1)
        if (typed.any { it.isWhitespace() }) return emptyList()
        val query = typed.lowercase()
        val active = activeProfileName?.trim()
        return roster.filter { !it.isHiddenByMeta && !isActive(it, active) }.filter { bot ->
            query.isEmpty() || resolvableForms(bot).any { it.startsWith(query) } ||
                bot.displayLabel.lowercase().split(' ').any { it.startsWith(query) }
        }
    }

    /** [draft] with the `@typed` the cursor ends on replaced by [bot]'s tag and a space. */
    fun inserting(bot: BotProfile, into: String): String {
        val at = into.lastIndexOf('@')
        if (at < 0) return into
        return into.substring(0, at) + "@" + mentionTag(bot) + " "
    }

    // MARK: internals

    private sealed interface Owner {
        data class Bot(val bot: BotProfile) : Owner
        data object Ambiguous : Owner
    }

    fun resolvableForms(bot: BotProfile): Set<String> {
        val forms = HashSet<String>()
        forms += handle(bot).lowercase()
        forms += bot.name.trim().lowercase()
        for (friendly in friendlyNames(bot)) forms += mentionNameForms(friendly)
        return forms
    }

    private fun claim(form: String, bot: BotProfile, owners: HashMap<String, Owner>) {
        when (val existing = owners[form]) {
            null -> owners[form] = Owner.Bot(bot)
            is Owner.Bot -> if (existing.bot.name != bot.name) owners[form] = Owner.Ambiguous
            Owner.Ambiguous -> Unit
        }
    }

    /** The focused conversation's own bot never appears in the annotation. */
    private fun isActive(bot: BotProfile, active: String?): Boolean {
        if (active.isNullOrEmpty()) return false
        return bot.name.trim().equals(active, ignoreCase = true)
    }

    private fun isTokenChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

    /** ASCII word, dot, underscore, colon, slash or dash blocks a mention; CJK prose and full-width punctuation don't. */
    private fun blocksMentionBoundary(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._:/-"

    /** Upstream strips fenced blocks and inline code before scanning so a `@tag` inside them is content. */
    fun proseStrippingCode(text: String): String =
        inlineCode.replace(fencedCode.replace(text, " "), " ")
}
