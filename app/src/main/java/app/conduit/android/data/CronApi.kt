package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * The dashboard's scheduled-job routes (`/api/cron/...`), ported from iOS
 * `Conduit/Services/AppState+ScheduledJobs.swift`. Every call names the
 * profile in a `profile` query (iOS `DashboardPath.withExplicitProfile`); the
 * run actions also send it in the body, as iOS does.
 */
class CronApi(
    private val http: DashboardHttp,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val outcomesTimeoutMs: Long = OUTCOMES_TIMEOUT_MS,
) {

    suspend fun jobs(profile: String): List<CronJob> =
        CronParse.jobs(http.json("GET", "$BASE/jobs", profileQuery(profile), readTimeoutMs = readTimeoutMs))

    /** A job's last 20 runs (`GET /jobs/{id}/runs?limit=20`), in this profile. */
    suspend fun runs(jobId: String, profile: String): List<CronRun> {
        val root = http.json(
            "GET", "$BASE/jobs/${pathId(jobId)}/runs", profileQuery(profile) + ("limit" to "20"),
            readTimeoutMs = readTimeoutMs,
        )
        return CronParse.runs(root).filter { run -> run.profile.isNullOrEmpty() || profilesMatch(run.profile, profile) }
    }

    /** Where Hermes keeps [profile]'s files, for [scriptDocument]. */
    suspend fun profileHome(profile: String): String =
        (http.json("GET", "/api/profiles")["profiles"] as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>()
            .firstOrNull { profilesMatch(it.string("name"), profile.ifBlank { "default" }) }
            ?.string("path")?.trimEnd('/', '\\')?.ifEmpty { null }
            ?: throw IOException(tr("Hermes didn't say where the job's output is. Refresh to try again."))

    /**
     * The document Hermes keeps of a script-only run, `<home>/cron/output/<job>/<time>.md`,
     * or null for a run without one. The run's row in [runs] holds only its
     * first 180 characters, most of them header.
     */
    suspend fun scriptDocument(run: CronRun, home: String, profile: String): String? {
        val (job, time) = SCRIPT_RUN_ID.matchEntire(run.id)?.destructured ?: return null
        return WorkspaceApi(http).readText("$home/cron/output/$job/$time.md", profile).text
    }

    private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /**
     * What a job's runs' notifications came to, newest first, from the notifier
     * plugin. Ask only when it reports `cron-push-outcomes`.
     */
    suspend fun pushOutcomes(jobId: String, profile: String): List<CronPushOutcome.Row> =
        CronPushOutcome.rows(
            http.json(
                "GET", CronPushOutcome.PATH,
                listOf("job_id" to jobId, "limit" to "100") +
                    BotWorkApi.profileQuery(profile, useConduitProfileParam = false),
                callTimeoutMs = outcomesTimeoutMs,
            ),
        )

    /** Pause, resume or run now; the job's new state when Hermes answers with it. */
    suspend fun perform(action: CronJobAction, jobId: String, profile: String): CronJob? =
        CronParse.writtenJob(
            http.json("POST", "$BASE/jobs/${pathId(jobId)}/${action.path}", profileQuery(profile), profileBody(profile)),
        ).takeIf { it?.id == jobId }

    /** Removes the job from Hermes. Chats from its past runs stay. */
    suspend fun delete(jobId: String, profile: String) {
        http.json("DELETE", "$BASE/jobs/${pathId(jobId)}", profileQuery(profile))
    }

    /** Creates a job; Hermes' reason (a schedule it can't read, a missing prompt) is the exception's message. */
    suspend fun create(body: JsonObject, profile: String): CronJob? =
        CronParse.writtenJob(http.json("POST", "$BASE/jobs", profileQuery(profile), body))

    /** Changes only the fields in [updates]; the rest of the job stays. */
    suspend fun update(jobId: String, updates: JsonObject, profile: String): CronJob? {
        if (updates.isEmpty()) return null
        val body = buildJsonObject { put("updates", updates) }
        return CronParse.writtenJob(http.json("PUT", "$BASE/jobs/${pathId(jobId)}", profileQuery(profile), body))
            .takeIf { it?.id == jobId }
    }

    /** Where a job can deliver: `local` and each connected platform. */
    suspend fun deliveryTargets(profile: String): List<CronDeliveryTarget> =
        CronParse.deliveryTargets(http.json("GET", "$BASE/delivery-targets", profileQuery(profile)))

    /** Hermes' blueprint catalog: built-ins and the profile's plugins' (`GET /blueprints`). */
    suspend fun blueprints(profile: String): List<CronBlueprint> =
        CronParse.blueprints(http.json("GET", "$BASE/blueprints", profileQuery(profile)))

    /** Fills a blueprint's blanks and creates its job (`POST /blueprints/instantiate`). */
    suspend fun instantiateBlueprint(blueprint: String, values: Map<String, String>, profile: String): CronJob? {
        val body = buildJsonObject {
            put("blueprint", blueprint)
            put("values", buildJsonObject { values.forEach { (name, value) -> put(name, value) } })
        }
        return CronParse.writtenJob(http.json("POST", "$BASE/blueprints/instantiate", profileQuery(profile), body))
    }

    /**
     * Whether this Hermes keeps change monitors and continuity: its
     * `/api/health` version is 0.21.6 or later. Unreadable counts as no
     * (iOS `supportsCronAdvancedRun`).
     */
    suspend fun supportsAdvancedRun(): Boolean {
        val answer = try {
            http.json("GET", HEALTH_PATH)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return false
        }
        val version = (answer["version"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return CronVersion.atLeast(version, CronVersion.ADVANCED_RUN_MINIMUM)
    }

    private fun profileQuery(profile: String): List<Pair<String, String>> =
        if (profile.isEmpty()) emptyList() else listOf("profile" to profile)

    private fun profileBody(profile: String): JsonObject = buildJsonObject { put("profile", profile) }

    private fun profilesMatch(a: String, b: String): Boolean = a.trim().equals(b.trim(), ignoreCase = true)

    /** Exact dot segments would navigate up a URL directory. */
    private fun pathId(id: String): String {
        if (id.isEmpty() || id == "." || id == ".." || '/' in id) {
            throw IOException("Could not build a safe Hermes request (invalid id). The operation was cancelled before any data changed.")
        }
        return id
    }

    companion object {
        const val BASE = "/api/cron"

        /** The id of a script-only run that has a document: its job, and the document's name. */
        private val SCRIPT_RUN_ID = Regex("""cron_output:([\w-]+):(\d{4}-\d\d-\d\d_\d\d-\d\d-\d\d)""")

        /** Hermes' version answer, for [supportsAdvancedRun]. */
        const val HEALTH_PATH = "/api/health"

        /** Hermes can wait 30 s on a cron lock and still answer, so allow a little longer. */
        const val READ_TIMEOUT_MS = 35_000L

        /** The outcome line is an extra, so it gives up sooner (iOS: 12 s). */
        const val OUTCOMES_TIMEOUT_MS = 12_000L
    }
}
