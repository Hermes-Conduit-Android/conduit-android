package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import org.json.JSONObject

/**
 * The small periodic refresh a page can ask for: JobScheduler wakes a hidden
 * copy of the page every few minutes, the page runs its own script for a few
 * seconds and is closed again. That copy can only notify, dismiss and set or
 * cancel reminders; nothing else of the phone is offered to it.
 */
object MiniAppRefresh {
    const val EXTRA_ID = "app.conduit.android.miniapp.REFRESH_ID"
    const val EXTRA_INSTANCE = "app.conduit.android.miniapp.REFRESH_INSTANCE"

    /** How long the hidden page runs each time. */
    const val RUN_MS = 8_000L

    /** What the hidden copy may call: only things that show or schedule. */
    val ALLOWED = setOf(MiniAppFeature.NOTIFY, MiniAppFeature.REMIND, MiniAppFeature.FULL_SCREEN)

    fun jobId(instance: String): Int = "refresh:$instance".hashCode() and 0x7fffffff

    fun schedule(context: Context, record: MiniAppRecord, minutes: Int): Boolean {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
        val extras = PersistableBundle().apply {
            putString(EXTRA_ID, record.id)
            putString(EXTRA_INSTANCE, record.instance)
        }
        val job = JobInfo.Builder(jobId(record.instance), ComponentName(context, MiniAppRefreshJobService::class.java))
            .setPeriodic(minutes * 60_000L)
            .setPersisted(true)
            .setExtras(extras)
            .build()
        return jobs.schedule(job) == JobScheduler.RESULT_SUCCESS
    }

    fun cancel(context: Context, instance: String) {
        context.getSystemService(JobScheduler::class.java)?.cancel(jobId(instance))
    }

    /** The app a refresh may run for now, or null when it was removed, replaced, refused or locked. */
    fun runnable(context: Context, id: String, instance: String): MiniAppRecord? {
        val record = MiniAppStore.get(context, id)?.takeIf { it.instance == instance } ?: return null
        if (record.permissions[MiniAppFeature.REFRESH.id] != true || record.refreshMinutes <= 0) return null
        val app = context.applicationContext as? ConduitApp
        if (app != null && MiniAppAsk.locked(app, record)) return null
        return record
    }

    /**
     * Shows the hidden copy of the page, calls [done] when it closes, and returns what
     * closes it early. Replaceable in tests: Robolectric has no WebView.
     */
    @Volatile
    var present: (Context, MiniAppRecord, () -> Unit) -> () -> Unit = ::pageInWebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun pageInWebView(context: Context, record: MiniAppRecord, done: () -> Unit): () -> Unit {
        val main = Handler(Looper.getMainLooper())
        var close: (() -> Unit)? = null
        main.post {
            val app = context.applicationContext
            var finished = false
            val view = runCatching { WebView(app) }.getOrNull()
            if (view == null) {
                done()
                return@post
            }
            fun finish() {
                if (finished) return
                finished = true
                main.postDelayed({
                    runCatching { view.destroy() }
                    done()
                }, 0L)
            }
            close = ::finish
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            view.settings.mediaPlaybackRequiresUserGesture = true
            val origin = MiniAppParse.origin(record.id, record.instance)
            WebViewCompat.addWebMessageListener(view, MiniAppActivity.BRIDGE, setOf(origin)) { _, message, from, isMainFrame, reply ->
                MiniAppBackground.receive(app, record, message.data.orEmpty(), from, isMainFrame) { text ->
                    runCatching { reply.postMessage(text) }
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
            }
            val lacking = MiniAppFeature.entries.filter { !it.web && it !in ALLOWED }.toSet()
            val html = MiniAppParse.withBridge(record.spec.html, MiniAppActivity.BRIDGE, lacking, barcodeDetector = false)
            view.loadDataWithBaseURL("$origin/", html, "text/html", "UTF-8", null)
            main.postDelayed({ finish() }, RUN_MS)
        }
        return { main.post { close?.invoke() } }
    }
}

/** Runs one app's periodic refresh. */
class MiniAppRefreshJobService : JobService() {
    private var closePage: (() -> Unit)? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString(MiniAppRefresh.EXTRA_ID) ?: return false
        val instance = params.extras.getString(MiniAppRefresh.EXTRA_INSTANCE) ?: return false
        val record = MiniAppRefresh.runnable(this, id, instance) ?: return false
        closePage = MiniAppRefresh.present(this, record) {
            closePage = null
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        closeHiddenPage()
        return false
    }

    /** Ends the hidden page now, so a job Android stopped can't act any more. */
    internal fun closeHiddenPage() {
        closePage?.invoke()
        closePage = null
    }
}

/**
 * The bridge as a hidden refresh page sees it: only the app's own top-level
 * page, only features the user allowed, and only what [MiniAppRefresh.ALLOWED]
 * lets it do. No questions and no dialogue are possible here.
 */
object MiniAppBackground {
    fun receive(context: Context, record: MiniAppRecord, data: String, from: Uri, isMainFrame: Boolean, reply: (String) -> Unit) {
        if (!isMainFrame) return
        if (from.toString().trimEnd('/') != MiniAppParse.origin(record.id, record.instance)) return
        val request = runCatching { JSONObject(data) }.getOrNull() ?: return
        val call = request.optString("id")
        fun answer(result: MiniAppActions.Result) {
            val out = JSONObject().put("id", call).put("ok", result.ok)
            if (result.ok) out.put("value", result.value ?: JSONObject.NULL) else out.put("text", result.text)
            reply(out.toString())
        }
        if (request.has("stop")) return
        if (request.has("prompt")) return answer(MiniAppActions.Result(false, text = tr("Open the app, then try again")))
        val api = request.optString("device")
        val feature = MiniAppFeature.forApi(api) ?: return
        if (feature !in MiniAppRefresh.ALLOWED) return answer(MiniAppActions.Result(false, text = tr("Open the app, then try again")))
        val current = MiniAppStore.get(context, record.id)?.takeIf { it.instance == record.instance }
            ?: return answer(MiniAppActions.Result(false, text = tr("This app was removed")))
        // A refresh that was cancelled or taken back mid-page stops acting at once.
        if (current.permissions[MiniAppFeature.REFRESH.id] != true || current.refreshMinutes <= 0) {
            return answer(MiniAppActions.Result(false, text = tr("Open the app, then try again")))
        }
        val app = context.applicationContext as? ConduitApp
        if (app != null && MiniAppAsk.locked(app, current)) {
            return answer(MiniAppActions.Result(false, text = tr("Open Conduit and unlock it, then try again")))
        }
        answer(MiniAppActions.run(context, record, api, request.optJSONObject("options") ?: JSONObject()))
    }
}
