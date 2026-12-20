package app.conduit.android.launch

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager.ResolveInfoFlags
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.AppStrings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ConduitTileServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun buildTile() = Robolectric.buildService(ConduitTileService::class.java).create().get()

    @Before @After fun resetStrings() {
        AppStrings.resolver = null
    }

    @Test fun manifestRegistersTileService() {
        val intent = Intent(TileService.ACTION_QS_TILE).setPackage(app.packageName)
        val info = app.packageManager.queryIntentServices(intent, ResolveInfoFlags.of(0))
            .firstOrNull { it.serviceInfo?.name == ConduitTileService::class.java.name }?.serviceInfo
        assertNotNull("ConduitTileService must match QS_TILE", info)
        assertTrue("ConduitTileService must be exported", info!!.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", info.permission)
        assertEquals(R.drawable.ic_stat_conduit, info.icon)
        assertEquals(R.string.app_name, info.labelRes)
    }

    @Test fun onStartListeningConfiguresTile() {
        val service = buildTile()
        val appName = app.getString(R.string.app_name)
        service.onStartListening()
        val tile = service.qsTile
        assertNotNull(tile)
        assertEquals(Tile.STATE_INACTIVE, tile!!.state)
        assertEquals(appName, tile.label.toString())
        assertEquals("New Chat", tile.subtitle.toString())
        assertEquals("$appName, New Chat", tile.contentDescription.toString())

        AppStrings.resolver = { if (it == "New Chat") "新聊天" else null }
        service.onStartListening()
        assertEquals("新聊天", tile.subtitle.toString())
        assertEquals("$appName, 新聊天", tile.contentDescription.toString())
    }

    @Test fun onClickStartsNewChatWithPendingIntentOnApi34Plus() {
        val service = buildTile()
        // Robolectric only shadows the Intent overload, so capture the API 34+ PendingIntent via IQSService.
        val launches = mutableListOf<PendingIntent>()
        val iqs = Class.forName("android.service.quicksettings.IQSService")
        val proxy = Proxy.newProxyInstance(iqs.classLoader, arrayOf(iqs)) { _, method, args ->
            if (method.name == "startActivity") (args?.getOrNull(1) as? PendingIntent)?.let(launches::add)
            null
        }
        TileService::class.java.getDeclaredField("mService").apply { isAccessible = true }.set(service, proxy)
        service.onClick()
        assertEquals(1, launches.size)
        val pi = shadowOf(launches[0])
        assertTrue(pi.isImmutable)
        assertEquals(PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, pi.flags)
        assertNewChatIntent(pi.savedIntent)
    }

    @Test fun onClickStartsNewChatWithIntentBeforeApi34() {
        buildTile().apply { sdkInt = android.os.Build.VERSION_CODES.TIRAMISU }.onClick()
        val started = shadowOf(app).nextStartedActivity
        assertNotNull("onClick must start MainActivity on API 26-33", started)
        assertNewChatIntent(started)
    }

    private fun assertNewChatIntent(intent: Intent) {
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(WidgetLaunchLink.NEW_CHAT.url, intent.dataString)
        assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }
}
