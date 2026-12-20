package app.conduit.android.data

import app.conduit.android.net.RpcError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The session-authority fences a rename needs, and how an [RpcError] says
 * "send this as a `session.mutate` instead" (iOS `HermesClient.swift`:
 * `authorityMutation` :2904, `setSessionTitle` :3822, `RpcError.refusesShape`
 * :214 and `isMissingRPCMethod` :5451). Pure Kotlin/JVM, like [RpcError] itself:
 * the machine-readable `reason`, `revision` and `execution_generation` ride in
 * the error's `data` object, which Android's [RpcError] already carries.
 */
object SessionAuthority {

    /** JSON-RPC's "method not found", and the authority contract check's code. */
    private const val METHOD_NOT_FOUND = -32601
    private const val CONTRACT_CHECK = 4001
    private const val DASHBOARD_CONTRACT_CHECK = 4000

    /** A `session.mutate` refusal that carries the current fences and goes again once. */
    private val REVISION_RETRIES = setOf("revision_conflict", "stale_generation")

    /**
     * Whether a `gateway.ready` event frame (`params`, payload nested) says
     * this socket is served by the session authority: iOS reads
     * `payload.session_authority == true` (HermesClient.swift:2200); anything
     * else, a missing payload included, is the dashboard's shape.
     */
    fun isSessionAuthorityReady(frame: JsonObject): Boolean {
        val payload = frame["payload"] as? JsonObject ?: return false
        return (payload["session_authority"] as? JsonPrimitive)?.booleanOrNull == true
    }

    /**
     * An exact integer off the wire (iOS `exactIntValue`, HermesClient.swift:1530):
     * a JSON number that is a whole value in range, never a string, a fraction
     * or a boolean knocked down to a [Long].
     */
    fun exactLong(value: JsonElement?): Long? {
        val p = value as? JsonPrimitive ?: return null
        if (p.isString) return null
        p.contentOrNull?.trim()?.toLongOrNull()?.let { return it }
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite() && d == Math.floor(d)) d.toLong() else null
    }

    /** The `revision` a result object carries, when it carries one. */
    fun revisionOf(result: JsonElement?): Long? =
        exactLong((result as? JsonObject)?.get("revision"))

    /** `error.data.reason`, Hermes' machine-readable refusal word. */
    fun reason(error: RpcError): String? =
        (errorData(error)?.get("reason") as? JsonPrimitive)?.contentOrNull

    /** `error.data.revision`: the session's current revision on a refusal. */
    fun errorRevision(error: RpcError): Long? = exactLong(errorData(error)?.get("revision"))

    /** `error.data.execution_generation` on a refusal. */
    fun errorExecutionGeneration(error: RpcError): Long? =
        exactLong(errorData(error)?.get("execution_generation"))

    /**
     * The `execution_generation` a result object carries (a `session.resume` /
     * `session.create` snapshot, a `session.redirect` correction ack, a
     * `session.interrupt` handle, a `prompt.submit` admission), at the top
     * level or nested under `info`. Hermes' canonical contracts put it at the
     * top (`CanonicalSnapshot`, `canonical_sessions.py:168`;
     * `CanonicalCorrectionAck`, :329; `CanonicalSessionHandle`, :87;
     * `AdmissionStatus`, `canonical.py:42`); the nested read covers a
     * snapshot that carries it inside its `info` block. Whole numbers only,
     * as [exactLong].
     */
    fun executionGenerationOf(result: JsonElement?): Long? {
        val obj = result as? JsonObject ?: return null
        exactLong(obj["execution_generation"])?.let { return it }
        return exactLong((obj["info"] as? JsonObject)?.get("execution_generation"))
    }

    /**
     * The `execution_generation` an event frame carries: the frame's own
     * field (a canonical replay event, `CanonicalReplayEvent`,
     * `canonical_sessions.py:361`), else its `payload`'s — the two places
     * Desktop's canonical protocol reads it (`canonical-protocol.ts`:
     * `event.execution_generation ?? payload.execution_generation`).
     */
    fun eventExecutionGeneration(frame: JsonObject): Long? =
        exactLong(frame["execution_generation"])
            ?: exactLong((frame["payload"] as? JsonObject)?.get("execution_generation"))

    /**
     * Whether [error] refuses a busy-path call for a stale execution
     * generation (canonical methods fence `session.redirect` /
     * `session.interrupt` on `execution_generation`, `CanonicalControlParams`,
     * `canonical_sessions.py:312`; the fence's refusal reason is
     * `stale_generation`, `contracts/registry.py:157`). The machine reason
     * rides in `error.data.reason`; a gateway that only puts the word in its
     * message counts too.
     */
    fun isStaleGeneration(error: RpcError): Boolean =
        reason(error) == "stale_generation" ||
            error.message.contains("stale_generation", ignoreCase = true)

    /**
     * Whether [error] refuses a session-gated request because this socket no
     * longer holds a subscription for the session (`gateway/session_contract.py`
     * tags `reason == "permission_denied"` with `field == "subscription"` and
     * `detail == "resume required"`).
     */
    fun isSubscriptionRequired(error: RpcError): Boolean {
        val data = errorData(error) ?: return false
        return reason(error) == "permission_denied" &&
            (data["field"] as? JsonPrimitive)?.contentOrNull == "subscription" &&
            (data["detail"] as? JsonPrimitive)?.contentOrNull == "resume required"
    }

    /**
     * This gateway has no such method (iOS `isMissingRPCMethod`,
     * HermesClient.swift:5451): `-32601`, or the message family Hermes and
     * Desktop answer with — "unknown method: session.title" included.
     */
    fun isUnknownMethod(error: RpcError): Boolean {
        if (error.code == METHOD_NOT_FOUND) return true
        val message = error.message.lowercase()
        return message.contains("method not found") ||
            message.contains("-32601") ||
            message.contains("unknown method") ||
            message.contains("no such method")
    }

    /**
     * The authority refused a request's shape before running it (iOS
     * `RpcError.refusesShape`, HermesClient.swift:214): its contract check
     * (`4001 invalid_params`), a verb it doesn't have (`-32601`), or the
     * dashboard's contract form (`4000 invalid params`).
     */
    fun refusesShape(error: RpcError): Boolean =
        (error.code == CONTRACT_CHECK && reason(error) == "invalid_params") ||
            error.code == METHOD_NOT_FOUND ||
            (error.code == DASHBOARD_CONTRACT_CHECK &&
                error.message.lowercase().contains("invalid params"))

    /**
     * Whether a failed dashboard-shaped rename goes again as an authority
     * mutation. iOS resends only once the socket has proved to be the
     * authority and the refusal is a shape refusal (HermesClient.swift:3839);
     * an unknown method is itself that proof for `session.title` — the
     * authority has no such verb — so it falls back either way.
     */
    fun renameViaAuthority(error: RpcError, speaksAuthority: Boolean): Boolean =
        isUnknownMethod(error) || (speaksAuthority && refusesShape(error))

    /** Authority refuses `config.set model` with `use_session_mutation_model` or a shape refusal. */
    fun modelViaAuthority(error: RpcError): Boolean =
        reason(error) == "use_session_mutation_model" ||
            error.message.contains("use_session_mutation_model", ignoreCase = true) ||
            isUnknownMethod(error) || refusesShape(error)

    /**
     * A `session.mutate` refused for its fence (iOS `authorityMutation`,
     * HermesClient.swift:2929): `revision_conflict` or `stale_generation`
     * carrying a `revision` and/or an `execution_generation` to retry with.
     */
    fun isRevisionRetry(error: RpcError): Boolean =
        reason(error) in REVISION_RETRIES &&
            (errorRevision(error) != null || errorExecutionGeneration(error) != null)

    private fun errorData(error: RpcError): JsonObject? = error.data as? JsonObject
}

/**
 * The revision a `session.mutate` expects, per session id (iOS
 * `sessionRevisions`, HermesClient.swift:1333). A fence only moves forward
 * (iOS `noteAuthorityFences`, :2762): a replayed or older snapshot can't take
 * it back. Unknown sessions expect `0`, as iOS sends.
 */
class SessionRevisions {

    private val revisions = ConcurrentHashMap<String, Long>()

    /** The revision [sessionId] is fenced at; `0` when none was ever noted. */
    fun expected(sessionId: String): Long = revisions[sessionId.trim()] ?: 0L

    /** Note [revision] for [sessionId], keeping the furthest fence seen. */
    fun note(sessionId: String?, revision: Long?) {
        val id = sessionId?.trim().orEmpty()
        if (id.isEmpty() || revision == null) return
        synchronized(revisions) {
            val seen = revisions[id]
            if (seen == null || revision > seen) revisions[id] = revision
        }
    }

    /**
     * Note the `revision` [result] carries (a `session.create` /
     * `session.resume` snapshot, or a `session.mutate` answer) for every id
     * the caller knows and every id the result itself names (`session_id`,
     * `stored_session_id`): a rename may be given the live id while the
     * snapshot named only the stored one, and the fence is one per chat.
     */
    fun noteFromResult(result: JsonElement?, vararg sessionIds: String?) {
        val obj = result as? JsonObject ?: return
        val revision = SessionAuthority.revisionOf(obj) ?: return
        val ids = LinkedHashSet<String>()
        sessionIds.forEach { it?.trim()?.takeIf { id -> id.isNotEmpty() }?.let { ids += it } }
        for (key in listOf("session_id", "stored_session_id", "storedSessionId", "session_key")) {
            (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { ids += it }
        }
        ids.forEach { note(it, revision) }
    }

    /** Forget every fence (a new socket starts un-fenced, as iOS on disconnect). */
    fun clear() = revisions.clear()
}

/**
 * The `execution_generation` a busy-path call fences on, per session id
 * (Desktop's canonical protocol keeps the same map and adopts the furthest
 * generation any snapshot, event or receipt reports,
 * `canonical-protocol.ts`). The generation only moves forward within a
 * socket's life: a replayed older snapshot or event can't take it back, and
 * the one whose refusal refreshes it (`stale_generation`) names the current
 * value when it carries one. Unknown sessions know none (`null`), and the
 * caller then sends no generation at all, as a gateway that predates the
 * fence expects (#136).
 */
class SessionGenerations {

    private val generations = ConcurrentHashMap<String, Long>()

    /** The generation [sessionId] is fenced at, or null when none was ever noted. */
    fun known(sessionId: String?): Long? = generations[sessionId?.trim().orEmpty()]

    /** Note [generation] for [sessionId], keeping the furthest fence seen. */
    fun note(sessionId: String?, generation: Long?) {
        val id = sessionId?.trim().orEmpty()
        if (id.isEmpty() || generation == null || generation < 0L) return
        synchronized(generations) {
            val seen = generations[id]
            if (seen == null || generation > seen) generations[id] = generation
        }
    }

    /**
     * Note the `execution_generation` [result] carries for every id the
     * caller knows and every id the result itself names (`session_id`,
     * `stored_session_id`, `storedSessionId`, `session_key`, `resumed`), as
     * [SessionRevisions.noteFromResult]: a steer may be given the stored id
     * while the snapshot named the live one, and the fence is one per chat.
     */
    fun noteFromResult(result: JsonElement?, vararg sessionIds: String?) {
        val obj = result as? JsonObject ?: return
        val generation = SessionAuthority.executionGenerationOf(obj) ?: return
        val ids = LinkedHashSet<String>()
        sessionIds.forEach { it?.trim()?.takeIf { id -> id.isNotEmpty() }?.let { ids += it } }
        for (key in listOf("session_id", "stored_session_id", "storedSessionId", "session_key", "resumed")) {
            (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { ids += it }
        }
        ids.forEach { note(it, generation) }
    }

    /** Forget every fence (a new socket starts un-fenced, as [SessionRevisions.clear]). */
    fun clear() = generations.clear()
}
