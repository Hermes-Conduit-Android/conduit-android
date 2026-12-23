package app.conduit.android.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Rich cards as Hermes' `conduit_show` tool sends them, ported from iOS
 * `Conduit/Cards/RichCard.swift` and the normalized-form rules in
 * `RichCardSchema.swift`.
 *
 * A card reaches the app two ways, both read here: the finished tool row's
 * answer carries normalized cards (`RichCard.swift:181-203`), and a resume
 * row with no answer carries the call's arguments (`:205-232`). The cards
 * are normalized again before drawing, as iOS does when it ships a schema:
 * unknown keys are dropped, invalid optional values are dropped, an invalid
 * card is dropped, and text is cleaned and cut to its schema length.
 *
 * **The one extension point for more kinds:** this slice draws map, place,
 * places, contact, status and callout, and slice B adds stats, chart,
 * weather, comparison, steps and the board kinds (table, timeline,
 * checklist, list, progress). Add a later kind by giving [CardKind] its wire
 * value, adding its data class under [RichCard], and adding its branch to
 * [parseCard]; the `when` over [CardKind] then fails to compile until the
 * branch is there. Its view joins the `when` over [RichCard] in
 * `ui/cards/CardFrame.kt`. The information kinds' parsing lives in
 * `proto/InfoCards.kt`, the board kinds' in `proto/BoardCards.kt`, the
 * diff's in `proto/DiffCards.kt`, the media kind's in `proto/MediaCards.kt`,
 * the review's in `proto/ReviewCards.kt` and the composed card's in
 * `proto/ComposedCards.kt`.
 */
object Cards {

    /** The one tool whose finished result draws cards (`RichCard.swift:175`). */
    const val ToolName = "conduit_show"

    /** The schema's `max_cards` (`card-schema.json`): a board never draws more. */
    const val MaxCards = 12

    // MARK: Arrival

    /**
     * Everything one finished `conduit_show` call showed in a chat
     * (`RichBoard.board(for:)`, `RichBoardCard.swift:250-295`), or nil when
     * the row isn't one or nothing in it can be drawn, so the row keeps its
     * ordinary tool step.
     */
    fun boardFor(tool: ToolStep): CardBoard? {
        if (tool.name.lowercase() != ToolName || !tool.done) return null
        val answer = jsonObject(tool.output)
        val markdown = answer?.string("markdown")?.let(::cleanMarkdown)?.takeIf { it.isNotBlank() }
        val answerCards = answer?.get("cards")?.let { unwrappedCards(it) }
        val argumentCards = if (answerCards !is JsonArray && (answer.ok || keptNoAnswer(tool))) {
            jsonObject(tool.input)?.get("cards")?.let { unwrappedCards(it) }
        } else {
            null
        }
        val feet = mutableMapOf<Int, CardFoot>()
        val cards = when {
            answerCards != null -> normalizeCards(answerCards, feet)
            argumentCards != null -> normalizeCards(argumentCards, feet)
            else -> emptyList()
        }
        // iOS counts what Hermes gave before normalization, so a board it
        // can't draw every card of shows its Markdown instead of part of it.
        val given = (answerCards as? JsonArray)?.size
            ?: (argumentCards as? JsonArray)?.size
            ?: 0
        if (given == 0 && cards.isEmpty()) return null
        val followUps = followUps(answer?.get("next"))
        if (cards.size < given && markdown != null) {
            return CardBoard(cards = emptyList(), tabs = false, followUps = followUps, markdown = markdown)
        }
        if (cards.isEmpty()) return null
        val tabs = answer?.string("layout") == "tabs" && cards.size > 1
        return CardBoard(cards = cards, tabs = tabs, followUps = followUps, markdown = markdown, feet = feet)
    }

    /**
     * The message whose last board's follow-ups show: the last turn's, as
     * nothing has been sent since (`RichBoard.followUpRow`, `RichBoardCard.swift:297-310`).
     */
    fun followUpRow(messages: List<ChatMessage>): String? {
        for (message in messages.asReversed()) {
            // A steer is part of the turn it steers.
            if (message.role == Role.User) if (message.displayKind == "steer") continue else return null
            val board = message.tools.asReversed().firstNotNullOfOrNull(::boardFor) ?: continue
            return message.id.takeIf { board.followUps.isNotEmpty() }
        }
        return null
    }

    /** The valid cards in `value`, normalized (`RichCardSchema.normalizeCards`, `RichCardSchema.swift:153-166`). */
    fun cards(value: JsonElement?): List<RichCard> = normalizeCards(value)

    /** The live names a finished `conduit_show` call's cards carry (`RichCard.swift:243-250`). */
    fun liveNames(tool: ToolStep): List<String> = cardsFor(tool).mapNotNull { it.live }

    /**
     * Each live name's last message in `messages` (`RichCard.swift:257-263`):
     * the earlier rows with it have been brought up to date there.
     */
    fun latestLiveRows(messages: List<ChatMessage>): Map<String, String> {
        val latest = mutableMapOf<String, String>()
        for (message in messages) {
            if (message.role != Role.Assistant) continue
            for (tool in message.tools) {
                for (name in liveNames(tool)) latest[name] = message.id
            }
        }
        return latest
    }

    /** `cards` less those a later row in the chat brought up to date (`RichCard.swift:266-268`). */
    fun current(cards: List<RichCard>, row: String, latestLiveRows: Map<String, String>): List<RichCard> =
        cards.filter { card -> card.live?.let { (latestLiveRows[it] ?: row) == row } ?: true }

    /** The cards a finished call draws, by the same choice of answer then arguments (`RichCard.swift:197-203`). */
    private fun cardsFor(tool: ToolStep): List<RichCard> {
        if (tool.name.lowercase() != ToolName || !tool.done) return emptyList()
        val answer = jsonObject(tool.output)
        val answerCards = answer?.get("cards")?.let { unwrappedCards(it) }
        if (answerCards != null) return normalizeCards(answerCards)
        val keepArguments = answer.ok || keptNoAnswer(tool)
        if (!keepArguments) return emptyList()
        return normalizeCards(jsonObject(tool.input)?.get("cards")?.let { unwrappedCards(it) })
    }

    /** Whether a finished row carries no answer (`RichCard.swift:213-215`). */
    private fun keptNoAnswer(tool: ToolStep): Boolean = tool.output.isNullOrBlank()

    /** [feet] is filled with the buttons of each card that isn't composed, by the card's id. */
    private fun normalizeCards(value: JsonElement?, feet: MutableMap<Int, CardFoot>? = null): List<RichCard> {
        val list = value as? JsonArray ?: return emptyList()
        val cards = mutableListOf<RichCard>()
        val live = mutableSetOf<String>()
        for (raw in list) {
            if (cards.size == MaxCards) break
            var card = parseCard(raw, cards.size) ?: continue
            // A live name belongs to the first card of a set that has it.
            if (card.live != null && !live.add(card.live!!)) card = card.withLive(null)
            if (feet != null && card !is ComposedCard) {
                ComposedCards.foot(raw as JsonObject, card)?.let { feet[card.id] = it }
            }
            cards += card
        }
        return cards
    }

    /**
     * One card, or nil when it isn't valid. The branch is exhaustive over
     * [CardKind], which is the extension point named on this object.
     */
    internal fun parseCard(raw: JsonElement, id: Int): RichCard? {
        val obj = raw as? JsonObject ?: return null
        val kind = obj.text("type")?.lowercase()?.let { wire -> CardKind.entries.firstOrNull { it.wire == wire } }
            ?: return null
        val title = obj.text("title", 80)
        val live = obj.text("live", 60)
        // Every type but the place kinds can name a source (`RichCardSchema.swift:395-399`).
        val source = if (kind.placeType) null else obj.obj("source")?.let(::source)
        return when (kind) {
            CardKind.Map -> mapCard(obj, id, title, live)
            CardKind.Place -> placeCard(obj, id, title, live)
            CardKind.Places -> placesCard(obj, id, title, live)
            CardKind.Contact -> contactCard(obj, id, title, live, source)
            CardKind.Status -> statusCard(obj, id, title, live, source)
            CardKind.Callout -> calloutCard(obj, id, title, live, source)
            CardKind.Stats -> statsCard(obj, id, title, live, source)
            CardKind.Chart -> chartCard(obj, id, title, live, source)
            CardKind.Weather -> weatherCard(obj, id, title, live, source)
            CardKind.Comparison -> comparisonCard(obj, id, title, live, source)
            CardKind.Steps -> stepsCard(obj, id, title, live, source)
            CardKind.Media -> mediaCard(obj, id, title, live, source)
            CardKind.Table -> tableCard(obj, id, title, live, source)
            CardKind.Timeline -> timelineCard(obj, id, title, live, source)
            CardKind.Checklist -> checklistCard(obj, id, title, live, source)
            CardKind.List -> listCard(obj, id, title, live, source)
            CardKind.Progress -> progressCard(obj, id, title, live, source)
            CardKind.Diff -> diffCard(obj, id, title, live, source)
            CardKind.Review -> reviewCard(obj, id, title, live, source)
            CardKind.Composed -> composedCard(obj, id, title, live, source)
        }
    }

    // MARK: Kinds

    private fun mapCard(obj: JsonObject, id: Int, title: String?, live: String?): MapCard? {
        val places = places(obj)
        if (places.isEmpty()) return null
        return MapCard(id = id, title = title, live = live, places = places, route = route(obj, places))
    }

    private fun placeCard(obj: JsonObject, id: Int, title: String?, live: String?): PlaceCard? {
        val place = places(obj).firstOrNull() ?: return null
        return PlaceCard(id = id, title = title, live = live, place = place)
    }

    private fun placesCard(obj: JsonObject, id: Int, title: String?, live: String?): PlacesCard? {
        val places = places(obj)
        if (places.isEmpty()) return null
        return PlacesCard(id = id, title = title, live = live, places = places)
    }

    private fun contactCard(
        obj: JsonObject,
        id: Int,
        title: String?,
        live: String?,
        source: CardSource?,
    ): ContactCard? {
        val people = (obj["people"] as? JsonArray)
            ?.take(6)
            ?.mapNotNull { raw -> (raw as? JsonObject)?.let(::person) }
            ?: return null
        if (people.isEmpty()) return null
        return ContactCard(id = id, title = title, live = live, source = source, people = people)
    }

    private fun statusCard(
        obj: JsonObject,
        id: Int,
        title: String?,
        live: String?,
        source: CardSource?,
    ): StatusCard? {
        val status = obj.obj("status") ?: return null
        val state = status.text("state", 60) ?: return null
        val phase = phase(status.text("phase"))
        val milestones = (status["milestones"] as? JsonArray)
            ?.take(8)
            ?.mapNotNull { raw ->
                val stage = raw as? JsonObject ?: return@mapNotNull null
                val label = stage.text("label", 40) ?: return@mapNotNull null
                CardStatusMilestone(label = label, done = stage.boolean("done") ?: false)
            }
            ?: emptyList()
        return StatusCard(
            id = id,
            title = title,
            live = live,
            source = source,
            status = CardStatus(
                state = state,
                phase = phase,
                progress = status.number("progress")?.takeIf { it in 0.0..1.0 },
                detail = status.text("detail", 200),
                eta = status.text("eta", 40),
                milestones = milestones,
            ),
        )
    }

    private fun calloutCard(
        obj: JsonObject,
        id: Int,
        title: String?,
        live: String?,
        source: CardSource?,
    ): CalloutCard? {
        val callout = obj.obj("callout") ?: return null
        val text = callout.text("text", 500) ?: return null
        val tone = callout.text("tone")?.lowercase()
            ?.let { wire -> CardCalloutTone.entries.firstOrNull { it.wire == wire } }
            ?: CardCalloutTone.Note
        return CalloutCard(
            id = id,
            title = title,
            live = live,
            source = source,
            callout = CardCallout(text = text, tone = tone),
        )
    }

    // MARK: Parts

    /** Up to ten places, numbered after any unusable one is left out (`RichCard.swift:100-103`). */
    private fun places(obj: JsonObject): List<CardPlace> {
        val list = obj["places"] as? JsonArray ?: return emptyList()
        val places = mutableListOf<CardPlace>()
        for (raw in list) {
            if (places.size == 10) break
            val place = (raw as? JsonObject)?.let { place(it, places.size) } ?: continue
            places += place
        }
        return places
    }

    private fun place(obj: JsonObject, index: Int): CardPlace? {
        val name = obj.text("name", 120) ?: return null
        val rating = obj.obj("rating")?.let { rating ->
            val value = rating.number("value")?.takeIf { it in 0.0..5.0 } ?: return@let null
            val source = rating.text("source", 40) ?: return@let null
            CardPlaceRating(
                value = value,
                count = rating.integer("count")?.takeIf { it in 0..100_000_000 },
                source = source,
                url = rating.webUrl("url"),
            )
        }
        return CardPlace(
            index = index,
            name = name,
            address = obj.text("address", 200),
            latitude = obj.number("lat")?.takeIf { it in -90.0..90.0 },
            longitude = obj.number("lon")?.takeIf { it in -180.0..180.0 },
            placeId = obj.text("place_id", 200),
            note = obj.text("note", 300),
            rating = rating,
            hours = obj.sourcedFact("hours", textMax = 120),
            price = obj.sourcedFact("price", textMax = 24),
            photo = photo(obj.obj("photo")),
        )
    }

    /** A photo needs an https url and a source (`RichCardSchema.swift:844-849`). */
    private fun photo(obj: JsonObject?): CardPlacePhoto? {
        obj ?: return null
        val url = obj.webUrl("url") ?: return null
        if (!url.lowercase().startsWith("https://")) return null
        val source = obj.text("source", 40) ?: return null
        return CardPlacePhoto(url = url, source = source, pageUrl = obj.webUrl("page_url"))
    }

    /**
     * A map's route, only when every place survived and it names places in
     * the list, from one to another (`RichCardSchema.swift:850-854`,
     * `RichCard.swift:109-115`).
     */
    private fun route(card: JsonObject, places: List<CardPlace>): CardRoute? {
        val raw = card["places"] as? JsonArray ?: return null
        if (raw.size != places.size) return null
        val route = card.obj("route") ?: return null
        val to = route.integer("to")?.takeIf { it in 0..9 && it in places.indices } ?: return null
        val from = route.integer("from")?.takeIf { it in 0..9 }
        if (from != null && (from !in places.indices || from == to)) return null
        return CardRoute(from = from, to = to, mode = travelMode(route.text("mode")))
    }

    /** What Hermes has on someone; a phone, email, text and photo are checked (`RichCardSchema.swift:452-463`). */
    private fun person(obj: JsonObject): CardPerson? {
        val name = obj.text("name", 80) ?: return null
        val phone = obj.text("phone", 40)?.takeIf(::isPhone)
        val email = obj.text("email", 120)?.takeIf(::isEmail)
        return CardPerson(
            name = name,
            detail = obj.text("detail", 120),
            phone = phone,
            email = email,
            url = obj.webUrl("url"),
            address = obj.text("address", 200),
            note = obj.text("note", 300),
            // A text goes to their number or email, so it needs one.
            message = if (phone == null && email == null) null else obj.text("message", 1000),
            photo = photo(obj.obj("photo")),
        )
    }

    private fun source(obj: JsonObject): CardSource? {
        val name = obj.text("name", 40) ?: return null
        return CardSource(name = name, url = obj.webUrl("url"))
    }

    private fun JsonObject.sourcedFact(key: String, textMax: Int): CardSourcedFact? {
        val fact = obj(key) ?: return null
        val text = fact.text("text", textMax) ?: return null
        val source = fact.text("source", 40) ?: return null
        return CardSourcedFact(text = text, source = source, url = fact.webUrl("url"))
    }

    private fun phase(wire: String?): CardStatusPhase =
        wire?.lowercase()?.let { value -> CardStatusPhase.entries.firstOrNull { it.wire == value } }
            ?: CardStatusPhase.Active

    private fun travelMode(wire: String?): TravelMode =
        wire?.lowercase()?.let { value -> TravelMode.entries.firstOrNull { it.wire == value } }
            ?: TravelMode.Driving

    // MARK: Opening what a model sent

    /**
     * The cards a model sent, as the flat list the schema asks for: one card
     * on its own, a `{"cards": ...}` wrapper, or a list inside another list,
     * each inside the others, and a JSON string of them included
     * (`RichCardSchema.swift:85-110`). Past eight levels they are left as
     * they are, and refused.
     */
    internal fun unwrappedCards(value: JsonElement?, depth: Int = 0): JsonElement? {
        var value = value ?: return null
        if (depth > 8) return value
        cardJson(value)?.let { text ->
            value = try {
                Json.parseToJsonElement(text)
            } catch (_: Exception) {
                return value
            }
        }
        (value as? JsonObject)?.let { obj ->
            cardsInWrapper(obj)?.let { return unwrappedCards(it, depth + 1) }
            return JsonArray(listOf(obj))
        }
        val list = value as? JsonArray ?: return value
        val out = mutableListOf<JsonElement>()
        for (item in list) {
            val opens = item is JsonArray || cardJson(item) != null ||
                (item as? JsonObject)?.let(::cardsInWrapper) != null
            if (!opens) {
                out += item
            } else {
                val opened = unwrappedCards(item, depth + 1)
                if (opened is JsonArray) out.addAll(opened) else if (opened != null) out.add(opened)
            }
        }
        return JsonArray(out)
    }

    /** What a `{"cards": ...}` around cards holds (`RichCardSchema.swift:139-143`). */
    private fun cardsInWrapper(value: JsonObject): JsonElement? {
        if (value.containsKey("type")) return null
        val inner = value["cards"] ?: return null
        return inner.takeIf { it is JsonArray || it is JsonObject || cardJson(it) != null }
    }

    /** A string that may be cards sent as JSON: a list or an object (`RichCardSchema.swift:146-151`). */
    private fun cardJson(value: JsonElement?): String? {
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val first = text.trimStart().firstOrNull() ?: return null
        return text.takeIf { first == '[' || first == '{' }
    }

    // MARK: Text and values

    // The schema's text and value cleaning lives in `CardJson.kt`, shared
    // with the information and board kinds' parsers.

    /** Follow-ups a tap may send (`RichCardSchema.swift:815-836, 599-601`). */
    private fun followUps(value: JsonElement?): List<String> {
        val list = value as? JsonArray ?: return emptyList()
        val kept = mutableListOf<String>()
        for (raw in list) {
            val given = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            var text = cleanText(given)
            if (text.isEmpty()) continue
            text = cut(text, 200)
            if (text.startsWith("/") || text.startsWith("!") || text.contains("`") ||
                followUpMention.containsMatchIn(text)
            ) {
                continue
            }
            if (kept.any { it.lowercase() == text.lowercase() }) continue
            if (kept.size == 4) break
            kept += text
        }
        return kept
    }

    private val JsonElement?.ok: Boolean
        get() = (this as? JsonObject)?.boolean("ok") == true

    private fun jsonObject(text: String?): JsonObject? {
        text ?: return null
        return try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }
}

// MARK: - A tap's message

private val followUpMention = Regex("@[\\w/.~]")

/**
 * A message a tap may send as the user's: never a command, a file reference
 * or a shell line (`RichCardSchema.swift:596-601`).
 */
internal fun isPlainMessage(text: String): Boolean =
    !(text.startsWith("/") || text.startsWith("!") || text.contains("`") || followUpMention.containsMatchIn(text))

// MARK: - The card

/** The card kinds this slice draws; a later slice adds its kind here (see [Cards]). */
enum class CardKind(val wire: String, val placeType: Boolean = false) {
    Map("map", placeType = true),
    Place("place", placeType = true),
    Places("places", placeType = true),
    Contact("contact"),
    Status("status"),
    Callout("callout"),
    Stats("stats"),
    Chart("chart"),
    Weather("weather"),
    Comparison("comparison"),
    Steps("steps"),
    Media("media"),
    Table("table"),
    Timeline("timeline"),
    Checklist("checklist"),
    List("list"),
    Progress("progress"),
    Diff("diff"),
    Review("review"),
    Composed("composed"),
}

/** A rich card as the views read it (`RichCard.swift:22-159`). */
sealed interface RichCard {
    /** Its place among the cards it came with, so a list of cards keeps stable ids. */
    val id: Int
    val title: String?

    /**
     * The name Hermes keeps this card up to date under: a later card of the
     * same name in the conversation replaces it (`RichCard.swift:62-64`).
     */
    val live: String?

    /** Where an information card is from; the place kinds have none. */
    val source: CardSource?

    /** This card with another live name, for the rules that keep only the first. */
    fun withLive(live: String?): RichCard
}

/** Map, place and places (`RichCard.swift:60-66`). */
data class MapCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    val places: List<CardPlace>,
    val route: CardRoute?,
    override val source: CardSource? = null,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

data class PlaceCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    val place: CardPlace,
    override val source: CardSource? = null,
) : RichCard {
    /** The card's places, the one it keeps, for a caller that reads a place card like the others. */
    val places: List<CardPlace> get() = listOf(place)

    override fun withLive(live: String?) = copy(live = live)
}

data class PlacesCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    val places: List<CardPlace>,
    override val source: CardSource? = null,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

/** What Hermes has on someone (`RichMediaCard.swift:47-134`). */
data class ContactCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val people: List<CardPerson>,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

/** Where something in progress stands (`RichMediaCard.swift:136-171`). */
data class StatusCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val status: CardStatus,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

/** A short tip, note or warning (`RichBoardCard.swift:224-237`). */
data class CalloutCard(
    override val id: Int,
    override val title: String?,
    override val live: String?,
    override val source: CardSource?,
    val callout: CardCallout,
) : RichCard {
    override fun withLive(live: String?) = copy(live = live)
}

/** Everything one finished `conduit_show` call showed in a chat (`RichBoardCard.swift:239-295`). */
data class CardBoard(
    val cards: List<RichCard>,
    /** One card at a time, each card's title its tab. */
    val tabs: Boolean,
    /** The follow-ups a tap sends as the user's message. */
    val followUps: List<String>,
    /** The cards' Markdown, shown when Conduit can't draw every card. */
    val markdown: String?,
    /** The buttons under the cards that aren't composed, by card id. */
    val feet: Map<Int, CardFoot> = emptyMap(),
)

// MARK: - The parts

/** Where an information card's numbers are from (`RichInfoCard.swift:16-25`). */
data class CardSource(val name: String, val url: String?)

/** A fact Hermes found, with where it's from (`RichCard.swift:277-281`). */
data class CardSourcedFact(val text: String, val source: String, val url: String?)

/** A place as Hermes described it (`RichCard.swift:283-359`). */
data class CardPlace(
    /** Counted from 0 in its card, as a route names it. */
    val index: Int,
    val name: String,
    /** The address Hermes gave, used to find the place. */
    val address: String?,
    val latitude: Double?,
    val longitude: Double?,
    val placeId: String?,
    /** Hermes' own words about it. */
    val note: String?,
    val rating: CardPlaceRating?,
    val hours: CardSourcedFact?,
    val price: CardSourcedFact?,
    val photo: CardPlacePhoto?,
)

data class CardPlaceRating(
    val value: Double,
    val count: Int?,
    val source: String,
    val url: String?,
)

data class CardPlacePhoto(val url: String, val source: String, val pageUrl: String?)

enum class TravelMode(val wire: String) {
    Driving("driving"),
    Walking("walking"),
    Transit("transit"),
    Cycling("cycling"),
}

/** A route between named places; a null [from] starts where the user is (`RichCard.swift:46-55`). */
data class CardRoute(val from: Int?, val to: Int, val mode: TravelMode)

/** A person or business, with the ways to reach them (`RichMediaCard.swift:47-134`). */
data class CardPerson(
    val name: String,
    val detail: String?,
    val phone: String?,
    val email: String?,
    val url: String?,
    val address: String?,
    val note: String?,
    /** A text Hermes wrote for the user to send them. */
    val message: String?,
    val photo: CardPlacePhoto?,
) {
    /** The number to dial: its digits, with a leading + (`RichMediaCard.swift:79-86`). */
    val dialable: String?
        get() {
            val phone = phone ?: return null
            val digits = phone.filter { it in '0'..'9' }
            if (digits.isEmpty()) return null
            // "+44 …" or "(+44) …": a + before the first digit is international.
            return if (phone.takeWhile { it !in '0'..'9' }.contains('+')) "+$digits" else digits
        }

    /** Where a text goes: their number, or without one their email (`RichMediaCard.swift:88-92`). */
    val textRecipient: String? get() = dialable ?: email
}

data class CardStatus(
    val state: String,
    val phase: CardStatusPhase,
    /** 0 to 1, when Hermes knows. */
    val progress: Double?,
    val detail: String?,
    val eta: String?,
    val milestones: List<CardStatusMilestone>,
) {
    /** What the bar shows: full once it's done (`RichMediaCard.swift:167-170`). */
    val shownProgress: Double?
        get() = progress?.let { if (phase == CardStatusPhase.Done) 1.0 else it }
}

enum class CardStatusPhase(val wire: String) {
    Waiting("waiting"),
    Active("active"),
    Done("done"),
    Problem("problem"),
}

data class CardStatusMilestone(val label: String, val done: Boolean)

/** A callout's own words and the tone it stands for (`RichBoardCard.swift:224-237`). */
data class CardCallout(val text: String, val tone: CardCalloutTone)

enum class CardCalloutTone(val wire: String) {
    Tip("tip"),
    Note("note"),
    Warning("warning"),
}
