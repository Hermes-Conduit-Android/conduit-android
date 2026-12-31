package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr

/**
 * The share sheet's Conduit entry for mini apps: instead of a new chat, the
 * user picks one of the saved apps that were allowed to receive shares
 * ([MiniAppFeature.SHARE_IN]), and it opens with what was shared. A share
 * comes from another app, so only content:// files are passed on, never a
 * Conduit FileProvider file, and an app behind App Lock isn't listed.
 */
class MiniAppShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent
        if (!ShareIntentReader.isShare(incoming)) {
            finish()
            return
        }
        val app = application as? ConduitApp
        val apps = MiniAppStore.list(this).filter {
            it.permissions[MiniAppFeature.SHARE_IN.id] == true && app?.let { ask -> !MiniAppAsk.locked(ask, it) } != false
        }
        if (apps.isEmpty()) {
            Toast.makeText(this, tr("No mini app can receive things yet. Open the app you want to share to and allow it when it asks."), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Choose a mini app"))
            .setItems(apps.map { it.spec.title }.toTypedArray()) { _, which -> send(apps[which], incoming) }
            .setOnCancelListener { finish() }
            .show()
    }

    /** Opens [record] with what was shared, keeping the read grant on the files that came with it. */
    private fun send(record: MiniAppRecord, incoming: Intent) {
        val next = MiniAppActivity.intent(this, record.id, record.instance).apply {
            action = incoming.action
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = incoming.clipData
            incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let { putExtra(Intent.EXTRA_TEXT, it) }
            incoming.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            @Suppress("DEPRECATION")
            if (incoming.action == Intent.ACTION_SEND_MULTIPLE) {
                incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(it)) }
            } else {
                incoming.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { putExtra(Intent.EXTRA_STREAM, it) }
            }
        }
        startActivity(next)
        finish()
    }
}
