package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.WallpaperManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager.ResolveInfoFlags
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.service.dreams.DreamService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.service.wallpaper.WallpaperService
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppSpec
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.MiniAppTile
import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowWallpaperManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppHomeFeaturesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse(
        """<meta name="conduit-app-id" content="timer"><meta name="conduit-app-icon" content="⏱"><meta name="theme-color" content="#336699"><title>Timer</title><p>hi</p>""",
    )!!
    private val otherSpec: MiniAppSpec = MiniAppParse.parse("""<meta name="conduit-app-id" content="note"><title>Note</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val services = mutableListOf<MiniAppTileService>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val wallpaper: WallpaperManager get() = context.getSystemService(WallpaperManager::class.java)

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        ShadowWallpaperManager.reset()
        org.robolectric.shadows.ShadowBitmapFactory.reset()
    }

    @After
    fun cleanUp() {
        ShadowWallpaperManager.reset()
        // A tile service that was listening stops here, so its follower can't wake up in a later test.
        services.forEach { service ->
            runCatching { service.onStopListening() }
            runCatching { service.onDestroy() }
        }
        services.clear()
    }

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    private fun MiniAppActivity.page(message: String, from: String? = null, top: Boolean = true) =
        receive(saved, message, android.net.Uri.parse(from ?: MiniAppParse.origin(saved.id, saved.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun question(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    private fun answer(button: Int) {
        waitUntil { question() != null }
        val dialog = question()!!
        val buttonView = dialog.getButton(button)
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        ReflectionHelpers.callInstanceMethod<Unit>(buttonView.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        buttonView.performClick()
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun ok(reply: JSONObject) = assertTrue(reply.toString(), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertEquals(reply.toString(), false, reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    private fun tileService(): MiniAppTileService =
        Robolectric.buildService(MiniAppTileService::class.java).create().get().also { services += it }

    /** A real 2x2 PNG (one flat colour), so BitmapFactory has genuine image bytes to decode. */
    private fun png(): ByteArray = Base64.getDecoder().decode(PNG)

    private fun dataUrl(bytes: ByteArray) = "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    // ---- the Quick Settings tile

    @Test
    fun tileSetsItsLabelAndStateAndTheTileServiceShowsThem() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        val service = tileService()
        service.onStartListening()
        assertEquals(context.getString(R.string.tile_mini_app_label), service.qsTile.label.toString())
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)

        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("3 days", replies.single().getJSONObject("value").getString("label"))
        assertTrue(replies.single().getJSONObject("value").getBoolean("active"))
        assertEquals(MiniAppTile("3 days", true), MiniAppStore.get(context, "timer")!!.tile)
        assertEquals(MiniAppStore.TileOwner("timer", saved.instance), MiniAppStore.tileOwner(context))

        service.onStartListening()
        assertEquals("3 days", service.qsTile.label.toString())
        assertEquals("Timer", service.qsTile.subtitle.toString())
        assertEquals("3 days, Timer", service.qsTile.contentDescription.toString())
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)

        activity.page("""{"id":"2","device":"tile","options":{"label":"Paused","active":false}}""")
        waitUntil { replies.size == 2 }
        ok(replies.last())
        service.onStartListening()
        assertEquals("Paused", service.qsTile.label.toString())
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
    }

    @Test
    fun aTileSetWhileListeningShowsWithoutListeningAgain() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        val service = tileService()
        service.onStartListening()
        assertEquals(context.getString(R.string.tile_mini_app_label), service.qsTile.label.toString())

        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("3 days", service.qsTile.label.toString())
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
    }

    @Test
    fun tappingTheTileOpensItsAppAndConduitWithoutOne() {
        val service = tileService()
        service.sdkInt = android.os.Build.VERSION_CODES.TIRAMISU
        service.onClick()
        val fallback = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull(fallback)
        assertEquals(MainActivity::class.java.name, fallback.component?.className)

        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { replies.size == 1 }
        service.onClick()
        val opened = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull(opened)
        assertEquals(MiniAppActivity::class.java.name, opened.component?.className)
        assertEquals(MiniAppActivity.link("timer", saved.instance).toString(), opened.dataString)
    }

    @Test
    fun aTileIsAskedForAndARefusalLeavesTheAppWorking() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { question() != null }
        assertEquals("Show a Quick Settings tile", shadowOf(question()!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("tile" to false), saved.permissions)
        assertNull(saved.tile)
        assertNull(MiniAppStore.tileOwner(context))
        val service = tileService()
        service.onStartListening()
        assertEquals(context.getString(R.string.tile_mini_app_label), service.qsTile.label.toString())
        // The answer is kept: the next call is refused at once, and the app still works.
        activity.page("""{"id":"2","device":"tile","options":{"label":"3 days"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertNull(question())
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.TILE, true))
        activity.page("""{"id":"3","device":"tile","options":{"label":"3 days"}}""")
        waitUntil { replies.size == 3 }
        ok(replies.last())
        assertEquals("3 days", MiniAppStore.get(context, "timer")!!.tile!!.label)
    }

    @Test
    fun onlyTheAppsOwnTopFrameCanSetATile() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days"}}""", top = false)
        activity.page("""{"id":"2","device":"tile","options":{"label":"3 days"}}""", from = "https://example.com")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertNull(MiniAppStore.tileOwner(context))
        // An app removed while it was open can't set one either.
        val old = saved
        allow(MiniAppFeature.TILE)
        assertTrue(MiniAppActivity.remove(context, saved))
        activity.receive(old, """{"id":"3","device":"tile","options":{"label":"3 days"}}""", android.net.Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app was removed")
        assertNull(MiniAppStore.tileOwner(context))
    }

    @Test
    fun takingTheTilePermissionBackClearsTheTile() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { replies.size == 1 }
        val service = tileService()
        service.onStartListening()
        assertEquals("3 days", service.qsTile.label.toString())

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.TILE, false))
        assertNull(MiniAppStore.get(context, "timer")!!.tile)
        assertNull(MiniAppStore.tileOwner(context))
        // The listening tile follows the store: no second look needed.
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(context.getString(R.string.tile_mini_app_label), service.qsTile.label.toString())
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        service.onStopListening()
    }

    @Test
    fun removingTheAppClearsItsTile() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days"}}""")
        waitUntil { replies.size == 1 }
        val service = tileService()
        service.onStartListening()
        assertEquals("3 days", service.qsTile.label.toString())

        assertTrue(MiniAppActivity.remove(context, saved))
        assertNull(MiniAppStore.get(context, "timer"))
        assertNull(MiniAppStore.tileOwner(context))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(context.getString(R.string.tile_mini_app_label), service.qsTile.label.toString())
        assertNull(service.qsTile.subtitle)
        service.onStopListening()
    }

    @Test
    fun theLastAppToSetATileOwnsIt() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days"}}""")
        waitUntil { replies.size == 1 }
        val other = MiniAppStore.createOrUpdate(context, otherSpec, "dash", "ada")!!
        assertTrue(MiniAppStore.setPermission(context, other.id, other.instance, MiniAppFeature.TILE, true))

        val service = tileService()
        service.onStartListening()
        assertEquals("3 days", service.qsTile.label.toString())

        // The other app's page takes the tile over.
        assertTrue(
            MiniAppStore.setTile(context, other.id, other.instance, MiniAppTile("2 notes", true)) == MiniAppStore.Write.OK,
        )
        service.onStartListening()
        assertEquals("2 notes", service.qsTile.label.toString())
        assertEquals("Note", service.qsTile.subtitle.toString())
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
        assertEquals(MiniAppStore.TileOwner(other.id, other.instance), MiniAppStore.tileOwner(context))
        assertNull(MiniAppStore.get(context, "timer")!!.tile)
    }

    @Test
    fun aTileLabelIsCutAndAnEmptyOneIsRefused() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"   "}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Say what the tile should show")
        activity.page("""{"id":"2","device":"tile","options":{"label":"${"a".repeat(60)}"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.last())
        assertEquals("a".repeat(24), replies.last().getJSONObject("value").getString("label"))
        assertEquals(MiniAppTile("a".repeat(24), false), MiniAppStore.get(context, "timer")!!.tile)
    }

    // ---- the wallpaper

    @Test
    fun wallpaperSetsTheHomeLockOrBothScreens() {
        val activity = runningApp()
        allow(MiniAppFeature.WALLPAPER)
        val image = dataUrl(png())
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"$image","which":"home"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertNotNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_LOCK))

        activity.page("""{"id":"2","device":"wallpaper","options":{"image":"$image","which":"lock"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.last())
        assertNotNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_LOCK))

        // Start from empty slots, so `both` has to set each of them itself.
        ShadowWallpaperManager.reset()
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_LOCK))
        activity.page("""{"id":"3","device":"wallpaper","options":{"image":"${base64(png())}","which":"both"}}""")
        waitUntil { replies.size == 3 }
        ok(replies.last())
        val home = wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM)
        val lock = wallpaper.shadow().getBitmap(WallpaperManager.FLAG_LOCK)
        assertNotNull(home)
        assertNotNull(lock)
    }

    @Test
    fun wallpaperTakesABareBase64ImageForTheHomeScreen() {
        val activity = runningApp()
        allow(MiniAppFeature.WALLPAPER)
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"${base64(png())}"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertNotNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_LOCK))

        // Line-wrapped base64 is one image too.
        val wrapped = base64(png()).chunked(20).joinToString("\n")
        activity.page("""{"id":"2","device":"wallpaper","options":{"image":"${wrapped.replace("\n", "\\n")}"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.last())
    }

    @Test
    fun aHugeImageIsSampledDownToAFewMegapixels() {
        assertEquals(1, MiniAppWallpaper.sampleSize(1080, 2400))
        assertEquals(2, MiniAppWallpaper.sampleSize(4000, 3000))
        assertEquals(8, MiniAppWallpaper.sampleSize(16384, 16384))
        for ((width, height) in listOf(16384 to 16384, 12000 to 9000, 4096 to 4096, 100 to 100)) {
            val sample = MiniAppWallpaper.sampleSize(width, height)
            val pixels = (width / sample).toLong() * (height / sample)
            assertTrue("$width x $height at $sample is $pixels", pixels <= MiniAppWallpaper.MAX_PIXELS)
        }
    }

    @Test
    fun wallpaperRefusesWhatIsNotAnImageOrToBig() {
        val activity = runningApp()
        allow(MiniAppFeature.WALLPAPER)
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"hello"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Send the wallpaper as an image in base64, or as a data: address")

        activity.page("""{"id":"2","device":"wallpaper","options":{"image":"data:image/png;base64,***"}}""")
        waitUntil { replies.size == 2 }
        refused(replies.last(), "That image won't work as a wallpaper. Send a JPEG, PNG or WebP.")

        activity.page("""{"id":"3","device":"wallpaper","options":{"image":"data:text/plain;base64,aGk="}}""")
        waitUntil { replies.size == 3 }
        refused(replies.last(), "Send the wallpaper as an image in base64, or as a data: address")

        activity.page("""{"id":"4","device":"wallpaper","options":{"image":"${base64("not a picture".toByteArray())}"}}""")
        waitUntil { replies.size == 4 }
        refused(replies.last(), "That image won't work as a wallpaper. Send a JPEG, PNG or WebP.")

        val tooBig = "A".repeat((2 * 1024 * 1024 + 2) / 3 * 4 + 4)
        activity.page("""{"id":"5","device":"wallpaper","options":{"image":"$tooBig"}}""")
        waitUntil { replies.size == 5 }
        refused(replies.last(), "That image is too big for a wallpaper. Use one under 2 MB.")

        activity.page("""{"id":"6","device":"wallpaper","options":{"image":"${dataUrl(png())}","which":"desk"}}""")
        waitUntil { replies.size == 6 }
        refused(replies.last(), "Choose home, lock or both for the wallpaper")
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))
    }

    @Test
    fun wallpaperIsAskedForARefusalLeavesTheAppWorkingAndTakingItBackStopsIt() {
        val activity = runningApp()
        val image = dataUrl(png())
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"$image"}}""")
        waitUntil { question() != null }
        assertEquals("Change the wallpaper", shadowOf(question()!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
        assertEquals(mapOf("wallpaper" to false), saved.permissions)
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))

        allow(MiniAppFeature.WALLPAPER)
        activity.page("""{"id":"2","device":"wallpaper","options":{"image":"$image"}}""")
        waitUntil { replies.size == 2 }
        ok(replies.last())
        assertNotNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.WALLPAPER, false))
        activity.page("""{"id":"3","device":"wallpaper","options":{"image":"$image"}}""")
        waitUntil { replies.size == 3 }
        refused(replies.last(), "This app isn't allowed to do that. You can allow it in Settings > Mini apps.")
    }

    @Test
    fun wallpaperIsNotOfferedOnAPhoneWithoutOne() {
        wallpaper.shadow().setIsWallpaperSupported(false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.WALLPAPER in MiniAppDevice.lacking(activity))
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"${dataUrl(png())}"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone doesn't allow changing the wallpaper")
        assertNull(question())
        assertTrue(saved.permissions.isEmpty())
    }

    @Test
    fun wallpaperSaysSoWhenThePhoneRefusesIt() {
        wallpaper.shadow().setIsSetWallpaperAllowed(false)
        val activity = runningApp()
        allow(MiniAppFeature.WALLPAPER)
        activity.page("""{"id":"1","device":"wallpaper","options":{"image":"${dataUrl(png())}"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone doesn't allow changing the wallpaper")
        assertNull(wallpaper.shadow().getBitmap(WallpaperManager.FLAG_SYSTEM))
    }

    // ---- the live wallpaper and the screensaver

    @Test
    fun theWallpaperAndScreensaverShowTheAppThatSetTheTile() {
        val before = MiniAppShowcase.shown(context)
        assertEquals("Conduit", before.title)
        assertNull(before.label)
        assertNull(before.id)

        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days","active":true}}""")
        waitUntil { replies.size == 1 }

        val shown = MiniAppShowcase.shown(context)
        assertEquals(0xFF336699.toInt(), shown.background)
        assertEquals("⏱", shown.glyph)
        assertEquals("Timer", shown.title)
        assertEquals("3 days", shown.label)
        assertEquals("timer", shown.id)
        assertEquals(saved.instance, shown.instance)

        // Both draw it without a fuss.
        val canvas = Canvas(Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888))
        MiniAppShowcase.paint(canvas, 1080, 2400, shown)
        MiniAppShowcase.paint(canvas, 0, 0, shown)

        // Taking the tile permission back leaves them Conduit's again.
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.TILE, false))
        val after = MiniAppShowcase.shown(context)
        assertEquals("Conduit", after.title)
        assertNull(after.id)
    }

    @Test
    fun androidFindsTheTileTheWallpaperAndTheScreensaver() {
        val tile = servicesFor(Intent(TileService.ACTION_QS_TILE)).firstOrNull { it.name == MiniAppTileService::class.java.name }
        assertNotNull("MiniAppTileService must match QS_TILE", tile)
        assertTrue(tile!!.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        assertEquals(R.string.tile_mini_app_label, tile.labelRes)

        val wallpaperService = servicesFor(Intent(WallpaperService.SERVICE_INTERFACE))
            .firstOrNull { it.name == MiniAppWallpaperService::class.java.name }
        assertNotNull("MiniAppWallpaperService must match WallpaperService", wallpaperService)
        assertTrue(wallpaperService!!.exported)
        assertEquals("android.permission.BIND_WALLPAPER", wallpaperService.permission)
        assertEquals(R.string.wallpaper_label, wallpaperService.labelRes)

        val dream = servicesFor(Intent(DreamService.SERVICE_INTERFACE)).firstOrNull { it.name == MiniAppDreamService::class.java.name }
        assertNotNull("MiniAppDreamService must match DreamService", dream)
        assertTrue(dream!!.exported)
        assertEquals("android.permission.BIND_DREAM_SERVICE", dream.permission)
        assertEquals(R.string.dream_label, dream.labelRes)
    }

    @Test
    fun theScreensaverViewDrawsTheAppItself() {
        val activity = runningApp()
        allow(MiniAppFeature.TILE)
        activity.page("""{"id":"1","device":"tile","options":{"label":"3 days"}}""")
        waitUntil { replies.size == 1 }

        val view = MiniAppShowcaseView(context)
        ReflectionHelpers.callInstanceMethod<Unit>(view, "onAttachedToWindow")
        assertEquals("Timer, 3 days", view.contentDescription)
        val canvas = Canvas(Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888))
        view.layout(0, 0, 1080, 2400)
        view.draw(canvas)
    }

    private fun servicesFor(intent: Intent) =
        context.packageManager.queryIntentServices(intent.setPackage(context.packageName), ResolveInfoFlags.of(0))
            .mapNotNull { it.serviceInfo }

    private fun WallpaperManager.shadow(): ShadowWallpaperManager = shadowOf(this)

    private companion object {
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGMwTpsJRAwQCgAf7gTJ/qZDUgAAAABJRU5ErkJggg=="
    }
}
