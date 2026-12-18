package app.conduit.android.ui

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardAuth
import app.conduit.android.net.DashboardSignInDecision
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/**
 * Probe for `GET /api/status` + `GET /api/auth/providers`, behind an interface
 * so tests pass fakes. The real implementation calls [DashboardAuth].
 */
interface DashboardAuthSource {
    /** `GET /api/status`. Public on Hermes. */
    suspend fun status(baseUrl: String): JsonObject

    /** `GET /api/auth/providers`; true iff any provider supports password. */
    suspend fun needsPassword(baseUrl: String): Boolean

    /** How the dashboard signs in (password / browser / token), from discovery. */
    suspend fun discovery(baseUrl: String): DashboardSignInDecision

    /** Exchange a native browser sign-in code: `POST /auth/native/token`. */
    suspend fun exchangeCode(baseUrl: String, code: String, verifier: String): AuthMode.Bearer

    /** Whether the dashboard advertises `native_pkce` sign-in; lazy check for PasswordOrBrowser. */
    suspend fun supportsNativeOAuth(baseUrl: String): Boolean
}

/** [DashboardAuthSource] backed by OkHttp + [DashboardAuth]. */
class OkHttpDashboardAuthSource(private val http: OkHttpClient) : DashboardAuthSource {
    override suspend fun status(baseUrl: String): JsonObject = DashboardAuth(baseUrl, http).status()
    override suspend fun needsPassword(baseUrl: String): Boolean = DashboardAuth(baseUrl, http).needsPassword()
    override suspend fun discovery(baseUrl: String): DashboardSignInDecision =
        DashboardAuth(baseUrl, http).discovery()
    override suspend fun exchangeCode(baseUrl: String, code: String, verifier: String): AuthMode.Bearer =
        DashboardAuth(baseUrl, http).exchangeCode(code, verifier)
    override suspend fun supportsNativeOAuth(baseUrl: String): Boolean =
        DashboardAuth(baseUrl, http).supportsNativeOAuth()
}
