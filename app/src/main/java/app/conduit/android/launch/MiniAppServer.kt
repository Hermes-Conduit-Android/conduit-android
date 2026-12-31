package app.conduit.android.launch

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.net.toUri
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppWeb
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Conduit's local web server for mini apps installed through Chrome
 * ([MiniAppWeb], [MiniAppRoutes], [MiniAppHttp]). It runs while Conduit's
 * process does, from launch whenever an app is saved. When it isn't running,
 * an installed app still opens from its service worker's cache; only
 * `hermes.ask` and updates wait for Conduit.
 *
 * The debug build uses its own port, so it can run next to the release app.
 */
object MiniAppServer {
    private const val RELEASE_PORT = MiniAppWeb.PORT
    private const val DEBUG_PORT = MiniAppWeb.PORT + 1
    private const val ASK_TIMEOUT_MS = 110_000L
    private const val ASK_PHOTOS_TIMEOUT_MS = 260_000L
    private const val CHROME = "com.android.chrome"

    private var http: MiniAppHttp? = null

    fun port(context: Context): Int =
        if (context.packageName.endsWith(".debug")) DEBUG_PORT else RELEASE_PORT

    fun url(context: Context, record: MiniAppRecord): String = MiniAppWeb.url(record, port(context))

    /** Starts the server if it isn't running. False if its port is taken. */
    @Synchronized
    fun ensureRunning(context: Context): Boolean {
        if (http?.running == true) return true
        val app = context.applicationContext as ConduitApp
        val port = port(app)
        val routes = MiniAppRoutes(
            port = port,
            lookup = { MiniAppStore.slot(app, it) },
            fallbackColor = { ConduitColors.Accent.toArgb() },
            icon = { record, size, _ -> png(MiniAppActivity.icon(record, size)) },
            insideOnly = { MiniAppAsk.guardedByAppLock(app, it) || MiniAppAsk.locked(app, it) },
            ask = { record, prompt, images ->
                runBlocking {
                    val timeout = if (images.isEmpty()) ASK_TIMEOUT_MS else ASK_PHOTOS_TIMEOUT_MS
                    withTimeoutOrNull(timeout) { MiniAppAsk.answer(app, record, prompt, images, browser = true) }
                        ?: (false to tr("The agent didn't answer in time"))
                }
            },
        )
        val server = MiniAppHttp(port, routes::handle).apply { refusal = routes::refusal }
        if (!server.start()) return false
        http = server
        return true
    }

    /**
     * At launch (off the main thread): serve if any app is saved or was ever
     * opened in the browser. The latter keeps serving after the last app is
     * removed, so an installed copy still gets its 410 and forgets itself,
     * and it holds the port whenever Conduit runs, so no other app can.
     */
    fun startIfNeeded(context: Context) {
        if (MiniAppStore.servedBefore(context) || MiniAppStore.list(context).isNotEmpty()) ensureRunning(context)
    }

    /**
     * Opens the app in Chrome (or the default browser), where Chrome's menu
     * offers **Install app**. False if the server couldn't start, the served
     * marker couldn't be saved (so a later removal couldn't reach the copy),
     * or no browser could open it.
     */
    fun openInBrowser(context: Context, record: MiniAppRecord): Boolean {
        if (!ensureRunning(context)) return false
        if (!MiniAppStore.markServed(context)) return false
        val view = Intent(Intent.ACTION_VIEW, url(context, record).toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(Intent(view).setPackage(CHROME))
            true
        } catch (_: ActivityNotFoundException) {
            runCatching { context.startActivity(view) }.isSuccess
        }
    }

    private fun png(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
}
