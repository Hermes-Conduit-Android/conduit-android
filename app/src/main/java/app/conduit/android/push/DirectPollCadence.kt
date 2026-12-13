package app.conduit.android.push

/**
 * The Direct Connection sweep's interval (issue #208). On screen, or with the
 * chat socket down, the sweep is the only fast path: 20 s. Off screen with the
 * socket up, [DirectWebSocketBridge] already raises approvals and questions at
 * once and triggers a sweep on every finished turn, so the timed sweep is a
 * backstop: 5 min.
 *
 * Battery saver stretches it three times, a metered network twice; the
 * stretches don't multiply. iOS `DeviceConditions.pollStretch`
 * (Conduit/Services/PowerPolicy.swift).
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
    return base * stretch
}
