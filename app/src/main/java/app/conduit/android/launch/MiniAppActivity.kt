package app.conduit.android.launch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.MiniAppLogic
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppPhotos
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One mini app, full screen (`conduit://mini-app/<id>`). Each app opens in its
 * own task, so it sits in Recents under its own name like an installed app.
 *
 * The page runs its own scripts, can use the internet, and keeps its own
 * storage (its origin is unique to the app instance). It can't open windows
 * or leave its page: a tapped link opens in the browser, and any other
 * top-level navigation (a form POST included) reloads the app.
 *
 * `hermes.ask(prompt)` reaches Conduit through a web message listener that
 * Android only exposes to the app's own origin, top frame only, so iframes
 * and other pages can't call it. Each call is bound to the instance the page
 * loaded: once the app is removed or replaced, the running page loses its
 * access, and the runner closes.
 *
 * `hermes.device` and `navigator.geolocation` use the same listener, and
 * `getUserMedia` asks through [WebChromeClient] ([MiniAppDevice]).
 *
 * The page's own file inputs open the photo picker or the camera
 * ([choosePhotos]); an iframe's don't.
 */
class MiniAppActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var webView: WebView? = null
    private var device: MiniAppDevice? = null

    /** The app as this page loaded it; calls only go through while the store still holds this instance. */
    private var loaded: MiniAppRecord? = null

    /** The page's open file input. It stays dead until this gets an answer, a cancelled one included. */
    private var fileInput: ValueCallback<Array<Uri>>? = null
    private var cameraShot: File? = null
    private var videoShot: File? = null

    /** True while the open file input is asking for a video recording. */
    private var recordingVideo = false

    /** Saving, sharing and what was shared to this app, for the page's bridge calls. */
    private var files: MiniAppFiles? = null

    /** When the user last touched the page; reading the clipboard needs a recent tap. */
    private var lastTap = -TAP_MS

    /** What another app shared to this app when it was opened. */
    private var sharedText: String? = null
    private var sharedUris: List<Uri> = emptyList()

    /** The app's page container; a video or other element in full screen takes it over until it ends. */
    private var root: FrameLayout? = null
    private var fullscreenView: View? = null
    private var fullscreenBack: WebChromeClient.CustomViewCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val wanted = parseInstance(uri)
        val record = MiniAppStore.get(this, parseLink(uri).orEmpty())?.takeIf { wanted == null || it.instance == wanted }
        if (record == null) {
            Toast.makeText(this, tr("This app was removed"), Toast.LENGTH_LONG).show()
            finishAndRemoveTask()
            return
        }
        // App Lock guards everything the agent wrote, checked against the
        // dashboard the app was saved on, not only the active one.
        if (raiseLockFor(record)) {
            Toast.makeText(this, tr("Unlock Conduit, then open the app again"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finishAndRemoveTask()
            return
        }
        loaded = record
        readShare(intent)
        files = MiniAppFiles(this, record) { device?.filesBlocked() }
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(record.spec.title, icon(record), iconColor(record)))
        device = MiniAppDevice(
            this, record,
            reload = { webView?.let { loadApp(it, record) } },
            tapped = { SystemClock.elapsedRealtime() - lastTap <= TAP_MS },
            sharedIn = { files?.sharedPayload(sharedText, sharedUris) },
            files = { files },
            page = { webView },
        )
        val view = buildWebView(record)
        webView = view
        val container = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(view)
        }
        root = container
        setContentView(container)
        // Removed or replaced while running (from the card or Settings): close or reload.
        scope.launch {
            MiniAppStore.revision.drop(1).collect {
                checkStillCurrent()
                device?.stopRevoked()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        device?.comeBack()
    }

    override fun onResume() {
        super.onResume()
        checkStillCurrent()
        // NFC emulation needs a resumed Activity, so it starts after onStart, here.
        device?.onResumed()
    }

    override fun onStop() {
        device?.leave()
        super.onStop()
    }

    /**
     * The icon or card opened this app again while its task was alive
     * (`documentLaunchMode="intoExisting"`): reload, since the page may have
     * been updated or removed meanwhile.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onDestroy() {
        scope.cancel()
        device?.close()
        device = null // A message already on its way finds nothing.
        files?.close()
        files = null
        hideFullscreen()
        answerFileInput(emptyList())
        webView?.apply {
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    /** Back leaves full screen first, and closes the app otherwise. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (fullscreenView != null) {
            hideFullscreen()
            return
        }
        super.onBackPressed()
    }

    /**
     * The page's `<input type="file">`: Android's photo picker for images, the
     * file picker for anything else (any type, several at once), or the camera
     * app when the input has `capture` (a photo or a video).
     */
    private fun chooseFiles(input: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) {
        if (fileInput != null) return input.onReceiveValue(null)
        fileInput = input
        val types = acceptedTypes(params.acceptTypes)
        val multiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        when {
            params.isCaptureEnabled && onlyKind(types, "image") -> takePhoto()
            params.isCaptureEnabled && onlyKind(types, "video") -> takeVideo()
            !params.isCaptureEnabled && onlyKind(types, "image") -> choosePhotos(multiple)
            else -> chooseDocuments(types, multiple)
        }
    }

    /** The MIME types an input accepts, or an empty list for any file. */
    private fun acceptedTypes(raw: Array<String>?): List<String> =
        raw.orEmpty().map { it.trim().lowercase(Locale.ROOT) }.filter { it != "*/*" && MIME_TYPE.matches(it) }.distinct()

    private fun onlyKind(types: List<String>, kind: String) = types.isNotEmpty() && types.all { it.startsWith("$kind/") }

    private fun choosePhotos(multiple: Boolean) {
        val photos = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        startForPicker(REQUEST_PICK, tr("Couldn't open your photos.")) {
            if (multiple) PICK_SEVERAL.createIntent(this, photos) else PICK_ONE.createIntent(this, photos)
        }
    }

    private fun chooseDocuments(types: List<String>, multiple: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (types.isNotEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startForPicker(REQUEST_PICK, tr("Couldn't open your files.")) { intent }
    }

    private fun takePhoto() {
        // Android refuses the camera app to an app that declares CAMERA without holding it.
        recordingVideo = false
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        val shot = AttachmentStaging.cameraFile(this)
        val uri = AttachmentStaging.contentUri(this, shot)
        cameraShot = shot
        startForPicker(REQUEST_CAMERA, tr("No camera app is available.")) {
            AttachmentStaging.grantCameraWrite(this, uri)
            ActivityResultContracts.TakePicture().createIntent(this, uri)
        }
    }

    private fun takeVideo() {
        // The camera app records, so Android also checks that Conduit may use the microphone it declares.
        recordingVideo = true
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_CAMERA)
            return
        }
        recordVideo()
    }

    private fun recordVideo() {
        val shot = AttachmentStaging.cameraVideoFile(this)
        val uri = AttachmentStaging.contentUri(this, shot)
        videoShot = shot
        startForPicker(REQUEST_CAMERA, tr("No camera app is available.")) {
            AttachmentStaging.grantCameraWrite(this, uri, MediaStore.ACTION_VIDEO_CAPTURE)
            Intent(MediaStore.ACTION_VIDEO_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
        }
    }

    private fun startForPicker(request: Int, unavailable: String, intent: () -> Intent) {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent(), request)
        } catch (_: ActivityNotFoundException) {
            refusePicker(unavailable)
        } catch (_: SecurityException) {
            refusePicker(unavailable)
        }
    }

    private fun refusePicker(reason: String) {
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        answerFileInput(emptyList())
    }

    private fun answerFileInput(files: List<Uri>) {
        if (files.isEmpty()) {
            cameraShot?.delete()
            videoShot?.delete()
        }
        cameraShot = null
        videoShot = null
        fileInput?.onReceiveValue(files.toTypedArray().takeIf { it.isNotEmpty() })
        fileInput = null
    }

    private fun pickedUris(data: Intent?): List<Uri> {
        val clip = data?.clipData
        val many = clip?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()
        return many.ifEmpty { listOfNotNull(data?.data) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MiniAppDevice.REQUEST_PERMISSION) device?.onPermissions()
        if (requestCode != REQUEST_CAMERA || fileInput == null) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            if (recordingVideo) recordVideo() else takePhoto()
        } else {
            refusePicker(
                if (recordingVideo) tr("Recording a video needs camera and microphone access. You can allow them in Settings.")
                else tr("Taking a photo or video needs camera access. You can allow it in Settings."),
            )
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_PICK -> answerFileInput(if (resultCode == RESULT_OK) pickedUris(data) else emptyList())
            REQUEST_CAMERA -> {
                val shot = (if (recordingVideo) videoShot else cameraShot)?.takeIf { resultCode == RESULT_OK && it.length() > 0 }
                answerFileInput(listOfNotNull(shot?.let { AttachmentStaging.contentUri(this, it) }))
            }
            MiniAppFiles.REQUEST_SAVE -> files?.onSaveResult(resultCode, data)
            MiniAppDevice.REQUEST_SCAN -> device?.onScanned(data?.getStringExtra(MiniAppScanActivity.EXTRA_CODE))
            MiniAppDevice.REQUEST_CONTACT -> device?.onContactPicked(if (resultCode == RESULT_OK) data?.data else null)
            MiniAppDevice.REQUEST_FOLDER -> device?.onFolderPicked(if (resultCode == RESULT_OK) data?.data else null)
            MiniAppDevice.REQUEST_CONFIRM -> device?.onConfirmed(resultCode)
        }
    }

    /** Whether the user touched the page within the last [TAP_MS]: full screen needs a tap, as on Android's dialogs. */
    private fun tapped() = SystemClock.elapsedRealtime() - lastTap <= TAP_MS

    /** The page's element asked to fill the screen with a video or other view, after a tap. */
    private fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        val container = root
        if (container == null || fullscreenView != null || !tapped()) return callback.onCustomViewHidden()
        fullscreenView = view
        fullscreenBack = callback
        webView?.visibility = View.INVISIBLE
        container.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        WindowInsetsControllerCompat(window, view).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** The page left full screen, or the app closed while it was in it. */
    private fun hideFullscreen() {
        val view = fullscreenView ?: return
        val back = fullscreenBack
        fullscreenView = null
        fullscreenBack = null
        root?.removeView(view)
        webView?.visibility = View.VISIBLE
        WindowInsetsControllerCompat(window, root ?: window.decorView).show(WindowInsetsCompat.Type.systemBars())
        back?.onCustomViewHidden()
    }

    /** Touches reach the page through this activity, so a clipboard read right after one is the user's doing. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) lastTap = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    /** What another app shared to this app when it was opened from the share sheet, if anything. */
    private fun readShare(intent: Intent?) {
        sharedText = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotEmpty() }
        val uris = ArrayList<Uri>()
        if (intent != null) {
            @Suppress("DEPRECATION")
            if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            } else {
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            }
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it } }
        }
        // Only files this app may read: never a file:// path, and never Conduit's own FileProvider, whose cache is private.
        sharedUris = uris.filter { it.scheme == "content" && it.authority?.substringAfterLast('@') != "$packageName.fileprovider" }.distinct()
    }

    /** True when the app's dashboard needs an unlock first; raises the lock so Conduit asks. */
    private fun raiseLockFor(record: MiniAppRecord): Boolean {
        val app = application as ConduitApp
        if (!MiniAppAsk.locked(app, record)) return false
        if (!app.appLock.locked.value) {
            app.appLock.lockIfNeeded(app.dashboardRegistry.entry(record.dashboardId)?.credentials() ?: app.credentialStore.load())
        }
        return true
    }

    /** Closes the runner if its app was removed or replaced, and reloads it if its page changed. */
    private fun checkStillCurrent() {
        val shown = loaded ?: return
        val now = MiniAppStore.get(this, shown.id)
        when {
            now == null || now.instance != shown.instance -> finishAndRemoveTask()
            now.spec.html != shown.spec.html -> recreate()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun buildWebView(record: MiniAppRecord) = WebView(this).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mediaPlaybackRequiresUserGesture = true
        // http(s) links save through Android's picker; blob: and data: links are saved by the page's own script, since WebView can't read them here.
        setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            files?.onDownload(url, contentDisposition, mimeType)
        }
        val origin = MiniAppParse.origin(record.id, record.instance)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, BRIDGE, setOf(origin)) { _, message, sourceOrigin, isMainFrame, reply ->
                receive(record, message.data.orEmpty(), sourceOrigin, isMainFrame) { runCatching { reply.postMessage(it.toString()) } }
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?) = false

            /**
             * Android gives the asking frame's origin. A frame with the app's own
             * can already do all the page can, since it reaches into the page.
             */
            override fun onPermissionRequest(request: PermissionRequest) {
                val device = device.takeIf { isOwn(record, request.origin) } ?: return request.deny()
                device.receive(request)
            }

            override fun onShowFileChooser(
                view: WebView,
                input: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                // Android doesn't say which frame asked, so the app's own page is asked whether it did.
                view.evaluateJavascript("window.${MiniAppParse.PICKED}&&${MiniAppParse.PICKED}()") { own ->
                    if (own == "true" && !isFinishing && !isDestroyed) chooseFiles(input, params) else input.onReceiveValue(null)
                }
                return true
            }

            /** `element.requestFullscreen()`: a video or other view fills the screen until the page or Back ends it. */
            override fun onShowCustomView(view: View, callback: CustomViewCallback) = showFullscreen(view, callback)

            override fun onHideCustomView() = hideFullscreen()
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                if (request.isForMainFrame && request.hasGesture() && (scheme == "http" || scheme == "https")) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                }
                return true
            }

            /**
             * [shouldOverrideUrlLoading] never sees POST navigations, so this
             * is the real boundary: any top-level page other than the app's
             * own is stopped and the app reloaded.
             */
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                files?.reset()
                device?.reset()
                val target = url?.toUri() ?: return
                val web = target.scheme.equals("http", ignoreCase = true) || target.scheme.equals("https", ignoreCase = true)
                // Other schemes (data:, about:) get an opaque origin, which the bridge never answers.
                if (web && !url.startsWith("$origin/") && url != origin) {
                    view.stopLoading()
                    loadApp(view, record)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                finishAndRemoveTask()
                return true
            }
        }
        loadApp(this, record)
    }

    /** One message to the bridge. Only this app's own top-level page may ask; never an iframe, never another page. */
    internal fun receive(record: MiniAppRecord, data: String, from: Uri, isMainFrame: Boolean, reply: (JSONObject) -> Unit) {
        if (!isMainFrame || !isOwn(record, from)) return
        val request = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (request.has("file")) {
            files?.receive(request, reply)
            return
        }
        if (request.has("device") || request.has("stop")) {
            device?.receive(request, reply)
            return
        }
        val prompt = request.optString("prompt")
        // An image that isn't text stays in the list, so the question is refused and not sent without it.
        val images = request.optJSONArray("images")?.let { list -> List(list.length()) { list.optString(it) } }.orEmpty()
        scope.launch {
            val (ok, text) = MiniAppAsk.answer(application as ConduitApp, record, prompt, images)
            reply(JSONObject().put("id", request.optString("id")).put("ok", ok).put("text", text))
        }
    }

    private fun isOwn(record: MiniAppRecord, origin: Uri) =
        origin.toString().trimEnd('/') == MiniAppParse.origin(record.id, record.instance)

    private fun loadApp(view: WebView, record: MiniAppRecord) {
        // Any other WebView, such as the one of an Android without Google's apps, crashes Conduit when a page uses BarcodeDetector.
        val google = WebViewCompat.getCurrentWebViewPackage(this)?.packageName in GOOGLE_WEBVIEWS
        val html = MiniAppParse.withBridge(record.spec.html, BRIDGE, MiniAppDevice.lacking(this), barcodeDetector = google)
        view.loadDataWithBaseURL(MiniAppParse.origin(record.id, record.instance) + "/", html, "text/html", "UTF-8", null)
    }

    companion object {
        const val BRIDGE = "ConduitMiniApp"
        private const val HOST = "mini-app"
        private const val SHORTCUT_PREFIX = "mini-app:"
        private const val ICON_PX = 216
        private val GOOGLE_WEBVIEWS = setOf("com.google.android.webview", "com.android.chrome")
        private const val REQUEST_PICK = 1
        private const val REQUEST_CAMERA = 2
        private const val TAP_MS = 30_000L
        private val MIME_TYPE = Regex("[a-z0-9.+\\-]+/[a-z0-9.+*\\-]+")
        private val PICK_ONE = ActivityResultContracts.PickVisualMedia()
        private val PICK_SEVERAL = ActivityResultContracts.PickMultipleVisualMedia(MiniAppPhotos.MAX_PHOTOS)

        fun link(id: String, instance: String? = null): Uri =
            "conduit://$HOST/$id".toUri().buildUpon()
                .apply { if (!instance.isNullOrBlank()) appendQueryParameter("instance", instance) }
                .build()

        /** The app id in a `conduit://mini-app/<id>` link; null for anything else. */
        fun parseLink(uri: Uri?): String? {
            if (uri?.scheme != "conduit" || uri.host != HOST) return null
            return uri.pathSegments.singleOrNull()?.takeIf(MiniAppParse::isSafeId)
        }

        /** The instance a link names, so an icon for a replaced app doesn't open its successor. */
        fun parseInstance(uri: Uri?): String? {
            if (parseLink(uri) == null) return null
            return uri?.getQueryParameter("instance")?.takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
        }

        fun intent(context: Context, id: String, instance: String? = null): Intent =
            Intent(Intent.ACTION_VIEW, link(id, instance), context, MiniAppActivity::class.java)

        fun open(context: Context, id: String, instance: String? = null) {
            context.startActivity(intent(context, id, instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun shortcut(context: Context, record: MiniAppRecord): ShortcutInfoCompat =
            ShortcutInfoCompat.Builder(context, SHORTCUT_PREFIX + record.id)
                .setShortLabel(record.spec.title.take(25))
                .setLongLabel(record.spec.title)
                .setIcon(IconCompat.createWithAdaptiveBitmap(icon(record)))
                .setIntent(intent(context, record.id, record.instance))
                .build()

        /**
         * Asks the launcher to place the app's icon; false when it can't. A
         * removed app's icon was disabled, so it's enabled again first, or
         * the launcher would refuse to pin the same id.
         */
        fun pin(context: Context, record: MiniAppRecord): Boolean {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
            runCatching { ShortcutManagerCompat.enableShortcuts(context, listOf(shortcut(context, record))) }
            return runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut(context, record), null) }
                .getOrDefault(false)
        }

        /** Redraws an icon already on the home screen after the app changed (its title or icon). */
        fun refreshShortcut(context: Context, record: MiniAppRecord) {
            runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(shortcut(context, record))) }
        }

        /**
         * Deletes the app ([MiniAppCleanup.remove]). False when nothing
         * changed, so Remove can be tried again. Once it's gone, a running
         * copy closes itself, and its icon and web storage are cleared in the
         * background, retried at the next start until they succeed.
         */
        fun remove(context: Context, record: MiniAppRecord): Boolean =
            MiniAppCleanup.remove(context, record.id, record.instance)

        fun iconColor(record: MiniAppRecord): Int = record.spec.color ?: ConduitColors.Accent.toArgb()

        /**
         * An adaptive icon: the app's color with its emoji or first letter,
         * sized to stay inside the launcher's mask (the middle two thirds).
         */
        fun icon(record: MiniAppRecord, px: Int = ICON_PX): Bitmap {
            val bitmap = createBitmap(px, px)
            val canvas = Canvas(bitmap)
            canvas.drawColor(iconColor(record))
            val glyph = record.spec.icon ?: record.spec.title.trim().take(1).uppercase()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = MiniAppLogic.glyphColor(iconColor(record))
                textAlign = Paint.Align.CENTER
                textSize = px * 0.32f
            }
            val y = px / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(glyph, px / 2f, y, paint)
            return bitmap
        }
    }
}
