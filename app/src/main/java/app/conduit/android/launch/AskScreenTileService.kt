package app.conduit.android.launch

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.conduit.android.R
import app.conduit.android.data.tr

/** Quick Settings tile: one tap captures the current screen and opens Conduit to ask Hermes about it. */
class AskScreenTileService : TileService() {
    internal var sdkInt: Int = Build.VERSION.SDK_INT

    override fun onStartListening() {
        val tile = qsTile ?: return
        val label = tr("Ask about screen")
        val appName = getString(R.string.app_name)
        tile.label = label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = appName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.contentDescription = "$appName, $label"
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        val intent = AskScreenIntent.captureIntent(this)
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
