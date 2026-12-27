package app.conduit.android.push

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.conduit.android.ConduitApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Handles background notification actions for both Relay and Direct alerts:
 * - Approve / Reject on tool & room approvals (`POST /waiting/approval` or `POST /rooms/approvals/answer`)
 * - "Quiet for today" on Pulse notifications (`PUT /pulse`)
 *
 * Enforces dashboard binding (failing closed across dashboard switches / sign-out),
 * lockscreen + biometric AppLock checks (failing closed when keyguard is unavailable),
 * and one-shot replay deduplication.
 */
class ApprovalActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? ConduitApp ?: return
        // Dismiss immediately, as iOS withdraws the acted-on notification.
        if (intent.hasExtra(PushNotifier.EXTRA_NOTIFICATION_ID)) {
            val id = intent.getIntExtra(PushNotifier.EXTRA_NOTIFICATION_ID, 0)
            NotificationManagerCompat.from(context).cancel(id)
            app.pushNotifier.tracker.remove(id)
        }
        val pending = goAsync()
        app.appScope.launch {
            try {
                when {
                    intent.getBooleanExtra(EXTRA_PULSE_QUIET, false) -> handlePulseQuiet(app, intent)
                    intent.getBooleanExtra(EXTRA_DIRECT_APPROVAL, false) -> handleDirectApproval(app, intent)
                    else -> handleRelayApproval(app, intent)
                }
            } catch (t: Throwable) {
                Log.w("ConduitPush", "couldn't handle notification action", t)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handlePulseQuiet(app: ConduitApp, intent: Intent) {
        val dashboardId = intent.trimmedExtra(EXTRA_DASHBOARD_ID)
        if (!matchesActiveDashboard(app, dashboardId) || app.appLock.locked.value) return
        val response = postDashboardPlugin(
            app = app,
            method = "PUT",
            path = NotificationActions.pulsePath,
            profile = DirectHostPushWatcher.DEFAULT_PROFILE,
            body = buildJsonObject { put("quiet_until", "today") },
        )
        if (response == null) {
            app.pushNotifier.postPulseQuietRetry()
        }
    }

    private suspend fun handleDirectApproval(app: ConduitApp, intent: Intent) {
        val approve = intent.getBooleanExtra(EXTRA_APPROVE, false)
        val sessionId = intent.trimmedExtra(EXTRA_DIRECT_SESSION_ID)
        val profile = intent.trimmedExtra(EXTRA_DIRECT_PROFILE)
        val commandSha = intent.trimmedExtra(EXTRA_DIRECT_COMMAND_SHA)
        val roomId = intent.trimmedExtra(EXTRA_ROOM_ID)
        val roomRunId = intent.trimmedExtra(EXTRA_ROOM_RUN_ID)
        val roomRequestId = intent.trimmedExtra(EXTRA_ROOM_REQUEST_ID)
        val directWaitId = intent.trimmedExtra(EXTRA_DIRECT_WAIT_ID)
        val workRef = intent.trimmedExtra(PushNotifier.EXTRA_WORK_REF)
        val dashboardId = intent.trimmedExtra(EXTRA_DASHBOARD_ID)
        val alertId = intent.trimmedExtra(EXTRA_DIRECT_ALERT_ID)
        val tap = (sessionId ?: workRef?.let { NotificationActions.SURFACE_SESSION_ID })?.let {
            PushTap(sessionId = it, profile = profile, type = "approval.needed", workRef = workRef)
        }

        runApprovalAction(
            app = app,
            approve = approve,
            tap = tap,
            fallbackSessionId = sessionId ?: roomRunId,
            roomId = roomId,
            requestId = roomRequestId ?: directWaitId,
            dashboardId = dashboardId,
        ) {
            val isRoomApproval = roomRunId != null && roomRequestId != null
            when {
                dashboardId == null || !matchesActiveDashboard(app, dashboardId) -> ApprovalAnswerOutcome.Unavailable
                approve && isDeviceOrAppLocked(app) -> ApprovalAnswerOutcome.Unavailable
                alertId == null -> ApprovalAnswerOutcome.Unavailable
                !isRoomApproval && (sessionId == null || (approve && commandSha == null)) -> ApprovalAnswerOutcome.Unavailable
                !app.pushSeen.insert(directReplayKey(dashboardId, alertId), "direct_answered") -> ApprovalAnswerOutcome.Unavailable
                isRoomApproval -> {
                    val response = postDashboardPlugin(
                        app = app,
                        method = "POST",
                        path = NotificationActions.roomApprovalAnswerPath,
                        profile = DirectHostPushWatcher.DEFAULT_PROFILE,
                        body = buildJsonObject {
                            put("run_id", roomRunId)
                            put("request_id", roomRequestId)
                            put("choice", if (approve) "once" else "deny")
                        },
                    )
                    when {
                        response == null -> ApprovalAnswerOutcome.Failed
                        response["ok"] == JsonPrimitive(true) -> ApprovalAnswerOutcome.Answered
                        else -> ApprovalAnswerOutcome.from(response)
                    }
                }
                else -> answerOnDashboard(
                    app = app,
                    target = ApprovalAnswerTarget(
                        dashboardId = dashboardId,
                        gatewayId = null,
                        profile = profile,
                        sessionId = sessionId!!,
                        commandSha = commandSha,
                    ),
                    approve = approve,
                )
            }
        }
    }

    private suspend fun handleRelayApproval(app: ConduitApp, intent: Intent) {
        val approve = intent.getBooleanExtra(EXTRA_APPROVE, false)
        val payload = intent.getStringExtra(PushNotifier.EXTRA_PAYLOAD)?.let(::parsePayload)
        val records = app.pushStore.keyRecords()
        val knownGatewayIds = app.pushStore.knownGatewayIds
        val keysProvisioned = app.pushStore.keysProvisioned
        val tap = payload?.let {
            NotificationActions.pushTap(it, records, knownGatewayIds, keysProvisioned)
        }
        val relayRouting = payload?.let {
            when (val eval = runCatching { NotificationE2E.evaluate(it, records, knownGatewayIds, keysProvisioned) }.getOrNull()) {
                is NotificationE2E.Evaluation.Verified -> eval.routingPayload()
                is NotificationE2E.Evaluation.Legacy -> NotificationE2E.plaintextRouting(it)
                else -> null
            }
        }
        val relayRoomId = NotificationActions.roomId(relayRouting) ?: (relayRouting?.get("room") as? JsonPrimitive)?.contentOrNull.clean()
        val relayRequestId = ((relayRouting?.get("decision") as? JsonObject)?.get("request_id") as? JsonPrimitive)?.contentOrNull.clean()
        val relayDashboardId = (relayRouting?.get("dashboard_id") as? JsonPrimitive)?.contentOrNull.clean()
        var targetSessionId: String? = null
        runApprovalAction(
            app = app,
            approve = approve,
            tap = tap,
            fallbackSessionId = null,
            resolvedSessionId = { targetSessionId },
            roomId = relayRoomId,
            requestId = relayRequestId,
            dashboardId = relayDashboardId,
        ) {
            val built = if (approve && isDeviceOrAppLocked(app)) {
                null
            } else {
                payload?.let {
                    NotificationActions.approvalAnswerTarget(
                        payload = it,
                        approve = approve,
                        records = records,
                        knownGatewayIds = knownGatewayIds,
                        keysProvisioned = keysProvisioned,
                        seen = app.pushSeen,
                    )
                }
            }
            targetSessionId = built?.sessionId
            when {
                built == null -> ApprovalAnswerOutcome.Unavailable
                built.dashboardId != null && built.dashboardId != app.pushService.signedInDashboardId() ->
                    ApprovalAnswerOutcome.Unavailable
                else -> answerOnDashboard(app, built, approve)
            }
        }
    }

    private suspend fun runApprovalAction(
        app: ConduitApp,
        approve: Boolean,
        tap: PushTap?,
        fallbackSessionId: String?,
        resolvedSessionId: () -> String? = { fallbackSessionId },
        roomId: String? = null,
        requestId: String? = null,
        dashboardId: String? = null,
        execute: suspend () -> ApprovalAnswerOutcome,
    ) {
        // The answer can come back after the phone switched dashboards: it ends the wait on this one only.
        val dashboardScope = app.needsYouStore.currentDashboardId()
        val outcome = try {
            execute()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("ConduitPush", "couldn't answer an approval from its notification", t)
            ApprovalAnswerOutcome.Failed
        }
        val targetSession = resolvedSessionId() ?: fallbackSessionId
        if (outcome == ApprovalAnswerOutcome.Answered || outcome == ApprovalAnswerOutcome.NotWaiting) {
            app.pushNotifier.clearApproval(
                profile = tap?.profile,
                sessionIds = tap.sessionIds(resolvedSessionId(), fallbackSessionId),
                workRef = tap?.workRef,
                roomId = roomId,
                requestId = requestId,
            )
            app.needsYouStore.dropApproval(
                tap.sessionIds(resolvedSessionId(), fallbackSessionId),
                tap?.profile,
                dashboardId = dashboardScope,
            )
        }
        NotificationActions.notSent(outcome, approve)?.let { copy ->
            app.pushNotifier.postApprovalNotSent(copy, tap, targetSession, roomId = roomId, dashboardId = dashboardId)
        }
    }

    private suspend fun answerOnDashboard(
        app: ConduitApp,
        target: ApprovalAnswerTarget,
        approve: Boolean,
    ): ApprovalAnswerOutcome {
        val response = postDashboardPlugin(
            app = app,
            method = "POST",
            path = NotificationActions.answerPath,
            profile = target.profile ?: DirectHostPushWatcher.DEFAULT_PROFILE,
            body = target.body(approve),
        ) ?: return ApprovalAnswerOutcome.Failed
        return ApprovalAnswerOutcome.from(response)
    }

    private suspend fun postDashboardPlugin(
        app: ConduitApp,
        method: String,
        path: String,
        profile: String,
        body: JsonObject,
    ): JsonObject? = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
        try {
            app.connection.dashboardPluginRequest(
                method = method,
                path = path,
                profile = profile,
                body = body,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun parsePayload(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun Intent.trimmedExtra(key: String): String? =
        getStringExtra(key)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        /** Approve or Reject (the button's own bool). */
        const val EXTRA_APPROVE = "app.conduit.android.push.approve"
        const val EXTRA_DIRECT_APPROVAL = "app.conduit.android.push.direct_approval"
        const val EXTRA_DIRECT_SESSION_ID = "app.conduit.android.push.direct_session_id"
        const val EXTRA_DIRECT_PROFILE = "app.conduit.android.push.direct_profile"
        const val EXTRA_DIRECT_COMMAND_SHA = "app.conduit.android.push.direct_command_sha"
        const val EXTRA_DIRECT_ALERT_ID = "app.conduit.android.push.direct_alert_id"
        const val EXTRA_DIRECT_WAIT_ID = "app.conduit.android.push.direct_wait_id"
        const val EXTRA_ROOM_ID = "app.conduit.android.push.room_id"
        const val EXTRA_ROOM_RUN_ID = "app.conduit.android.push.room_run_id"
        const val EXTRA_ROOM_REQUEST_ID = "app.conduit.android.push.room_request_id"
        const val EXTRA_DASHBOARD_ID = "app.conduit.android.push.dashboard_id"
        const val EXTRA_PULSE_QUIET = "app.conduit.android.push.pulse_quiet"

        /** iOS fits the tap's background time: the host waits for Hermes too. */
        private const val ANSWER_TIMEOUT_MS = 20_000L

        /** Scopes Direct approval replay keys by dashboard so identical IDs on two dashboards never collide. */
        internal fun directReplayKey(dashboardId: String, alertId: String): String =
            "${dashboardId.trim()}:${alertId.trim()}"

        /** Fails closed if [expectedDashboardId] is missing or does not match the signed-in dashboard. */
        internal fun matchesDashboard(expectedDashboardId: String?, activeDashboardId: String?): Boolean {
            val expected = expectedDashboardId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val active = activeDashboardId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return expected == active
        }

        private fun matchesActiveDashboard(app: ConduitApp, expectedDashboardId: String?): Boolean =
            matchesDashboard(expectedDashboardId, app.pushService.signedInDashboardId())

        /** Fails closed when keyguard is unavailable, device is locked, or biometric AppLock is locked. */
        private fun isDeviceOrAppLocked(app: ConduitApp): Boolean {
            val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            return keyguard == null || keyguard.isDeviceLocked || app.appLock.locked.value
        }
    }
}
