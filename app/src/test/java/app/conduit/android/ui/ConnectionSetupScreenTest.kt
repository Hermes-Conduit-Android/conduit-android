package app.conduit.android.ui

import app.conduit.android.data.AppStrings
import app.conduit.android.net.SocketState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConnectionSetupScreenTest {

    @After
    fun resetStrings() {
        AppStrings.resolver = null
    }

    @Test
    fun `connectionStatusLabel returns English defaults and translates via AppStrings`() {
        assertEquals("Connected", connectionStatusLabel(SocketState.Open))
        assertEquals("Connecting…", connectionStatusLabel(SocketState.Connecting))
        assertEquals("Disconnected", connectionStatusLabel(SocketState.Closed))

        AppStrings.resolver = { key ->
            when (key) {
                "Connected" -> "已連線"
                "Connecting…" -> "連線中…"
                "Disconnected" -> "已中斷連線"
                else -> null
            }
        }

        assertEquals("已連線", connectionStatusLabel(SocketState.Open))
        assertEquals("連線中…", connectionStatusLabel(SocketState.Connecting))
        assertEquals("已中斷連線", connectionStatusLabel(SocketState.Closed))
    }

    @Test
    fun `connectionTestFailureMessage uses translated copy without leaking raw errors`() {
        val expectedKey =
            "Conduit couldn't reach your Hermes dashboard. Check this device's network connection and that the dashboard is running."
        assertEquals(expectedKey, connectionTestFailureMessage())

        AppStrings.resolver = { key ->
            if (key == expectedKey) "Conduit 無法連線到你的 Hermes 儀表板。請檢查此裝置的網路連線，並確認儀表板正在執行。" else null
        }

        assertEquals(
            "Conduit 無法連線到你的 Hermes 儀表板。請檢查此裝置的網路連線，並確認儀表板正在執行。",
            connectionTestFailureMessage(),
        )
    }

    @Test
    fun `tailscaleChecklistLines translates each step without baked-in number prefixes`() {
        val english = tailscaleChecklistLines()
        assertEquals(6, english.size)
        english.forEach { line ->
            assertFalse("Checklist key must not start with a hardcoded number prefix: $line", line.first().isDigit())
        }

        AppStrings.resolver = { key -> "ZH:$key" }
        val localized = tailscaleChecklistLines()
        assertEquals(
            listOf(
                "ZH:Tailscale is installed on the Hermes machine.",
                "ZH:Tailscale is installed on this phone.",
                "ZH:Both are signed in to the same tailnet.",
                "ZH:The Hermes dashboard is running.",
                "ZH:Hermes configures Tailscale Serve for the dashboard.",
                "ZH:Hermes tells you the address to enter into Conduit.",
            ),
            localized,
        )
    }
}
