package app.conduit.android.ui

import app.conduit.android.data.ConnectionStatus
import app.conduit.android.net.SocketState
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.theme.ConduitColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the chat header and the Chats list show about the connection, after
 * iOS `V2ConversationScreen.swift:1287-1296, 1364-1371` and
 * `Components/ChatListUpdatingPill.swift:32`.
 */
class ConnectionStatusUiTest {

    private val green get() = ConduitColors.Success
    private val orange get() = ConduitColors.Attention
    private val red get() = ConduitColors.Destructive

    private fun row(pinned: Boolean = false) = SessionSummary(
        id = "20261201_102828_12a6b6",
        title = "A chat",
        preview = "pong",
        updatedAt = 1796107639.0,
        profile = null,
        archived = false,
        pinned = pinned,
    )

    // --- the ⋯ button's dot (iOS `statusColor`) ---

    @Test
    fun `a connected gateway is a green dot`() {
        val color = connectionDotColor(ConnectionStatus(connected = true))
        assertEquals(green, color)
        assertNotEquals(orange, color)
    }

    @Test
    fun `a reconnect kept quiet is a grey dot`() {
        val color = connectionDotColor(ConnectionStatus(recovering = true, hidesBriefReconnect = true))
        assertEquals("iOS .secondary", ConduitColors.TextSecondary, color)
    }

    @Test
    fun `a reconnecting gateway is an orange dot`() {
        val color = connectionDotColor(ConnectionStatus(recovering = true))
        assertEquals(orange, color)
    }

    @Test
    fun `a gateway that is down is a red dot`() {
        assertEquals(red, connectionDotColor(ConnectionStatus()))
    }

    // --- the ⋯ button's attention badge (`chatMenuAttentionDotColor`) ---

    @Test
    fun `a connected chat hides the attention dot on the options button`() {
        assertNull(chatMenuAttentionDotColor(ConnectionStatus(connected = true)))
    }

    @Test
    fun `a quiet brief reconnect hides the attention dot on the options button`() {
        assertNull(chatMenuAttentionDotColor(ConnectionStatus(recovering = true, hidesBriefReconnect = true)))
    }

    @Test
    fun `a visible reconnect shows the orange attention dot on the options button`() {
        assertEquals(orange, chatMenuAttentionDotColor(ConnectionStatus(recovering = true)))
    }

    @Test
    fun `a disconnected chat shows the red attention dot on the options button`() {
        assertEquals(red, chatMenuAttentionDotColor(ConnectionStatus()))
    }

    // --- the menu's status word (iOS `statusWord`) ---

    @Test
    fun `the menu says Connected while the socket is open`() {
        assertEquals("Connected", connectionStatusWord(ConnectionStatus(connected = true)))
    }

    @Test
    fun `the menu says Reconnecting while a retry is coming`() {
        // Still "Reconnecting…" during the quiet return: only the dot is grey
        // then (V2ConversationScreen.swift:1287-1296).
        assertEquals("Reconnecting…", connectionStatusWord(ConnectionStatus(recovering = true)))
        assertEquals(
            "Reconnecting…",
            connectionStatusWord(ConnectionStatus(recovering = true, hidesBriefReconnect = true)),
        )
    }

    @Test
    fun `the menu says Disconnected once the retries are spent`() {
        assertEquals("Disconnected", connectionStatusWord(ConnectionStatus()))
    }

    // --- the Chats list's pill (iOS `showsChatListUpdating`) ---

    @Test
    fun `the chats list says it is updating while its rows are read again`() {
        val rows = SessionsUiState(pinned = listOf(row(pinned = true)), reading = true)
        assertTrue(showsChatListUpdating(rows, SocketState.Open))
    }

    @Test
    fun `the chats list says it is updating while the socket connects`() {
        val rows = SessionsUiState(recent = listOf(row()))
        assertTrue(showsChatListUpdating(rows, SocketState.Connecting))
    }

    @Test
    fun `a pull to refresh keeps its own spinner`() {
        val rows = SessionsUiState(recent = listOf(row()), reading = true, refreshing = true)
        assertFalse(showsChatListUpdating(rows, SocketState.Open))
    }

    @Test
    fun `a list with no rows says nothing over itself`() {
        // The empty list says "Loading…" itself.
        assertFalse(showsChatListUpdating(SessionsUiState(reading = true), SocketState.Connecting))
    }

    @Test
    fun `an idle list says nothing`() {
        val rows = SessionsUiState(recent = listOf(row()))
        assertFalse(showsChatListUpdating(rows, SocketState.Open))
        assertFalse(showsChatListUpdating(rows, SocketState.Closed))
    }
}
