package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/** An MCP server in the profile's config (iOS `ConnectorServer`, `GET /api/mcp/servers`). */
data class ConnectorServer(
    val name: String,
    /** http, stdio or unknown. */
    val transport: String,
    val url: String?,
    val command: String?,
    val args: List<String>,
    /** oauth, header, or null. */
    val auth: String?,
    val enabled: Boolean,
    /** A plugin's server: shown, never changed from here (Hermes answers 409). */
    val plugin: String?,
) {
    val isFromPlugin: Boolean get() = plugin != null
}

/** An entry of Hermes' MCP catalog (iOS `ConnectorCatalogEntry`, `GET /api/mcp/catalog`). */
data class ConnectorCatalogEntry(
    val name: String,
    val description: String,
    val transport: String,
    /** none, api_key or oauth. */
    val authType: String,
    val requiredEnv: List<EnvField>,
    val url: String?,
    val command: String?,
    val args: List<String>,
    val needsInstall: Boolean,
    val installed: Boolean,
) {
    data class EnvField(val name: String, val prompt: String, val required: Boolean)
}

/** What a test connection to a server found (iOS `ConnectorProbe`). */
data class ConnectorProbe(val ok: Boolean, val error: String?, val tools: List<Tool>) {
    data class Tool(val name: String, val description: String)
}

/** A server's state on the Connectors list, as Hermes Desktop words it (iOS `ConnectorState`). */
sealed class ConnectorState {
    object Off : ConnectorState()
    object Checking : ConnectorState()
    object Unknown : ConnectorState()
    data class On(val tools: Int) : ConnectorState()
    object NeedsSignIn : ConnectorState()
    data class Failed(val message: String) : ConnectorState()

    companion object {
        private val authShaped = Regex("401|unauthori[sz]ed|forbidden|invalid token|authentication|oauth", RegexOption.IGNORE_CASE)

        /** An auth-shaped probe error means a sign-in, not a broken server. */
        fun of(server: ConnectorServer, probe: ConnectorProbe?, probing: Boolean): ConnectorState {
            if (!server.enabled) return Off
            if (probing) return Checking
            if (probe == null) return Unknown
            if (probe.ok) return On(probe.tools.size)
            val error = probe.error.orEmpty()
            return if (authShaped.containsMatchIn(error)) NeedsSignIn else Failed(error)
        }
    }
}

data class ConnectorGroups(
    val connected: List<ConnectorServer>,
    val available: List<ConnectorCatalogEntry>,
    val off: List<ConnectorServer>,
)

object ConnectorsParse {
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonElement?.nonEmpty(): String? = str()?.takeIf { it.isNotEmpty() }
    private fun JsonElement?.flag(default: Boolean): Boolean = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: default

    /** An argument as written: a number as its digits, true/false as words. */
    fun argumentText(value: JsonElement): String = (value as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun args(value: JsonElement?): List<String> = (value as? JsonArray).orEmpty().map(::argumentText)

    fun servers(response: JsonObject): List<ConnectorServer> =
        (response["servers"] as? JsonArray).orEmpty().mapNotNull { value ->
            val row = value as? JsonObject ?: return@mapNotNull null
            val name = row["name"].str() ?: return@mapNotNull null
            ConnectorServer(
                name = name,
                transport = row["transport"].str() ?: "unknown",
                url = row["url"].nonEmpty(),
                command = row["command"].nonEmpty(),
                args = args(row["args"]),
                auth = row["auth"].nonEmpty(),
                enabled = row["enabled"].flag(true),
                plugin = if (row["source"].str() == "plugin") (row["plugin"].str() ?: "") else null,
            )
        }

    fun catalog(response: JsonObject): List<ConnectorCatalogEntry> =
        (response["entries"] as? JsonArray).orEmpty().mapNotNull { value ->
            val row = value as? JsonObject ?: return@mapNotNull null
            val name = row["name"].str() ?: return@mapNotNull null
            val env = (row["required_env"] as? JsonArray).orEmpty().mapNotNull { f ->
                val field = f as? JsonObject ?: return@mapNotNull null
                val fieldName = field["name"].str() ?: return@mapNotNull null
                ConnectorCatalogEntry.EnvField(fieldName, field["prompt"].nonEmpty() ?: fieldName, field["required"].flag(true))
            }
            ConnectorCatalogEntry(
                name = name,
                description = row["description"].str().orEmpty(),
                transport = row["transport"].str().orEmpty(),
                authType = row["auth_type"].str() ?: "none",
                requiredEnv = env,
                url = row["url"].nonEmpty(),
                command = row["command"].nonEmpty(),
                args = args(row["args"]),
                needsInstall = row["needs_install"].flag(false),
                installed = row["installed"].flag(false),
            )
        }

    fun probe(response: JsonObject): ConnectorProbe = ConnectorProbe(
        ok = response["ok"].flag(false),
        error = response["error"].nonEmpty(),
        tools = (response["tools"] as? JsonArray).orEmpty().mapNotNull { t ->
            val row = t as? JsonObject ?: return@mapNotNull null
            ConnectorProbe.Tool(row["name"].str() ?: return@mapNotNull null, row["description"].str().orEmpty())
        },
    )

    /**
     * Connected (any server that's on, broken ones first), Available (catalog
     * entries this profile hasn't installed), Turned off (iOS `ConnectorGrouping`).
     */
    fun groups(
        servers: List<ConnectorServer>,
        catalog: List<ConnectorCatalogEntry>,
        states: Map<String, ConnectorState>,
        query: String,
    ): ConnectorGroups {
        fun matches(vararg text: String) = query.isEmpty() || text.any { it.contains(query, ignoreCase = true) }
        fun rank(server: ConnectorServer): Int = when (states[server.name] ?: ConnectorState.Unknown) {
            is ConnectorState.Failed -> 0
            ConnectorState.NeedsSignIn -> 1
            ConnectorState.Unknown -> 2
            ConnectorState.Checking -> 3
            is ConnectorState.On -> 4
            ConnectorState.Off -> 5
        }
        val byName = Comparator<ConnectorServer> { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        val visible = servers.filter { matches(it.name, it.url.orEmpty(), it.command.orEmpty(), it.plugin.orEmpty()) }
        val configured = servers.map { it.name }.toSet()
        return ConnectorGroups(
            connected = visible.filter { it.enabled }.sortedWith(compareBy<ConnectorServer> { rank(it) }.then(byName)),
            available = catalog.filter { !it.installed && it.name !in configured && matches(it.name, it.description) }
                .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) },
            off = visible.filter { !it.enabled }.sortedWith(byName),
        )
    }
}

/** The Connectors routes (iOS `CapabilitiesStore`, Connectors section). */
class ConnectorsApi(private val http: DashboardHttp, private val hub: SkillHubApi) {
    private fun profileQuery(profile: String): List<Pair<String, String>> =
        if (profile == "default") emptyList() else listOf("profile" to profile)

    suspend fun servers(profile: String): List<ConnectorServer> =
        ConnectorsParse.servers(http.json("GET", "/api/mcp/servers", profileQuery(profile)))

    suspend fun catalog(profile: String): List<ConnectorCatalogEntry> =
        ConnectorsParse.catalog(http.json("GET", "/api/mcp/catalog", profileQuery(profile)))

    /** Starts the server on the host and lists its tools; one at a time, it can take a while. */
    suspend fun test(profile: String, name: String): ConnectorProbe =
        ConnectorsParse.probe(http.json("POST", "/api/mcp/servers/$name/test", profileQuery(profile), buildJsonObject { put("profile", profile) }))

    suspend fun setEnabled(profile: String, name: String, enabled: Boolean) {
        http.json("PUT", "/api/mcp/servers/$name/enabled", profileQuery(profile), buildJsonObject {
            put("enabled", enabled)
            put("profile", profile)
        })
    }

    suspend fun remove(profile: String, name: String) {
        http.json("DELETE", "/api/mcp/servers/$name", profileQuery(profile))
    }

    /** Installs a catalog server with the keys it asks for; entries Hermes builds run in the background and are waited on. */
    suspend fun install(profile: String, entry: ConnectorCatalogEntry, env: Map<String, String>) {
        val response = http.json("POST", "/api/mcp/catalog/install", profileQuery(profile), buildJsonObject {
            put("name", entry.name)
            put("env", buildJsonObject { env.forEach { (k, v) -> put(k, v) } })
            put("enable", true)
            put("profile", profile)
        })
        val background = (response["background"] as? JsonPrimitive)?.booleanOrNull == true
        val action = (response["action"] as? JsonPrimitive)?.contentOrNull
        if (background && action != null) hub.waitFor(action, tr("The install didn't finish."))
    }
}

/** An agent plugin installed for the profile (iOS `AgentPluginRow`, `GET /api/dashboard/plugins/hub`). */
data class AgentPluginRow(
    val name: String,
    val version: String?,
    val description: String,
    /** bundled, user, git, project or entrypoint. */
    val source: String,
    /** enabled, disabled or inactive. */
    val runtimeStatus: String,
    val canRemove: Boolean,
    val canUpdateGit: Boolean,
    val path: String?,
    val authRequired: Boolean,
    val authCommand: String?,
) {
    val isEnabled: Boolean get() = runtimeStatus == "enabled"

    /** The folder name the update and remove routes take. */
    val folderName: String get() = path?.split('/')?.lastOrNull { it.isNotEmpty() } ?: name

    val canUpdate: Boolean get() = canUpdateGit || canRemove

    /** Hermes Desktop's filter: bundled plugins stay out except two, and provider/platform plumbing stays out. */
    val isListed: Boolean
        get() {
            if (hiddenPrefixes.any { name.startsWith(it) }) return false
            return source != "bundled" || name in listedBundled
        }

    companion object {
        val listedBundled = setOf("disk-cleanup", "security-guidance")
        val hiddenPrefixes = listOf("dashboard_auth/", "model-providers/", "platforms/")
    }
}

/** An entry of Hermes' curated plugin catalog (iOS `PluginCatalogEntry`). */
data class PluginCatalogEntry(
    val name: String,
    val title: String?,
    val description: String,
    /** official (bundled reads as it), verified or community. */
    val tier: String,
    val capabilitySummary: String,
    val installed: Boolean,
    val updateAvailable: Boolean,
    val maintainer: String,
    val version: String,
    val repo: String,
    val tools: List<String>,
    val requiresEnv: List<String>,
) {
    val displayName: String get() = title ?: name

    val normalizedTier: String
        get() = when (tier) {
            "official", "bundled" -> "official"
            "verified" -> "verified"
            else -> "community"
        }
}

/** What an install, update or switch answered, for the page to word. */
data class PluginChange(val restartRequired: Boolean, val missingEnv: List<String> = emptyList(), val upToDate: Boolean = false)

object PluginsParse {
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonElement?.flag(default: Boolean): Boolean = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: default
    private fun strings(value: JsonElement?): List<String> =
        (value as? JsonArray).orEmpty().mapNotNull { it.str() }.filter { it.isNotEmpty() }

    fun installed(response: JsonObject): List<AgentPluginRow> =
        (response["plugins"] as? JsonArray).orEmpty().mapNotNull { value ->
            val row = value as? JsonObject ?: return@mapNotNull null
            AgentPluginRow(
                name = row["name"].str() ?: return@mapNotNull null,
                version = row["version"].str()?.takeIf { it.isNotEmpty() },
                description = row["description"].str().orEmpty(),
                source = row["source"].str().orEmpty(),
                runtimeStatus = row["runtime_status"].str() ?: "inactive",
                canRemove = row["can_remove"].flag(false),
                canUpdateGit = row["can_update_git"].flag(false),
                path = row["path"].str(),
                authRequired = row["auth_required"].flag(false),
                authCommand = row["auth_command"].str()?.takeIf { it.isNotEmpty() },
            )
        }.filter { it.isListed }.sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }

    fun catalog(response: JsonObject): List<PluginCatalogEntry> =
        (response["entries"] as? JsonArray).orEmpty().mapNotNull { value ->
            val row = value as? JsonObject ?: return@mapNotNull null
            val caps = row["capabilities"] as? JsonObject ?: JsonObject(emptyMap())
            PluginCatalogEntry(
                name = row["name"].str() ?: return@mapNotNull null,
                title = row["title"].str()?.takeIf { it.isNotEmpty() },
                description = row["description"].str().orEmpty(),
                tier = row["tier"].str() ?: "community",
                capabilitySummary = row["capability_summary"].str().orEmpty(),
                installed = row["installed"].flag(false),
                updateAvailable = row["update_available"].flag(false),
                maintainer = row["maintainer"].str().orEmpty(),
                version = row["version"].str().orEmpty(),
                repo = row["repo"].str().orEmpty(),
                tools = strings(caps["provides_tools"]),
                requiresEnv = strings(caps["requires_env"]),
            )
        }

    /** Installed rows matching a search (name, description or source). */
    fun matches(plugin: AgentPluginRow, query: String): Boolean =
        query.isEmpty() || plugin.name.contains(query, true) || plugin.description.contains(query, true)

    /** Catalog entries not installed yet that match a search, official first, then by name. */
    fun available(catalog: List<PluginCatalogEntry>, query: String): List<PluginCatalogEntry> {
        val rank = mapOf("official" to 0, "verified" to 1, "community" to 2)
        return catalog.filter {
            !it.installed && (query.isEmpty() || it.displayName.contains(query, true) || it.description.contains(query, true))
        }.sortedWith(compareBy<PluginCatalogEntry> { rank[it.normalizedTier] ?: 2 }.thenBy { it.displayName.lowercase() })
    }
}

/** The Plugins routes (iOS `CapabilitiesStore`, Plugins section). Hermes installs plugins for the host's default profile. */
class PluginsApi(private val http: DashboardHttp) {

    /** Plugins are managed for the host's default profile only. */
    fun canManage(profile: String): Boolean = profile == "default"

    private fun requireDefault(profile: String) {
        // English-only: iOS dropped this wording with per-profile plugin management, so the catalogs hold no key to translate.
        if (!canManage(profile)) throw IOException("Hermes installs plugins for the host's default profile. Switch to it to change them.")
    }

    suspend fun installed(profile: String): List<AgentPluginRow> =
        PluginsParse.installed(http.json("GET", "/api/dashboard/plugins/hub", if (profile == "default") emptyList() else listOf("profile" to profile)))

    /** The curated catalog, about 10 MB on a large host. */
    suspend fun catalog(): List<PluginCatalogEntry> =
        PluginsParse.catalog(http.json("GET", "/api/dashboard/plugins/catalog"))

    /** Turns a plugin on or off; turning one off always waits for a restart. */
    suspend fun setEnabled(profile: String, plugin: AgentPluginRow, enabled: Boolean): PluginChange {
        requireDefault(profile)
        val response = http.json("POST", "/api/dashboard/agent-plugins/${plugin.name}/${if (enabled) "enable" else "disable"}")
        return PluginChange(restartRequired = (response["restart_required"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    suspend fun update(profile: String, plugin: AgentPluginRow, acceptCapabilities: Boolean = false): PluginUpdate {
        requireDefault(profile)
        val response = http.json("POST", "/api/dashboard/agent-plugins/${plugin.folderName}/update", emptyList(), buildJsonObject {
            if (acceptCapabilities) put("accept_capabilities", true)
        })
        if ((response["consent_required"] as? JsonPrimitive)?.booleanOrNull == true) {
            val lines = (response["delta_lines"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            return PluginUpdate.NeedsConsent(lines.ifEmpty { listOfNotNull((response["error"] as? JsonPrimitive)?.contentOrNull) })
        }
        if ((response["unchanged"] as? JsonPrimitive)?.booleanOrNull == true) return PluginUpdate.UpToDate
        // A git pull reports no activation: the gateway loads the new code on its next start.
        val restart = (response["restart_required"] as? JsonPrimitive)?.booleanOrNull ?: true
        return PluginUpdate.Updated(restart)
    }

    suspend fun remove(profile: String, plugin: AgentPluginRow) {
        requireDefault(profile)
        http.json("DELETE", "/api/dashboard/agent-plugins/${plugin.folderName}")
    }

    suspend fun install(profile: String, entry: PluginCatalogEntry): PluginChange {
        requireDefault(profile)
        val response = http.json("POST", "/api/dashboard/agent-plugins/install", emptyList(), buildJsonObject {
            put("identifier", "")
            put("catalog_name", entry.name)
            put("enable", true)
        })
        val missing = (response["missing_env"] as? JsonArray).orEmpty().mapNotNull { v ->
            (v as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: ((v as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        }
        return PluginChange(
            restartRequired = (response["restart_required"] as? JsonPrimitive)?.booleanOrNull == true,
            missingEnv = missing,
        )
    }
}

sealed class PluginUpdate {
    object UpToDate : PluginUpdate()
    data class Updated(val restartRequired: Boolean) : PluginUpdate()
    data class NeedsConsent(val lines: List<String>) : PluginUpdate()
}
