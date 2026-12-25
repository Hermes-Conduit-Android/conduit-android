package app.conduit.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.conduit.android.net.AuthMode
import app.conduit.android.net.CloudflareAccessCookies
import app.conduit.android.net.LegacySessionCookies
import app.conduit.android.net.originOf
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

/**
 * Saved sign-in for one dashboard.
 *
 * @param baseUrl dashboard base URL (any accepted form; normalized on use).
 * @param mode auth mode; `null` = loopback token scraped fresh before EVERY connect.
 * @param profile selected profile name (default `"default"`).
 */
data class Credentials(
    val baseUrl: String,
    val mode: AuthMode?,
    val profile: String = "default",
    /** Biometric / device credential unlocks this saved sign-in at launch (iOS `requiresFaceID`). */
    val requireBiometric: Boolean = false,
    /** Cloudflare Access service token Client ID for this dashboard, if any (iOS `cloudflareAccess`). */
    val cfClientId: String = "",
    /** That token's secret; blank when no token is saved. Never logged. */
    val cfClientSecret: String = "",
    /**
     * The interactive Cloudflare Access session cookie(s) (`CF_Authorization=…`)
     * harvested by the edge browser sign-in (#124), bound to this dashboard's
     * origin like the service token; blank when none is saved. Never logged.
     */
    val cfCookieHeader: String = "",
)

/**
 * The dashboard a sign-out keeps (iOS `SavedDashboard`): its address, the
 * username that last signed in here and the non-secret half of a Cloudflare
 * Access token, shown prefilled on the next sign-in and forgotten only by
 * Remove Dashboard.
 */
data class RememberedDashboard(
    val baseUrl: String,
    val username: String = "",
    /** The Access Client ID kept for this address; the secret never is. */
    val cfClientId: String = "",
)

/** The username a saved password signs in with; empty for token/loopback sign-ins. */
val Credentials.username: String
    get() = (mode as? AuthMode.Password)?.user.orEmpty()

/** Persistence for [Credentials]. */
interface CredentialStore {
    fun save(c: Credentials)
    fun load(): Credentials?

    /** [c] renews the sign-in [from], by a request that outlived its connection. Only a kept dashboard's store takes it. */
    fun saveLate(from: AuthMode?, c: Credentials) = Unit

    /** [c] took over the late renewal of [from]: saved without making its dashboard the active one again. */
    fun saveTakenOver(from: AuthMode?, c: Credentials) = save(c)

    /**
     * Ends the saved sign-in (Sign Out), keeping its address and username:
     * iOS clears the password, ticket and cookies but keeps the dashboard
     * entry, so the next sign-in starts filled in.
     */
    fun clear()

    /** The address and username last used, kept through [clear]. */
    fun rememberedDashboard(): RememberedDashboard?

    /** Forgets the dashboard too (iOS Remove Dashboard): nothing is left to prefill. */
    fun forgetDashboard()

    /**
     * Fills the next sign-in screen with this dashboard (a saved dashboard
     * that needs a sign-in) or with nothing (`null`, Add Dashboard), without
     * touching any saved sign-in other than the active one's address.
     */
    fun remember(d: RememberedDashboard?)
}

/** Non-persistent in-memory store, used by tests. */
class InMemoryCredentialStore : CredentialStore {
    @Volatile private var creds: Credentials? = null
    @Volatile private var remembered: RememberedDashboard? = null

    override fun save(c: Credentials) {
        val previous = remembered?.takeIf { it.baseUrl == c.baseUrl }
        creds = c
        // The username and Access Client ID belong to the address they signed
        // in to, as the encrypted store keeps them.
        remembered = RememberedDashboard(
            c.baseUrl,
            c.username.ifBlank { previous?.username.orEmpty() },
            c.cfClientId.ifBlank { previous?.cfClientId.orEmpty() },
        )
    }

    override fun load(): Credentials? = creds

    override fun clear() { creds = null }

    override fun rememberedDashboard(): RememberedDashboard? = remembered

    override fun forgetDashboard() {
        creds = null
        remembered = null
    }

    override fun remember(d: RememberedDashboard?) {
        creds = null
        remembered = d
    }
}

/**
 * Runs [open] until it succeeds: once more before [reset], and again after it.
 *
 * A saved sign-in must survive a transient failure, so an unreadable store is
 * only wiped when opening fails twice in a row. A failure after the reset is
 * real (the Keystore is unusable) and propagates.
 */
internal fun <T> openOrReset(open: () -> T, reset: () -> Unit): T {
    repeat(2) {
        try {
            return open()
        } catch (e: Exception) {
            // Transient until the retry fails too: reset below and try again.
        }
    }
    reset()
    return open()
}

/**
 * [CredentialStore] backed by `androidx.security.crypto` EncryptedSharedPreferences.
 * Mode type, token, user, pass and the Cloudflare Access token are stored as
 * separate keys; no plaintext on disk.
 *
 * The address, profile, username and Access Client ID are the saved
 * dashboard's metadata (iOS `SavedDashboard`), not its secrets: [clear] ends
 * the sign-in but keeps them so the next one starts filled in, and only
 * [forgetDashboard] deletes them.
 */
class EncryptedCredentialStore(context: Context) : CredentialStore {

    private val prefs = openOrReset(
        open = { open(context) },
        reset = {
            // Android backup restored the prefs without its Keystore key, or
            // the keyset is corrupt: neither file can ever be read again.
            context.deleteSharedPreferences(PREFS_NAME)
            deleteMasterKey()
        },
    )

    /**
     * Opens the encrypted store and proves its values decrypt now (`all`), not
     * on the first save: EncryptedSharedPreferences.create alone does not read
     * the keyset's data.
     */
    private fun open(context: Context): SharedPreferences {
        val prefs = EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        prefs.all
        return prefs
    }

    /** Deletes the alias the wiped store was encrypted with, so no orphan key is left. */
    private fun deleteMasterKey() {
        try {
            KeyStore.getInstance(ANDROID_KEY_STORE).apply {
                load(null)
                deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        } catch (e: GeneralSecurityException) {
            // Nothing to delete; the store is already gone.
        } catch (e: IOException) {
            // Same.
        }
    }

    override fun save(c: Credentials) {
        val stored = prefs.getString(KEY_BASE_URL, null)
        val sameDashboard = stored == c.baseUrl
        val sameOrigin = originOf(stored.orEmpty())?.let { it == originOf(c.baseUrl) } == true
        prefs.edit().apply {
            putString(KEY_BASE_URL, c.baseUrl)
            putString(KEY_PROFILE, c.profile)
            putBoolean(KEY_SIGNED_IN, true)
            putBoolean(KEY_BIOMETRIC, c.requireBiometric)
            // The username belongs to the address it signed in to; another
            // dashboard starts without one.
            if (!sameDashboard) remove(KEY_USER)
            // The Access token belongs to its dashboard's address too (iOS
            // stores the origin with it): another host starts from what this
            // save carries, never the previous host's token.
            if (sameOrigin || c.cfClientId.isNotBlank() || c.cfClientSecret.isNotBlank()) {
                putString(KEY_CF_CLIENT_ID, c.cfClientId)
                putString(KEY_CF_CLIENT_SECRET, c.cfClientSecret)
            } else {
                remove(KEY_CF_CLIENT_ID)
                remove(KEY_CF_CLIENT_SECRET)
            }
            // The interactive Access cookie belongs to its origin exactly as
            // the service token does (#124): another host starts with none.
            if (sameOrigin || c.cfCookieHeader.isNotBlank()) {
                putString(KEY_CF_COOKIE, CloudflareAccessCookies.sanitize(c.cfCookieHeader))
            } else {
                remove(KEY_CF_COOKIE)
            }
            // mode type + token or user/pass as separate keys
            remove(KEY_OAUTH_ACCESS)
            remove(KEY_OAUTH_REFRESH)
            remove(KEY_OAUTH_PROVIDER)
            remove(KEY_OAUTH_USER_ID)
            when (val m = c.mode) {
                null -> {
                    remove(KEY_MODE_TYPE)
                    remove(KEY_TOKEN)
                    remove(KEY_PASS)
                    remove(KEY_SESSION_COOKIE)
                }
                is AuthMode.Token -> {
                    putString(KEY_MODE_TYPE, MODE_TOKEN)
                    putString(KEY_TOKEN, m.token)
                    remove(KEY_PASS)
                    remove(KEY_SESSION_COOKIE)
                }
                is AuthMode.Password -> {
                    putString(KEY_MODE_TYPE, MODE_PASSWORD)
                    putString(KEY_USER, m.user)
                    putString(KEY_PASS, m.pass)
                    remove(KEY_TOKEN)
                    remove(KEY_SESSION_COOKIE)
                }
                is AuthMode.Bearer -> {
                    putString(KEY_MODE_TYPE, MODE_NATIVE_OAUTH)
                    putString(KEY_OAUTH_ACCESS, m.accessToken)
                    putString(KEY_OAUTH_REFRESH, m.refreshToken)
                    putLong(KEY_OAUTH_EXPIRES_AT, m.expiresAt)
                    putString(KEY_OAUTH_PROVIDER, m.provider)
                    putString(KEY_OAUTH_USER_ID, m.userId)
                    remove(KEY_TOKEN)
                    remove(KEY_PASS)
                    remove(KEY_SESSION_COOKIE)
                }
                is AuthMode.CookieSession -> {
                    putString(KEY_MODE_TYPE, MODE_COOKIE_SESSION)
                    val cookie = LegacySessionCookies.sanitize(m.cookieHeader)
                    if (cookie.isNotEmpty()) {
                        putString(KEY_SESSION_COOKIE, cookie)
                    } else {
                        remove(KEY_SESSION_COOKIE)
                    }
                    remove(KEY_TOKEN)
                    remove(KEY_PASS)
                }
            }
            apply()
        }
    }

    override fun load(): Credentials? {
        if (!isSignedIn()) return null
        val baseUrl = prefs.getString(KEY_BASE_URL, null) ?: return null
        val profile = prefs.getString(KEY_PROFILE, null) ?: "default"
        val mode: AuthMode? = when (prefs.getString(KEY_MODE_TYPE, null)) {
            MODE_TOKEN -> AuthMode.Token(prefs.getString(KEY_TOKEN, null) ?: return null)
            MODE_PASSWORD -> AuthMode.Password(
                user = prefs.getString(KEY_USER, null) ?: return null,
                pass = prefs.getString(KEY_PASS, null) ?: return null,
            )
            MODE_NATIVE_OAUTH -> AuthMode.Bearer(
                accessToken = prefs.getString(KEY_OAUTH_ACCESS, null) ?: return null,
                refreshToken = prefs.getString(KEY_OAUTH_REFRESH, null).orEmpty(),
                expiresAt = prefs.getLong(KEY_OAUTH_EXPIRES_AT, 0L),
                provider = prefs.getString(KEY_OAUTH_PROVIDER, null).orEmpty(),
                userId = prefs.getString(KEY_OAUTH_USER_ID, null).orEmpty(),
            )
            MODE_COOKIE_SESSION -> AuthMode.CookieSession(
                cookieHeader = prefs.getString(KEY_SESSION_COOKIE, null) ?: return null,
            )
            else -> null // loopback: scrape token fresh each connect
        }
        return Credentials(
            baseUrl = baseUrl,
            mode = mode,
            profile = profile,
            requireBiometric = prefs.getBoolean(KEY_BIOMETRIC, false),
            cfClientId = prefs.getString(KEY_CF_CLIENT_ID, null).orEmpty(),
            cfClientSecret = prefs.getString(KEY_CF_CLIENT_SECRET, null).orEmpty(),
            cfCookieHeader = prefs.getString(KEY_CF_COOKIE, null).orEmpty(),
        )
    }

    /** Sign Out: delete the reusable auth, keep the dashboard's address, username and Access Client ID. */
    override fun clear() {
        prefs.edit().apply {
            remove(KEY_MODE_TYPE)
            remove(KEY_TOKEN)
            remove(KEY_PASS)
            remove(KEY_OAUTH_ACCESS)
            remove(KEY_OAUTH_REFRESH)
            remove(KEY_OAUTH_EXPIRES_AT)
            remove(KEY_OAUTH_PROVIDER)
            remove(KEY_OAUTH_USER_ID)
            remove(KEY_SESSION_COOKIE)
            // The secret goes with the sign-in; the Client ID stays like the
            // username (iOS clears the token, not its id).
            remove(KEY_CF_CLIENT_SECRET)
            // The interactive Access cookie is a session credential (#124):
            // Sign Out wipes it with the rest of the sign-in.
            remove(KEY_CF_COOKIE)
            putBoolean(KEY_SIGNED_IN, false)
            apply()
        }
    }

    override fun rememberedDashboard(): RememberedDashboard? {
        val baseUrl = prefs.getString(KEY_BASE_URL, null) ?: return null
        return RememberedDashboard(
            baseUrl,
            prefs.getString(KEY_USER, null).orEmpty(),
            prefs.getString(KEY_CF_CLIENT_ID, null).orEmpty(),
        )
    }

    override fun remember(d: RememberedDashboard?) {
        prefs.edit().apply {
            remove(KEY_MODE_TYPE)
            remove(KEY_TOKEN)
            remove(KEY_PASS)
            remove(KEY_OAUTH_ACCESS)
            remove(KEY_OAUTH_REFRESH)
            remove(KEY_OAUTH_EXPIRES_AT)
            remove(KEY_OAUTH_PROVIDER)
            remove(KEY_OAUTH_USER_ID)
            remove(KEY_SESSION_COOKIE)
            putBoolean(KEY_SIGNED_IN, false)
            if (d == null || d.baseUrl.isBlank()) {
                remove(KEY_BASE_URL)
                remove(KEY_USER)
                remove(KEY_CF_CLIENT_ID)
                remove(KEY_CF_CLIENT_SECRET)
                remove(KEY_CF_COOKIE)
            } else {
                // A token belongs to its address: another one starts without it.
                if (originOf(prefs.getString(KEY_BASE_URL, null).orEmpty()) != originOf(d.baseUrl)) {
                    remove(KEY_CF_CLIENT_ID)
                    remove(KEY_CF_CLIENT_SECRET)
                    remove(KEY_CF_COOKIE)
                    remove(KEY_SESSION_COOKIE)
                }
                putString(KEY_BASE_URL, d.baseUrl)
                putString(KEY_USER, d.username)
            }
            apply()
        }
    }

    /** Remove Dashboard: delete the address, username and Access token too. */
    override fun forgetDashboard() {
        prefs.edit().clear().apply()
    }

    /** A store written before the marker existed counts as signed in when it has an address. */
    private fun isSignedIn(): Boolean =
        if (prefs.contains(KEY_SIGNED_IN)) prefs.getBoolean(KEY_SIGNED_IN, false)
        else prefs.contains(KEY_BASE_URL)

    companion object {
        private const val PREFS_NAME = "conduit_credentials"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_PROFILE = "profile"
        private const val KEY_SIGNED_IN = "signed_in"
        private const val KEY_MODE_TYPE = "mode_type"
        private const val KEY_TOKEN = "token"
        private const val KEY_USER = "user"
        private const val KEY_PASS = "pass"
        private const val KEY_BIOMETRIC = "require_biometric"
        private const val KEY_CF_CLIENT_ID = "cf_client_id"
        private const val KEY_CF_CLIENT_SECRET = "cf_client_secret"
        private const val KEY_CF_COOKIE = "cf_cookie"
        private const val MODE_TOKEN = "token"
        private const val MODE_PASSWORD = "password"
        private const val MODE_NATIVE_OAUTH = "native_oauth"
        private const val MODE_COOKIE_SESSION = "cookie_session"
        private const val KEY_SESSION_COOKIE = "session_cookie"
        private const val KEY_OAUTH_ACCESS = "oauth_access"
        private const val KEY_OAUTH_REFRESH = "oauth_refresh"
        private const val KEY_OAUTH_EXPIRES_AT = "oauth_expires_at"
        private const val KEY_OAUTH_PROVIDER = "oauth_provider"
        private const val KEY_OAUTH_USER_ID = "oauth_user_id"
    }
}
