package app.conduit.android.ui.cards

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.conduit.android.data.KeptCard
import app.conduit.android.data.OpenPage
import app.conduit.android.data.PagesApi
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.CardCode
import app.conduit.android.ui.MarkdownContent
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How long a card page's live values are good for before they're asked again (iOS `PagesClient.cardFreshFor`). */
private const val FRESH_FOR_S = 300L

/**
 * Where the card page [id] keeps what the user sets in it: the page's own data, under the [key] its card asks
 * for. One shown [readOnly] starts from what's kept and saves nothing (iOS `PagesClient.cardState`).
 */
internal fun PagesApi.cardState(id: String, key: String, readOnly: Boolean) = CardStateAccess(cardOrder) { body ->
    if (body == null) {
        val kept = data(id)[PagesApi.CARD_STATE_KEY]
        buildJsonObject { put("states", JsonObject(if (kept == null) emptyMap() else mapOf(key to kept))) }
    } else {
        if (!readOnly) body["state"]?.let { save(id, PagesApi.CARD_STATE_KEY, it) }
        JsonObject(emptyMap())
    }
}

/**
 * A card page's card, in the viewer and in a reply (iOS `KeptCardView`): its code runs, what the user sets is the
 * page's, and its send and tap buttons have no chat to go to, so they're left out. The newest version's live
 * values are asked again as it opens, every few minutes while it's open, and at once on Reload.
 */
@Composable
internal fun KeptCardView(api: PagesApi, id: String, page: OpenPage, modifier: Modifier = Modifier) {
    val opened = page.card ?: return
    var kept by remember(page) { mutableStateOf<KeptCard>(opened) }
    var failed by remember(page) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(page) {
        if (page.version != null || opened.filled.isEmpty()) return@LaunchedEffect
        var maxAge = if (page.reloaded) 0 else FRESH_FOR_S
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                failed = try {
                    kept = api.refreshCard(id, maxAge)
                    false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    true
                }
                maxAge = FRESH_FOR_S
                delay(FRESH_FOR_S * 1000)
            }
        }
    }

    Column(modifier.widthIn(max = 560.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val card = kept.card
        if (card == null) {
            MarkdownContent(kept.markdown)
        } else {
            val growth = remember(page) { CardGrowth() }
            val key = CardCode.stateKey(card)
            val actions = remember(page, key) {
                CardActions(
                    composerEmpty = false,
                    canSend = false,
                    tap = { _, _ -> false },
                    chat = "page\u001F${api.profile}\u001F$id\u001F${page.version ?: ""}",
                    cardState = api.cardState(id, key, readOnly = page.version != null),
                    sends = false,
                )
            }
            CompositionLocalProvider(LocalCardActions provides actions) {
                ComposedCardView(card, growth = growth, filled = kept.filled)
            }
        }
        if (kept.filled.isNotEmpty()) {
            Note(trf("Updated %s", DateUtils.getRelativeTimeSpanString(kept.refreshedAtMs).toString()))
        }
        if (failed || kept.isStale) Note(tr("Some values couldn’t be updated, so they show as they last were."))
    }
}

@Composable
private fun Note(text: String) =
    Text(text, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.labelSmall)
