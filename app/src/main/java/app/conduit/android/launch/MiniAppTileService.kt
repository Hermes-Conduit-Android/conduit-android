package app.conduit.android.launch

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.conduit.android.R
import app.conduit.android.data.MiniAppStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Quick Settings tile a mini app fills: the label and on/off state the app
 * set ([MiniAppShowcase.owned]), and a tap opens the app. Without one it
 * shows Conduit and opens Conduit. While it is listening (the shade is open)
 * it follows the app's changes, so a label set then shows at once.
 */
class MiniAppTileService : TileService() {
    internal var sdkInt: Int = Build.VERSION.SDK_INT
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onStartListening() {
        show()
        watching?.cancel()
        watching = scope.launch {
            MiniAppStore.revision.drop(1).collect { show() }
        }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show() {
        val tile = qsTile ?: return
        val app = MiniAppShowcase.owned(this)
        val label = app?.tile?.label ?: getString(R.string.tile_mini_app_label)
        val subtitle = app?.spec?.title
        tile.label = label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.contentDescription = listOfNotNull(label, subtitle).joinToString(", ")
        }
        tile.state = if (app?.tile?.active == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        val app = MiniAppShowcase.owned(this)
        val intent = if (app != null) {
            MiniAppActivity.intent(this, app.id, app.instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            LauncherWidget.launchIntent(this, WidgetLaunchLink.OPEN)
        }
        unlockAndRun { collapse(intent) }
    }

    private fun collapse(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, flags))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
