package app.conduit.android.ui

import app.conduit.android.data.tr
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.data.ArtifactFile
import app.conduit.android.data.HtmlPreviewDocument
import app.conduit.android.data.PageFileFailure
import app.conduit.android.data.PageStorage
import app.conduit.android.data.PagesApi
import app.conduit.android.ui.theme.ConduitColors
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Hermes' `::preview{file="…"}` page: the agent writes an HTML file on its
 * host (a chart, a small dashboard) and asks for it to be shown inside the
 * reply. Ported from iOS `HTMLPreviewBlock`
 * (`Conduit/Views/Components/HTMLPreviewBlock.swift:27`).
 *
 * The file comes from the host through the authenticated dashboard (the same
 * read iOS uses); a path that isn't HTML, a file the host won't send, or a
 * page that never measures itself falls back to the ordinary file card. The
 * page runs the file's own scripts, since charts need them, but it keeps
 * nothing, can't reach the app beyond reporting its height, and can't
 * navigate: a tapped link opens in the browser instead.
 */
@Composable
fun HTMLPreviewBlock(
    path: String,
    read: (suspend (String) -> String?)?,
    isComplete: Boolean,
    modifier: Modifier = Modifier,
) {
    val name = HtmlPreviewDocument.fileName(path)
    // Anything that isn't HTML gets its card at once, as a MEDIA: tag would
    // (iOS MarkdownText.swift:3948-3951). With no way to read the file, the
    // card is the block from its first frame (HTMLPreviewBlock.swift:132).
    if (!HtmlPreviewDocument.isHtml(path) || read == null) {
        PreviewFileCard(name = name, label = tr("File"), failed = false, modifier = modifier)
        return
    }

    var state by remember(path) { mutableStateOf<PreviewState>(PreviewState.Loading) }
    var opened by remember(path) { mutableStateOf<String?>(null) }

    LaunchedEffect(path, isComplete) {
        if (!isComplete) return@LaunchedEffect
        if (state is PreviewState.Loaded) return@LaunchedEffect
        val html = try {
            read(path)
        } catch (t: Throwable) {
            null
        }
        state = if (html != null) PreviewState.Loaded(html) else PreviewState.Unavailable
    }

    when (val shown = state) {
        PreviewState.Loading -> PreviewLoadingCard(name = name, modifier = modifier)
        PreviewState.Unavailable ->
            PreviewFileCard(name = name, label = tr("Couldn't open this file"), failed = true, modifier = modifier)
        is PreviewState.Loaded -> PreviewPageCard(
            name = name,
            html = shown.html,
            modifier = modifier,
            onUnavailable = { state = PreviewState.Unavailable },
            onOpen = { opened = shown.html },
        )
    }
    // The chat list takes vertical drags, so a page taller than its card is read in full here.
    opened?.let { ArtifactPageViewer(name = name, html = it, onClose = { opened = null }) }
}

private sealed interface PreviewState {
    data object Loading : PreviewState
    data class Loaded(val html: String) : PreviewState
    data object Unavailable : PreviewState
}

/** The page's room, with the header above it: the card iOS shows (HTMLPreviewBlock.swift:154-189). */
@Composable
internal fun PreviewPageCard(
    name: String,
    html: String,
    modifier: Modifier,
    onUnavailable: () -> Unit,
    /** What a published page saves through; null for a page that keeps nothing. */
    storage: PageStorage? = null,
    /** Opens the page full screen; null draws no button. */
    onOpen: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val theme = remember(scheme.background, scheme.onBackground, scheme.onSurfaceVariant, scheme.primary, scheme.outline, scheme.surface) {
        HtmlPreviewDocument.HtmlPreviewTheme(
            light = scheme.background.luminance() > 0.5f,
            foreground = scheme.onBackground.css(),
            mutedForeground = scheme.onSurfaceVariant.css(),
            accent = scheme.primary.css(),
            border = scheme.outline.css(),
            card = scheme.surface.css(),
        )
    }

    var heightDp by remember(html) { mutableStateOf(HtmlPreviewDocument.placeholderHeight.dp) }
    var measured by remember(html) { mutableStateOf(false) }

    // A page that never reports (WebKit stalled, the file isn't really a page)
    // turns into the file card, as iOS' drawTimeout does (HTMLPreviewBlock.swift:89-91, 275-281).
    LaunchedEffect(html) {
        delay(20_000)
        if (!measured) onUnavailable()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(app.conduit.android.ui.theme.ConduitColors.overlay(0.055f), RoundedCornerShape(13.dp))
            .border(1.dp, app.conduit.android.ui.theme.ConduitColors.overlay(0.16f), RoundedCornerShape(13.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PreviewHeader(name) }
            onOpen?.let {
                Text(
                    text = tr("Open"),
                    color = ConduitColors.Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = it)
                        .minimumInteractiveComponentSize()
                        .padding(horizontal = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            // The card shows its top `room` points of a page laid out at a
            // phone's height, never squashed into the card's room
            // (HTMLPreviewBlock.swift:257-263).
            modifier = Modifier
                .fillMaxWidth()
                .height(heightDp)
                .clipToBounds(),
        ) {
            key(html) {
                PreviewWebView(
                    html = html,
                    theme = theme,
                    storage = storage,
                    onHeight = { cssPixels ->
                        heightDp = HtmlPreviewDocument.clampedInlineHeight(cssPixels.toFloat()).dp
                        measured = true
                    },
                    onFailed = onUnavailable,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(HtmlPreviewDocument.inlineLayoutHeight(heightDp.value).dp),
                )
            }
            if (!measured) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).size(18.dp),
                    strokeWidth = 2.dp,
                    color = ConduitColors.Accent,
                )
            }
        }
    }
}

@Composable
internal fun PreviewLoadingCard(name: String, modifier: Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(app.conduit.android.ui.theme.ConduitColors.overlay(0.055f), RoundedCornerShape(13.dp))
            .border(1.dp, app.conduit.android.ui.theme.ConduitColors.overlay(0.16f), RoundedCornerShape(13.dp))
            .padding(12.dp),
    ) {
        PreviewHeader(name)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(HtmlPreviewDocument.placeholderHeight.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.5.dp,
                    color = ConduitColors.Accent,
                )
                Text(
                    text = tr("Loading preview…"),
                    color = ConduitColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun PreviewHeader(name: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.ShowChart,
            contentDescription = null,
            tint = ConduitColors.TextSecondary,
            modifier = Modifier.size(13.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = name,
            color = ConduitColors.TextSecondary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The file card a page falls back to: its name and why it isn't drawn (iOS `GatewayMediaFileCard`, MarkdownText.swift:3118-3151). */
@Composable
internal fun PreviewFileCard(
    name: String,
    label: String,
    failed: Boolean,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    /** Drawn in place of the file icon. */
    leading: (@Composable () -> Unit)? = null,
    /** Drawn in place of [label]. */
    detail: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(app.conduit.android.ui.theme.ConduitColors.overlay(0.05f), RoundedCornerShape(13.dp))
            .border(1.dp, app.conduit.android.ui.theme.ConduitColors.overlay(0.14f), RoundedCornerShape(13.dp))
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leading != null) leading() else Box(
            modifier = Modifier
                .size(40.dp)
                .background(app.conduit.android.ui.theme.ConduitColors.overlay(0.06f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (failed) Icons.Filled.Warning else Icons.Filled.InsertDriveFile,
                contentDescription = null,
                tint = if (failed) ConduitColors.TextSecondary else ConduitColors.Accent,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name.ifEmpty { tr("Page") },
                color = ConduitColors.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                // The middle goes, so the extension always shows.
                overflow = TextOverflow.MiddleEllipsis,
            )
            if (detail != null) detail() else Text(
                text = tr(label),
                color = ConduitColors.TextSecondary,
                fontSize = 11.sp,
            )
        }
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = ConduitColors.Accent,
            )
        }
    }
}

/**
 * The page an agent's HTML draws in. Nothing it stores outlives it, no window
 * opens on its own, navigation leaves for the browser, and its only message to
 * the app is its height (iOS `HTMLPreviewWebView`, HTMLPreviewBlock.swift:783-925),
 * and for a published page the calls that save its own data ([storage]) and ask
 * for a file to be opened ([PageFileBridge]).
 */
@Composable
internal fun PreviewWebView(
    html: String,
    theme: HtmlPreviewDocument.HtmlPreviewTheme,
    onHeight: (Int) -> Unit,
    onFailed: () -> Unit,
    modifier: Modifier = Modifier,
    storage: PageStorage? = null,
) = key(storage, html, theme) {
    val scope = rememberCoroutineScope()
    val files = storage?.let { remember { PageFileBridge(it::listedFile) } }
    if (files != null) PageFileDialog(files.file, files::dismiss)
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setBackgroundColor(AndroidColor.TRANSPARENT)
                settings.javaScriptEnabled = true
                // #103: agent HTML must never fetch remote subresources
                // (images/scripts/fonts); bundled assets are not network loads.
                settings.blockNetworkLoads = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                // The page keeps nothing (iOS `.nonPersistent()` data store,
                // HTMLPreviewBlock.swift:820).
                settings.domStorageEnabled = false
                settings.databaseEnabled = false
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.setSupportMultipleWindows(false)
                settings.mediaPlaybackRequiresUserGesture = true
                settings.setSupportZoom(false)
                settings.builtInZoomControls = false
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                // The only method exposed to JavaScript, as iOS' height
                // message handler (HTMLPreviewBlock.swift:659-662, 818-828).
                // Its callback lands on the page's own thread, so the height
                // enters Compose on the main thread.
                val main = Handler(Looper.getMainLooper())
                addJavascriptInterface(
                    HeightBridge { height -> main.post { onHeight(height) } },
                    HtmlPreviewDocument.heightBridgeName,
                )
                storage?.let {
                    addJavascriptInterface(
                        PageStorageBridge(it) { script -> main.post { evaluateJavascript(script, null) } },
                        HtmlPreviewDocument.storageBridgeName,
                    )
                }
                webChromeClient = object : WebChromeClient() {
                    // `target="_blank"` opens no new page (iOS
                    // createWebViewWith returns nil, HTMLPreviewBlock.swift:914-923).
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?,
                    ): Boolean = false
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (files != null && url.scheme == "conduit-file") {
                            val mainFrame = request.isForMainFrame
                            val gesture = request.hasGesture()
                            scope.launch {
                                val script = files.request(url, mainFrame, gesture) { message ->
                                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                                }
                                if (script != null) view.evaluateJavascript(script, null)
                            }
                            return true
                        }
                        // A navigation without a URL is the page's own load;
                        // anything else is cancelled, and a link the user
                        // tapped opens in the browser (iOS navigationDecision,
                        // HTMLPreviewBlock.swift:771-780).
                        if (url.toString() == "about:blank") return false
                        val scheme = url.scheme?.lowercase()
                        if (request.isForMainFrame && request.hasGesture() &&
                            (scheme == "http" || scheme == "https")
                        ) {
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                        }
                        return true
                    }

                    // WebKit kept ending the page: the file card instead of a
                    // blank frame (HTMLPreviewBlock.swift:894-902). The state
                    // change removes the view; Compose destroys it on release.
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        onFailed()
                        return true
                    }
                }
                val page = HtmlPreviewDocument.framed(html, theme, storage != null, files?.token.orEmpty())
                loadDataWithBaseURL(null, page, "text/html", "UTF-8", null)
            }
        },
        onRelease = { view ->
            view.removeJavascriptInterface(HtmlPreviewDocument.heightBridgeName)
            view.removeJavascriptInterface(HtmlPreviewDocument.storageBridgeName)
            view.stopLoading()
            view.destroy()
        },
        modifier = modifier,
    )
}

/** A frame can target the main window. Only the injected top-level click handler knows this route. */
internal class PageFileBridge(private val load: suspend (String) -> ArtifactFile) {
    val token = UUID.randomUUID().toString()
    private var loading = false
    var file by mutableStateOf<ArtifactFile?>(null)
        private set

    fun dismiss() { file = null }

    suspend fun request(url: Uri, mainFrame: Boolean, gesture: Boolean, notify: (String) -> Unit): String? {
        if (!mainFrame || !url.toString().startsWith("${HtmlPreviewDocument.fileRoute}$token/")) return null
        val id = url.lastPathSegment ?: return null
        fun reject(message: String) = pageAnswer(id, false, JsonPrimitive(message).toString())
        if (!gesture) return reject("not_allowed")
        if (loading || file != null) return reject("busy")
        loading = true
        try {
            val path = url.encodedQuery?.let { Uri.decode(it) }.orEmpty().trim()
            if (path.isEmpty()) throw PageFileFailure("bad_request")
            file = withTimeoutOrNull(PagesApi.FILE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { load(path) }
            } ?: throw PageFileFailure("unavailable")
            return pageAnswer(id, true, "null")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val code = (e as? PageFileFailure)?.code ?: "unavailable"
            val message = when (code) {
                "gone" -> tr("This file is no longer on your Hermes host.")
                "too_large" -> tr("Too large to open on this phone")
                else -> tr("Couldn't open this file")
            }
            notify(message)
            return reject(code)
        } finally {
            loading = false
        }
    }
}

private fun pageAnswer(id: String, ok: Boolean, json: String) =
    "window.__conduitPage(${JsonPrimitive(id)},$ok,${JsonPrimitive(json)})"

/** `window.hermes.storage`'s calls from a page's script; [run] evaluates each answer in the page. */
internal class PageStorageBridge(private val storage: PageStorage, private val run: (script: String) -> Unit) {
    @JavascriptInterface
    fun call(id: String, op: String, key: String, value: String?) {
        // Both go in as string literals, so nothing a page saved can run as script.
        storage.launch(op, key, value) { ok, json -> run(pageAnswer(id, ok, json)) }
    }
}

/** A Compose color as the `rgba(…)` the page's CSS variables take (iOS `HTMLPreviewTheme.css`, HTMLPreviewBlock.swift:502-508). */
internal fun Color.css(): String {
    fun channel(value: Float): Int = (min(max(value, 0f), 1f) * 255f).roundToInt()
    val opacity = String.format(Locale.US, "%.3f", min(max(alpha, 0f), 1f))
    return "rgba(${channel(red)},${channel(green)},${channel(blue)},$opacity)"
}
