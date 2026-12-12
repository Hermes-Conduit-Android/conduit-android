package app.conduit.android.ui

import app.conduit.android.net.SocketState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Projects [ConduitConnection.state] to a `StateFlow<Boolean>` indicating whether the socket is
 * currently [SocketState.Open]. Kept in a non-Composable file so Compose Lint's
 * `FlowOperatorInvokedInComposition` check cannot collide with `Iterable.map` in Composable files.
 */
internal fun ConduitConnection.connectedStateIn(scope: CoroutineScope): StateFlow<Boolean> =
    state
        .map { it == SocketState.Open }
        .stateIn(scope, SharingStarted.Eagerly, state.value == SocketState.Open)
