package app.conduit.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import app.conduit.android.data.tr

private object QuoteKey

/**
 * Adds Quote to the menu of text selected inside [content], next to Copy (iOS
 * `SelectableTextView`). Compose doesn't tell anyone what is selected, so Quote runs the menu's own
 * Copy and hands [onQuote] the words on their way to the clipboard, which keeps what it held.
 */
@Composable
internal fun QuotableSelection(onQuote: (String) -> Unit, content: @Composable () -> Unit) {
    val quote by rememberUpdatedState(onQuote)
    val clipboard = LocalClipboard.current
    val quoting = remember(clipboard) { QuotingClipboard(clipboard) { quote(it) } }
    val label = tr("Quote")
    CompositionLocalProvider(LocalClipboard provides quoting) {
        Box(
            Modifier
                .appendTextContextMenuComponents {
                    quoting.copy = null
                    item(QuoteKey, label) { quoting.quoteSelection(this) }
                }
                // No Copy in the menu means nothing is selected. It comes before Quote.
                .filterTextContextMenuComponents {
                    if (it.key == TextContextMenuKeys.CopyKey) quoting.copy = it as? TextContextMenuItem
                    it.key != QuoteKey || quoting.copy != null
                },
        ) { content() }
    }
}

private class QuotingClipboard(private val real: Clipboard, private val onQuote: (String) -> Unit) : Clipboard by real {
    /** The open menu's own Copy. */
    var copy: TextContextMenuItem? = null
    private var quoting = false

    fun quoteSelection(menu: TextContextMenuSession) {
        quoting = true
        copy?.onClick?.invoke(menu)
        quoting = false
    }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        if (quoting) clipEntry?.clipData?.getItemAt(0)?.text?.let { onQuote(it.toString()) }
        else real.setClipEntry(clipEntry)
    }
}
