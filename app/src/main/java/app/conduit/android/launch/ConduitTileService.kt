package app.conduit.android.launch

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.conduit.android.R
import app.conduit.android.data.tr

/** Quick Settings tile: one tap unlocks and opens Conduit on a new chat. */
class ConduitTileService : TileService() {
    internal var sdkInt: Int = Build.VERSION.SDK_INT

    override fun onStartListening() {
        val tile = qsTile ?: return
        val name = getString(R.string.app_name)
        val subtitle = tr("New Chat")
        tile.label = name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.contentDescription = "$name, $subtitle"
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        val intent = LauncherWidget.launchIntent(this, WidgetLaunchLink.NEW_CHAT)
        unlockAndRun {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, flags))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
    }
}
