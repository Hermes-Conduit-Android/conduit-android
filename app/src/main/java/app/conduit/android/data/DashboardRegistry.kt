package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.CloudflareAccessCookies
import app.conduit.android.net.DashboardUrl
import app.conduit.android.net.LegacySessionCookies
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One saved dashboard (iOS `SavedDashboard`, SavedDashboardRegistry.swift):
 * its address, a name, and the sign-in kept for it. `signedIn == false` is a
 * dashboard Sign Out left in the list: address and username stay, the
 * password / token do not.
 */
@Serializable
data class SavedDashboardEntry(
    val id: String,
    val baseUrl: String,
    /** A name the person typed (Rename); blank means the address names it. */
    val name: String = "",
    val username: String = "",
    val profile: String = "default",
    val signedIn: Boolean = true,
    /** "token", "password", "native_oauth", "cookie_session" or "" (loopback: the token is read fresh on connect). */
    val modeType: String = "",
    val token: String = "",
    val password: String = "",
    /** Native browser sign-in grant (`modeType == "native_oauth"`); the access token rides in `token`. */
    val oauthRefresh: String = "",
    val oauthExpiresAt: Long = 0L,
    val oauthProvider: String = "",
    val oauthUserId: String = "",
    /** Biometric unlock guards this saved sign-in (iOS `requiresFaceID`). */
    val requireBiometric: Boolean = false,
    /** Cloudflare Access service token for this address (iOS `cloudflareAccess`); the secret stays only while signed in. */
    val cfClientId: String = "",
    val cfClientSecret: String = "",
    /** Interactive Access session cookie(s) for this address (#124); wiped on Sign Out like the secret. */
    val cfCookieHeader: String = "",
    /** Dashboard session cookies from the legacy embedded browser sign-in; wiped on Sign Out. Never logged. */
    val sessionCookieHeader: String = "",
    /** Switched on under Combine Dashboards (iOS `SavedDashboard.combined`). */
    val combined: Boolean = false,
) {
    /** The name the list shows: the typed name, else the address's host. */
    val displayName: String
        get() = name.ifBlank { hostOf(baseUrl) }

    /** The saved sign-in to connect with, or null when Sign Out cleared it. */
    fun credentials(): Credentials? {
        if (!signedIn) return null
        if (modeType == "cookie_session" && sessionCookieHeader.isBlank()) return null
        val mode: AuthMode? = when (modeType) {
            "token" -> AuthMode.Token(token)
            "password" -> AuthMode.Password(username, password)
            "native_oauth" -> AuthMode.Bearer(token, oauthRefresh, oauthExpiresAt, oauthProvider, oauthUserId)
            "cookie_session" -> AuthMode.CookieSession(sessionCookieHeader)
            else -> null
        }
        return Credentials(
            baseUrl = baseUrl,
            mode = mode,
            profile = profile,
            requireBiometric = requireBiometric,
            cfClientId = cfClientId,
            cfClientSecret = cfClientSecret,
            cfCookieHeader = cfCookieHeader,
        )
    }

    companion object {
        fun hostOf(baseUrl: String): String {
            val noScheme = baseUrl.trim().substringAfter("://")
            return noScheme.substringBefore('/').ifBlank { baseUrl }
        }
    }
}

@Serializable
data class SavedDashboardRegistryState(
    val schemaVersion: Int = 1,
    val activeId: String? = null,
    val dashboards: List<SavedDashboardEntry> = emptyList(),
)

/** Where the registry's JSON lives (an encrypted blob on the phone; a variable in tests). */
interface RegistryStorage {
    fun read(): String?
    fun write(json: String)
}

class InMemoryRegistryStorage : RegistryStorage {
    private var value: String? = null
    override fun read(): String? = value
    override fun write(json: String) { value = json }
}

/**
 * The saved dashboards (iOS multi-dashboard registry): every dashboard that
 * signed in on this phone with its own sign-in, and which one is active.
 * `activeId` is set when a sign-in is saved or a switch is chosen.
 */
class DashboardRegistry(
    private val storage: RegistryStorage,
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Called when a dashboard leaves the list, so its per-dashboard data can be forgotten. */
    @Volatile var onDashboardRemoved: ((SavedDashboardEntry) -> Unit)? = null

    /** Called before a dashboard's sign-in goes to the connection on screen, so its kept connection lets go first. */
    @Volatile var onSignInTaken: ((String) -> Unit)? = null

    /**
     * Called when a dashboard's sign-in was renewed by a connection already let go: the dashboard's id, the mode it
     * renewed and the new sign-in. Whoever connects there now must not spend the retired one.
     */
    @Volatile var onRenewedLate: ((id: String, from: AuthMode?, renewed: Credentials) -> Unit)? = null

    @Volatile private var state: SavedDashboardRegistryState = load()
    private val _dashboards = MutableStateFlow(state.dashboards)
    val dashboardsFlow: StateFlow<List<SavedDashboardEntry>> = _dashboards.asStateFlow()
    private var creationSeq = 0L
    private val createdAtSeq = mutableMapOf<String, Long>()

    /** Monotonic counter incremented each time [upsert] creates a new dashboard entry. */
    @Synchronized fun creationSequence(): Long = creationSeq

    private val _revision = MutableStateFlow(0)

    /** Moves with every change to the list, so the combined group follows it. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private fun load(): SavedDashboardRegistryState {
        val raw = storage.read() ?: return SavedDashboardRegistryState()
        return try {
            json.decodeFromString(SavedDashboardRegistryState.serializer(), raw)
        } catch (e: Exception) {
            SavedDashboardRegistryState()
        }
    }

    private fun commit(next: SavedDashboardRegistryState) {
        state = next
        _dashboards.value = next.dashboards
        storage.write(json.encodeToString(SavedDashboardRegistryState.serializer(), next))
        _revision.value += 1
    }

    @Synchronized fun dashboards(): List<SavedDashboardEntry> = state.dashboards

    @Synchronized fun activeId(): String? = state.activeId

    @Synchronized fun active(): SavedDashboardEntry? = state.dashboards.firstOrNull { it.id == state.activeId }

    @Synchronized fun entry(id: String): SavedDashboardEntry? = state.dashboards.firstOrNull { it.id == id }

    /** The entry for an address, however it is spelled (trailing slash, case of the host). */
    @Synchronized fun find(baseUrl: String): SavedDashboardEntry? {
        val key = key(baseUrl)
        return state.dashboards.firstOrNull { key(it.baseUrl) == key }
    }

    /**
     * A sign-in was saved: it belongs to the dashboard at its address (added
     * if new), keeps that dashboard's typed name, and becomes the active one.
     */
    @Synchronized fun upsert(c: Credentials) {
        val existing = find(c.baseUrl)
        val entry = entryFor(c, existing)
        if (existing == null) createdAtSeq[entry.id] = ++creationSeq
        commit(
            SavedDashboardRegistryState(
                activeId = entry.id,
                dashboards = if (existing == null) state.dashboards + entry
                else state.dashboards.map { if (it.id == existing.id) entry else it },
            ),
        )
    }

    /**
     * A kept connection's sign-in changed (a renewed token): saved for that dashboard, and the active one stays.
     * Nothing is saved, and null returned, unless the dashboard still holds [from], the sign-in that was renewed:
     * it may have signed out, moved to another address or got a newer one. Returns the sign-in as saved.
     */
    @Synchronized fun renewSignIn(id: String, from: AuthMode?, c: Credentials): Credentials? {
        val existing = entry(id) ?: return null
        val held = existing.credentials() ?: return null
        if (held.mode != from || key(held.baseUrl) != key(c.baseUrl)) return null
        val entry = entryFor(c, existing)
        if (entry != existing) commit(state.copy(dashboards = state.dashboards.map { if (it.id == id) entry else it }))
        return entry.credentials()
    }

    private fun entryFor(c: Credentials, existing: SavedDashboardEntry?): SavedDashboardEntry {
        val (type, token, user, pass) = when (val m = c.mode) {
            is AuthMode.Token -> listOf("token", m.token, "", "")
            is AuthMode.Password -> listOf("password", "", m.user, m.pass)
            is AuthMode.Bearer -> listOf("native_oauth", m.accessToken, "", "")
            is AuthMode.CookieSession -> listOf("cookie_session", "", "", "")
            null -> listOf("", "", "", "")
        }
        val oauth = c.mode as? AuthMode.Bearer
        return SavedDashboardEntry(
            id = existing?.id ?: newId(),
            baseUrl = c.baseUrl,
            name = existing?.name.orEmpty(),
            // Loopback and token sign-ins keep the username last typed here.
            username = user.ifBlank { existing?.username.orEmpty() },
            profile = c.profile,
            signedIn = true,
            modeType = type,
            token = token,
            password = pass,
            oauthRefresh = oauth?.refreshToken.orEmpty(),
            oauthExpiresAt = oauth?.expiresAt ?: 0L,
            oauthProvider = oauth?.provider.orEmpty(),
            oauthUserId = oauth?.userId.orEmpty(),
            requireBiometric = c.requireBiometric,
            cfClientId = c.cfClientId,
            cfClientSecret = c.cfClientSecret,
            cfCookieHeader = CloudflareAccessCookies.sanitize(c.cfCookieHeader),
            sessionCookieHeader = LegacySessionCookies.sanitize(
                (c.mode as? AuthMode.CookieSession)?.cookieHeader.orEmpty(),
            ),
            combined = existing?.combined == true,
        )
    }

    /** Sign Out: the active dashboard stays listed, without its password, token or Access secret. */
    @Synchronized fun signOutActive() {
        val id = state.activeId ?: return
        commit(
            state.copy(
                dashboards = state.dashboards.map {
                    if (it.id == id) it.copy(
                        signedIn = false,
                        token = "",
                        password = "",
                        oauthRefresh = "",
                        oauthExpiresAt = 0L,
                        oauthProvider = "",
                        oauthUserId = "",
                        modeType = "",
                        // The Client ID stays like the username (iOS keeps it).
                        cfClientSecret = "",
                        cfCookieHeader = "",
                        sessionCookieHeader = "",
                    ) else it
                },
            ),
        )
    }

    /** Remove Dashboard: the active dashboard leaves the list; nothing is active. */
    @Synchronized fun removeActive() {
        val id = state.activeId ?: return
        remove(id)
    }

    @Synchronized fun remove(id: String) {
        val removed = entry(id)
        createdAtSeq.remove(id)
        val left = state.dashboards.filterNot { it.id == id }
        // A group of two falls to none: the one left would otherwise join whatever is combined next (iOS #4709).
        val groupEnds = removed?.combined == true && left.count { it.combined } == 1
        commit(
            SavedDashboardRegistryState(
                activeId = if (state.activeId == id) null else state.activeId,
                dashboards = if (groupEnds) left.map { it.copy(combined = false) } else left,
            ),
        )
        removed?.let { onDashboardRemoved?.invoke(it) }
    }

    /** Names the dashboard (Rename); a blank name goes back to the address's. */
    @Synchronized fun rename(id: String, name: String) {
        commit(state.copy(dashboards = state.dashboards.map { if (it.id == id) it.copy(name = name.trim()) else it }))
    }

    /**
     * Names the dashboard at [baseUrl] when unnamed and no other saved dashboard shares [name]
     * (case/diacritic-insensitively). When [createdAfter] is provided, only names an entry
     * created strictly after that [creationSequence] checkpoint so a code cannot label a
     * dashboard that existed before the attempt (while surviving extra saves of the same
     * newly created entry, such as token or cookie rotation).
     */
    @Synchronized fun renameIfUnique(baseUrl: String, name: String, createdAfter: Long? = null) {
        val clean = name.trim().ifEmpty { return }
        val target = find(baseUrl) ?: return
        if (createdAfter != null && (createdAtSeq[target.id] ?: 0L) <= createdAfter) return
        if (target.name.isNotBlank()) return
        val folded = foldLabel(clean)
        if (state.dashboards.any { it.id != target.id && foldLabel(it.displayName) == folded }) return
        rename(target.id, clean)
    }

    /** Settings > Saved Dashboards > Combine Dashboards: switches [id] in or out of the group. */
    @Synchronized fun setCombined(id: String, on: Boolean) {
        if (entry(id)?.combined == on) return
        commit(state.copy(dashboards = state.dashboards.map { if (it.id == id) it.copy(combined = on) else it }))
    }

    /**
     * [id]'s sign-in for the connection on screen. A connection kept for it lets go first, so two
     * connections never renew the same token at once.
     */
    fun takeSignIn(id: String): Credentials? {
        onSignInTaken?.invoke(id)
        return entry(id)?.credentials()
    }

    companion object {
        internal fun key(baseUrl: String): String = try {
            DashboardUrl.normalize(baseUrl.trim()).trimEnd('/').lowercase()
        } catch (_: IllegalArgumentException) {
            baseUrl.trim().trimEnd('/').lowercase()
        }

        internal fun foldLabel(text: String): String =
            java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFD)
                .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                .lowercase(java.util.Locale.ROOT)
    }

    /** Chooses the active dashboard (a switch, set at intent as iOS does). */
    @Synchronized fun setActive(id: String?) {
        if (id != null && state.dashboards.none { it.id == id }) return
        commit(state.copy(activeId = id))
    }

    /**
     * Issue #149, installs trapped by the old Add Dashboard: it cleared the
     * active pointer (and the one active store) before the new sign-in, so a
     * relaunch found no saved sign-in and landed on a sign-in screen with no
     * way back — while this registry still kept that dashboard's sign-in.
     * When exactly one signed-in dashboard remains and none is active, make
     * it active again and hand back its sign-in; anything else (a dashboard
     * still active, an explicit Sign Out, several candidates) restores
     * nothing. The caller also checks that no dashboard is merely remembered
     * (a signed-out dashboard kept for its address), which is the state a
     * deliberate sign-out leaves behind.
     */
    @Synchronized fun restoreAbandonedAdd(): Credentials? {
        if (state.activeId != null) return null
        val signedIn = state.dashboards.filter { it.credentials() != null }
        val entry = signedIn.singleOrNull() ?: return null
        commit(state.copy(activeId = entry.id))
        return entry.credentials()
    }

    /** Whether biometric unlock guards any saved sign-in. */
    @Synchronized fun anyRequiresBiometric(): Boolean = state.dashboards.any { it.signedIn && it.requireBiometric }
}

/**
 * Keeps the registry in step with the one active sign-in: every save, Sign
 * Out and Remove Dashboard on the active store is mirrored, so no caller of
 * [CredentialStore] changes. Switching and Add Dashboard go through [registry].
 */
class RegistryCredentialStore(
    private val inner: CredentialStore,
    val registry: DashboardRegistry,
) : CredentialStore {
    override fun save(c: Credentials) {
        inner.save(c)
        registry.upsert(c)
    }

    override fun load(): Credentials? = inner.load()

    override fun clear() {
        inner.clear()
        registry.signOutActive()
    }

    override fun rememberedDashboard(): RememberedDashboard? = inner.rememberedDashboard()

    override fun forgetDashboard() {
        inner.forgetDashboard()
        registry.removeActive()
    }

    override fun remember(d: RememberedDashboard?) = inner.remember(d)
}
