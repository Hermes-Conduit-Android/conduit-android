package app.conduit.android.push

/**
 * The Direct Connection sweep's interval (issue #208). On screen, or with the
 * chat socket down, the sweep is the only fast path: 20 s. Off screen with the
 * socket up, [DirectWebSocketBridge] already raises approvals and questions at
 * once and triggers a sweep on every finished turn, so the timed sweep is a
 * backstop: 5 min.
 *
 * Battery saver stretches the 20 s pace three times, a metered network twice;
 * stretches don't compound and cap at 5 min (matching iOS `PollCadence.stretched`
 * and staying safely below [DirectHostPushWatcher.QUIET_TURNS_SAFE_GAP_SECONDS]).
 */
fun directPollIntervalMs(
    foreground: Boolean,
    socketConnected: Boolean,
    powerSave: Boolean,
    metered: Boolean,
): Long {
    val base = if (foreground || !socketConnected) {
        DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS
    } else {
        DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS
    }
    val stretch = when {
        powerSave -> 3L
        metered -> 2L
        else -> 1L
    }
    return (base * stretch).coerceAtMost(DirectHostPushWatcher.BACKGROUND_CONNECTED_POLL_INTERVAL_MS)
}

/**
 * Off-screen Inbox feeds pace, between the 5 min sweeps: no socket event says a feed has a new report.
 * Stretched as the sweep is, 60 s to 120 s when metered and 180 s on battery saver.
 */
fun directFeedsPollIntervalMs(powerSave: Boolean, metered: Boolean): Long =
    DirectHostPushWatcher.FEEDS_POLL_INTERVAL_MS * (if (powerSave) 3L else if (metered) 2L else 1L)

/** Off-screen rings-only pace: 20 s normally, 30 s on battery saver or metered (< 45 s unanswered timeout). */
fun directRingsPollIntervalMs(powerSave: Boolean, metered: Boolean): Long =
    if (powerSave || metered) DirectHostPushWatcher.BACKGROUND_RINGS_STRETCHED_INTERVAL_MS
    else DirectHostPushWatcher.DEFAULT_POLL_INTERVAL_MS

