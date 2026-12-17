package app.conduit.android.calls

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * What a `call.requested` push does when it arrives (iOS `HermesNativeCallPlan`,
 * `Conduit/Voice/HermesNativeCalls.swift`). Pure, so the rules run on the JVM.
 */
enum class CallPlan {
    /** Ring like a phone call: the full-screen incoming-call notification. */
    Ring,

    /** Too old to ring: "Missed call from Hermes" at once. */
    Missed,

    /** Already in a call, so it doesn't ring: a missed call the user can call back. */
    Busy,

    /** Ring is off: the ordinary "Hermes wants to talk" notification. */
    Notify,
    ;

    companion object {
        /** A push this much older than when the relay sent it rings no more. */
        const val LATE_AFTER_MILLIS = 90_000L

        /** How long a call rings before it counts as missed. */
        const val UNANSWERED_AFTER_MILLIS = 45_000L

        fun plan(
            sentAtMillis: Long?,
            nowMillis: Long,
            ringsLikeCall: Boolean,
            inCall: Boolean,
            holdCalls: Boolean = false,
        ): CallPlan {
            if (sentAtMillis != null && nowMillis - sentAtMillis > LATE_AFTER_MILLIS) return Missed
            if (!ringsLikeCall) return Notify
            return if (inCall || holdCalls) Busy else Ring
        }

        /**
         * The relay's `sent_at` (seconds since 1970), outside any sealed
         * envelope: `conduit.sent_at` in the push, or under `body.conduit`
         * (iOS `voipSentAt`).
         */
        fun sentAtMillis(payload: JsonObject): Long? {
            val direct = payload["conduit"] as? JsonObject
            val nested = (payload["body"] as? JsonObject)?.get("conduit") as? JsonObject
            val seconds = ((direct?.get("sent_at") ?: nested?.get("sent_at")) as? JsonPrimitive)?.doubleOrNull ?: return null
            return (seconds * 1000).toLong()
        }
    }
}
