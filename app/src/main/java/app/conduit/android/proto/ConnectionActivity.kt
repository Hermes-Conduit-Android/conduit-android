package app.conduit.android.proto

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class ConnectionKind(val wire: String) {
    /** An app signed in to through Nous Portal, on its own page. */
    Connector("connector"),

    /** An MCP server: set up with the keys it asks for, then maybe signed in on its own page. */
    Mcp("mcp"),
    Plugin("plugin"),
    Skill("skill"),
}

enum class ConnectionTargetState(val wire: String) {
    Pending("pending"),

    /** Hermes is working on it, or its sign-in page is ready to open. */
    Initiated("initiated"),
    Connected("connected"),
    Skipped("skipped"),
    Failed("failed"),
    Expired("expired"),
    NotConnected("not_connected"),
}

/** One key an install still needs (`required_env`). */
data class ConnectionField(
    val name: String,
    val label: String,
    val required: Boolean,
    val secret: Boolean,
    /** A plain field's starting value. Never a secret's. */
    val defaultValue: String,
)

/** One app, MCP server, plugin or skill on a connect card. */
data class ConnectionTarget(
    val name: String,
    val title: String,
    val kind: ConnectionKind,
    /** `authorize`, `connect`, `disable`, `enable`, `install`, `reconnect` or `remove`. */
    val action: String,
    val state: ConnectionTargetState,
    val detail: String?,
    val instructions: String?,
    /** The page to open; a web address only. */
    val connectUrl: String?,
    val fields: List<ConnectionField>,
    val summary: String?,
    /** What approving an MCP server runs or contacts, one line each. */
    val launch: List<String>,
    /** A catalog item's tier (`official`, `verified`, `community`) and the catalog's security scan of it. */
    val tier: String?,
    val scanStatus: String?,
    val scanSummary: String?,
    /** Signed in, but Hermes couldn't list its tools. */
    val discoveryError: String?,
    val alreadyInstalled: Boolean,
) {
    val isInstall: Boolean get() = kind == ConnectionKind.Plugin || kind == ConnectionKind.Skill

    /** Approving turns a server off or removes it, so nothing gets connected. */
    val takesAway: Boolean get() = action == "disable" || action == "remove"

    /** Nothing more for the user to do on this row. */
    val isResolved: Boolean get() = state == ConnectionTargetState.Connected || state == ConnectionTargetState.Skipped

    val opensPage: Boolean
        get() = connectUrl != null && !isInstall &&
            (state == ConnectionTargetState.Pending || state == ConnectionTargetState.Initiated)

    /** An app whose sign-in page went dead: Hermes makes a new one. */
    val needsNewPage: Boolean
        get() = kind == ConnectionKind.Connector &&
            (state == ConnectionTargetState.Failed || state == ConnectionTargetState.Expired)

    /** An install or setup the user approves or skips; a failed one can be approved again. */
    val asksApproval: Boolean
        get() = kind != ConnectionKind.Connector && when (state) {
            // A pending sign-in is Hermes still making its page.
            ConnectionTargetState.Pending -> action != "authorize"
            ConnectionTargetState.Failed, ConnectionTargetState.Expired -> true
            else -> false
        }

    /** The row waits on the user, who can also skip it and keep the others. */
    val canSkip: Boolean get() = opensPage || needsNewPage || asksApproval

    /** Hermes is on it (making the sign-in page, installing): nothing to press yet. */
    val isWorking: Boolean
        get() = !canSkip &&
            (state == ConnectionTargetState.Pending || state == ConnectionTargetState.Initiated)

    fun hasRequired(env: Map<String, String>): Boolean = fields.none { it.required && env[it.name].isNullOrBlank() }
}

/** What a connect card sends back. */
sealed interface ConnectionAnswer {
    /** Not a data class, so the typed keys in [env] never print. */
    class Approve(val name: String, val env: Map<String, String> = emptyMap()) : ConnectionAnswer
    data class Skip(val name: String) : ConnectionAnswer

    /** Hermes makes a new sign-in page for an app whose page went dead. */
    data class NewPage(val name: String) : ConnectionAnswer

    /** Hermes carries on without what isn't connected. */
    data object Continue : ConnectionAnswer

    /** Back from the sign-in page: Hermes checks the account now, not at its next look. */
    data object PageClosed : ConnectionAnswer
}

/**
 * The card Hermes waits on when the model connects or installs something (`manage_connections`,
 * `manage_catalog`), ported from iOS `ConnectionActivity`. `connection.request` opens it, and each
 * `connection.update` carries the whole operation again. Live-only: a resume's `pending_connection`
 * brings an open one back, and typed keys stay in the card's Compose state.
 */
data class ConnectionActivity(
    val opId: String,
    /** Hermes' write counter: a frame with a lower one is older. */
    val seq: Int,
    val targets: List<ConnectionTarget>,
    /** The apps Hermes suggests on a directory card (`display`), which has no targets; else null. */
    val suggested: List<String>? = null,
    val settled: Boolean = false,
    /** The [seq] the answer on its way went out at; a newer frame answers it. */
    val sentAtSeq: Int? = null,
    /** The last answer didn't reach Hermes. */
    val failed: Boolean = false,
    val profile: String = "",
) {
    /** Waiting on the user, not on an answer already sent. */
    val needsUser: Boolean get() = !settled && sentAtSeq == null

    val title: String
        get() = when {
            suggested != null -> tr("Apps Hermes can use for you")
            targets.any { it.action == "remove" } -> tr("Remove from Hermes")
            targets.any { it.action == "disable" } -> tr("Turn off for Hermes")
            targets.isNotEmpty() && targets.all { it.isInstall } -> tr("Install for Hermes")
            else -> tr("Connect for Hermes")
        }

    /** This frame over the card already shown, or null when it's older or changes nothing. */
    fun over(shown: ConnectionActivity): ConnectionActivity? {
        // No frame reopens a settled card.
        if (seq < shown.seq || (shown.settled && !settled)) return null
        if (seq == shown.seq && settled == shown.settled && targets == shown.targets) return null
        return copy(
            profile = shown.profile,
            suggested = suggested ?: shown.suggested.takeIf { targets.isEmpty() },
            // A later frame may leave out a sign-in page that is still good.
            targets = targets.map { target ->
                if (target.state != ConnectionTargetState.Initiated || target.connectUrl != null) return@map target
                target.copy(connectUrl = shown.targets.firstOrNull { it.name == target.name && it.state == target.state }?.connectUrl)
            },
            sentAtSeq = shown.sentAtSeq?.takeIf { !settled && seq <= it },
        )
    }

    companion object {
        /** Reads a `connection.request` / `connection.update` payload or a resume's `pending_connection`. */
        fun from(payload: JsonObject): ConnectionActivity? {
            // The Apps page's own sign-ins (`account`) aren't a chat's card.
            if ((payload["owner"] as? JsonObject)?.let { text(it["type"]) == "account" } == true) return null
            return ConnectionActivity(
                opId = text(payload["op_id"]) ?: return null,
                seq = (payload["seq"] as? JsonPrimitive)?.intOrNull ?: 0,
                targets = objects(payload["targets"]).mapNotNull(::target),
                suggested = (payload["display"] as? JsonObject)?.let { texts(it["suggested"]) },
                settled = flag(payload["settled"]),
            )
        }

        /** A name for a slug: `google_calendar` reads Google Calendar. */
        fun title(slug: String): String = slug.split('_', '-').filter { it.isNotEmpty() }
            .joinToString(" ") { if (it.equals("mcp", ignoreCase = true)) "MCP" else it.replaceFirstChar(Char::uppercase) }

        private fun target(row: JsonObject): ConnectionTarget? {
            val name = text(row["name"]) ?: return null
            val scan = row["scan"] as? JsonObject
            return ConnectionTarget(
                name = name,
                title = text(row["display"]) ?: title(name),
                kind = ConnectionKind.entries.firstOrNull { it.wire == text(row["kind"]) } ?: ConnectionKind.Connector,
                action = text(row["action"]) ?: "connect",
                state = ConnectionTargetState.entries.firstOrNull { it.wire == text(row["state"]) } ?: ConnectionTargetState.Pending,
                detail = text(row["detail"]),
                instructions = text(row["instructions"]),
                connectUrl = text(row["connect_url"])?.takeIf { it.toHttpUrlOrNull() != null },
                fields = objects(row["required_env"]).mapNotNull(::field),
                summary = text(row["description"]),
                launch = (row["launch"] as? JsonObject)?.let(::launch).orEmpty(),
                tier = text(row["tier"]),
                scanStatus = text(scan?.get("status")),
                scanSummary = text(scan?.get("summary")),
                discoveryError = text(row["discovery_error"]),
                alreadyInstalled = flag(row["already_installed"]),
            )
        }

        private fun field(row: JsonObject): ConnectionField? {
            val name = text(row["name"]) ?: return null
            val secret = flag(row["secret"])
            return ConnectionField(
                name = name,
                label = text(row["prompt"]) ?: name,
                required = flag(row["required"]),
                secret = secret,
                defaultValue = if (secret) "" else text(row["default"]).orEmpty(),
            )
        }

        /** Hermes Desktop's lines for an MCP server's `launch`. */
        private fun launch(row: JsonObject): List<String> {
            val target = text(row["target"]) ?: return emptyList()
            return listOfNotNull(
                if (text(row["kind"]) == "stdio") trf("Runs: %s", target) else trf("Connects to: %s", target),
                text(row["previous_target"])?.let { trf("Previously: %s", it) },
                text(row["cwd"])?.let { trf("Working dir: %s", it) },
                texts(row["env"]).takeIf { it.isNotEmpty() }?.let { trf("Env: %s", it.joinToString(", ")) },
            )
        }

        private fun objects(el: JsonElement?): List<JsonObject> = (el as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        private fun texts(el: JsonElement?): List<String> = (el as? JsonArray).orEmpty().mapNotNull(::text)
        private fun flag(el: JsonElement?): Boolean = (el as? JsonPrimitive)?.booleanOrNull ?: false
        private fun text(el: JsonElement?): String? =
            (el as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.ifEmpty { null }
    }
}
