package app.conduit.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [NoMagnifier::class])
class QuotableSelectionTest {
    @get:Rule val compose = createComposeRule()

    private val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
    private val quotes = mutableListOf<String>()
    private var menu: List<TextContextMenuItem> = emptyList()
    private val session = object : TextContextMenuSession {
        override fun close() = Unit
    }
    private val menuProbe = object : TextContextMenuProvider {
        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            menu = dataProvider.data().components.filterIsInstance<TextContextMenuItem>()
        }
    }

    @Before fun fillClipboard() {
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "before"))
    }

    private fun show(content: @Composable () -> Unit = { QuotableSelection({ quotes += it }) { SelectionContainer { Text("Rain today") } } }) =
        compose.setContent {
            CompositionLocalProvider(
                LocalTextContextMenuDropdownProvider provides menuProbe,
                LocalTextContextMenuToolbarProvider provides menuProbe,
                content = content,
            )
        }

    /** A mouse can ask for the menu with nothing selected. */
    private fun openMenu(select: Boolean): List<String> {
        compose.onNodeWithText("Rain today").performMouseInput {
            if (select) doubleClick(centerLeft + Offset(1f, 0f))
            rightClick(centerLeft + Offset(1f, 0f))
        }
        compose.waitUntil { menu.isNotEmpty() }
        return menu.map { it.label }
    }

    private fun tap(label: String) = compose.runOnIdle { menu.single { it.label == label }.onClick(session) }
    private fun clip() = clipboard.primaryClip?.getItemAt(0)?.text.toString()

    @Test fun quoteTakesTheSelectedWordsAndLeavesTheClipboardAlone() {
        show()
        openMenu(select = true)
        tap("Quote")
        assertEquals(listOf("Rain"), quotes)
        assertEquals("before", clip())
        tap("Copy")
        assertEquals(listOf("Rain"), quotes)
        assertEquals("Rain", clip())
    }

    @Test fun anOpenReportQuotesASelectionAcrossItsParagraphs() {
        val message = ChatMessage("r", Role.System, "[Cronjob \"Forecast\" output]\n\nRain today\n\nWind tomorrow\n\nSun on Friday", displayKind = "internal_notification")
        show { MaterialTheme { MessageItem(message, onQuote = { quotes += it }) } }
        compose.onNodeWithText("Forecast").performClick()
        val first = compose.onNodeWithText("Rain today").fetchSemanticsNode().boundsInRoot
        val last = compose.onNodeWithText("Wind tomorrow").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Rain today").performTouchInput {
            down(centerLeft + Offset(1f, 0f))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(last.centerRight - Offset(1f, 0f) - first.topLeft)
            up()
        }
        compose.waitUntil { menu.isNotEmpty() }
        tap("Quote")
        assertEquals(listOf("Rain today\nWind tomorrow"), quotes)
        assertEquals("before", clip())
    }

    @Test fun theCardsQuoteTakesTheSelectionAndOtherwiseTheWholeReport() {
        val message = ChatMessage("r", Role.System, "[Cronjob \"Forecast\" output]\n\nRain today\n\nWind tomorrow", displayKind = "internal_notification")
        show { MaterialTheme { MessageItem(message, onQuote = { quotes += it }) } }
        compose.onNodeWithText("Forecast").performClick()
        compose.onNodeWithText("Rain today").performTouchInput { longClick(centerLeft + Offset(1f, 0f)) }
        compose.waitUntil { menu.isNotEmpty() }
        compose.onNodeWithText("Quote").performClick()
        assertEquals(listOf("Rain"), quotes)
        assertEquals("before", clip())
        compose.onNodeWithText("Quote").performClick()
        assertEquals(2, quotes.size)
        assertEquals(true, "Rain today" in quotes[1] && "Wind tomorrow" in quotes[1])
    }

    @Test fun nothingSelectedOffersNoQuote() {
        show()
        assertEquals(false, "Quote" in openMenu(select = false))
    }
}
