package app.conduit.android.launch

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment

/**
 * Android's DownloadManager for a mini app the user allowed to download files.
 * The Manager does the transfer, shows its own progress notification and keeps
 * the file after the app closes; the page gets the download's id.
 *
 * On Android 10 and newer the file goes in the phone's Downloads folder, which
 * DownloadManager may write without a storage permission; on Android 8 and 9 it
 * goes in Conduit's own Download folder for the same reason.
 */
internal object MiniAppDownloads {
    private const val MAX_FILE_NAME = 100
    private const val DEFAULT_NAME = "download"

    /** Starts the download and gives its id, or null when Android wouldn't start it. */
    @Volatile
    var start: (Context, String, String) -> Long? = { context, url, name ->
        runCatching {
            val manager = context.getSystemService(DownloadManager::class.java) ?: return@runCatching null
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            } else {
                request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name)
            }
            manager.enqueue(request)
        }.getOrNull()
    }

    /** Which of [ids] are still queued, running or paused. Finished and failed ones drop out. */
    @Volatile
    var active: (Context, List<Long>) -> List<Long> = { context, ids -> queryActive(context, ids) }

    /** Cancels downloads that haven't finished; the files they already got go with them. */
    @Volatile
    var cancel: (Context, List<Long>) -> Unit = { context, ids -> removeIds(context, ids) }

    /**
     * A safe file name from [given] (or [url]'s last part): one path component,
     * no leading dot, at most [MAX_FILE_NAME] characters, never empty.
     */
    fun fileName(given: String, url: Uri): String {
        val raw = given.trim().ifEmpty { url.lastPathSegment.orEmpty() }.trim()
        val cleaned = raw.map { ch -> if (ch.isLetterOrDigit() || ch in ".-_ ()[]") ch else '_' }.joinToString("")
            .trim().trimStart('.').trim()
        return cleaned.take(MAX_FILE_NAME).ifEmpty { DEFAULT_NAME }
    }

    private fun queryActive(context: Context, ids: List<Long>): List<Long> {
        if (ids.isEmpty()) return emptyList()
        val manager = context.getSystemService(DownloadManager::class.java) ?: return emptyList()
        return runCatching {
            val cursor = manager.query(DownloadManager.Query().setFilterById(*ids.toLongArray())) ?: return@runCatching emptyList()
            cursor.use { c ->
                val idColumn = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                val statusColumn = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                buildList {
                    while (c.moveToNext()) {
                        val status = c.getInt(statusColumn)
                        if (status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PAUSED) {
                            add(c.getLong(idColumn))
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun removeIds(context: Context, ids: List<Long>) {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return
        ids.forEach { id -> runCatching { manager.remove(id) } }
    }
}
