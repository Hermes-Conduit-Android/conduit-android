package app.conduit.android.launch

import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.MiniAppNotifyTags
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppReminder
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * What a page does once through the bridge: show or dismiss a notification,
 * set or cancel a reminder, set or cancel the background refresh. It is the
 * same in the viewer and in a background refresh, and each call checks the
 * saved permission again before it acts.
 */
object MiniAppActions {
    private const val SHARE_NAME_MAX = 100
    private const val SHARE_DEFAULT_NAME = "share.txt"
    private val MIME_TYPE = Regex("""[a-z0-9.+-]+/[a-z0-9.+-]+""")

    data class Result(val ok: Boolean, val value: Any? = null, val text: String = "")

    fun notAllowed() = tr("This app isn't allowed to do that. You can allow it in Settings > Mini apps.")

    private fun failed(text: String) = Result(false, text = text)

    private fun done(value: Any? = null) = Result(true, value = value)

    fun run(context: Context, record: MiniAppRecord, api: String, options: JSONObject): Result {
        val current = MiniAppStore.get(context, record.id)?.takeIf { it.instance == record.instance }
            ?: return failed(tr("This app was removed"))
        val feature = MiniAppFeature.forApi(api) ?: return failed(tr("This version of Conduit doesn't have that"))
        if (current.permissions[feature.id] != true) return failed(notAllowed())
        return when (api) {
            "notify" -> notify(context, current, options)
            "dismiss" -> dismiss(context, current, options)
            "remind" -> remind(context, current, options)
            "cancelReminder" -> cancelReminder(context, current, options)
            "refresh" -> refresh(context, current, options)
            "cancelRefresh" -> cancelRefresh(context, current)
            "notifications" -> otherNotifications(context)
            "dnd" -> dnd(context, options)
            "share" -> share(context, options)
            else -> failed(tr("This version of Conduit doesn't have that"))
        }
    }

    private fun notify(context: Context, record: MiniAppRecord, options: JSONObject): Result {
        val tag = options.optString("tag").ifEmpty { "default" }
        if (!MiniAppNotifyTags.valid(tag) || MiniAppNotifyTags.isReminder(tag)) return failed(tr("That notification name isn't allowed"))
        val title = MiniAppParse.cut(options.optString("title").trim(), MiniAppLimits.MAX_TITLE).ifEmpty { record.spec.title }
        val body = MiniAppParse.cut(options.optString("body").trim(), MiniAppLimits.MAX_BODY)
        if (body.isEmpty() && title == record.spec.title) return failed(tr("Add a title or some text"))
        val fullScreen = options.optBoolean("fullScreen") && record.permissions[MiniAppFeature.FULL_SCREEN.id] == true
        forgetGone(context, record)
        return when (MiniAppStore.addNotification(context, record.id, record.instance, tag)) {
            MiniAppStore.Write.OK -> {
                if (MiniAppNotify.show(context, record, tag, title, body, fullScreen = fullScreen)) {
                    done(tag)
                } else {
                    MiniAppStore.dropNotification(context, record.id, record.instance, tag)
                    failed(tr("Conduit needs notification access for this. You can allow it in Settings."))
                }
            }
            MiniAppStore.Write.LIMIT -> failed(trf("This app already has %d notifications showing. Dismiss some first.", MiniAppLimits.MAX_NOTIFICATIONS))
            MiniAppStore.Write.GONE -> failed(tr("This app was removed"))
            MiniAppStore.Write.FAILED -> failed(tr("Couldn't save that. Try again."))
        }
    }

    private fun dismiss(context: Context, record: MiniAppRecord, options: JSONObject): Result {
        val tag = options.optString("tag")
        if (tag.isEmpty()) {
            forgetGone(context, record)
            val fresh = MiniAppStore.get(context, record.id)?.takeIf { it.instance == record.instance } ?: record
            fresh.notifications.forEach { MiniAppNotify.dismiss(context, record, it) }
            return if (MiniAppStore.clearNotifications(context, record.id, record.instance)) done() else failed(tr("Couldn't save that. Try again."))
        }
        if (!MiniAppNotifyTags.valid(tag)) return failed(tr("That notification name isn't allowed"))
        MiniAppNotify.dismiss(context, record, tag)
        return if (MiniAppStore.dropNotification(context, record.id, record.instance, tag)) done() else failed(tr("Couldn't save that. Try again."))
    }

    /** A notification the user tapped or swiped away is no longer showing, so it stops counting toward the app's limit. */
    private fun forgetGone(context: Context, record: MiniAppRecord) {
        val shown = MiniAppNotify.listed(context, record) ?: return
        val gone = record.notifications.filterNot { it in shown }.toSet()
        if (gone.isNotEmpty()) MiniAppStore.dropNotifications(context, record.id, record.instance, gone)
    }

    private fun remind(context: Context, record: MiniAppRecord, options: JSONObject): Result {
        val now = System.currentTimeMillis()
        val seconds = options.optDouble("in", Double.NaN)
        val at = when {
            options.has("at") -> options.optLong("at", 0L)
            !seconds.isNaN() -> now + (seconds * 1000).toLong()
            else -> return failed(tr("A reminder needs a time"))
        }
        if (at <= now) return failed(tr("That time has passed"))
        if (at - now > MiniAppLimits.MAX_REMINDER_AHEAD_MS) return failed(tr("Reminders can be at most a year ahead"))
        val title = MiniAppParse.cut(options.optString("title").trim(), MiniAppLimits.MAX_TITLE).ifEmpty { record.spec.title }
        val body = MiniAppParse.cut(options.optString("body").trim(), MiniAppLimits.MAX_BODY)
        if (body.isEmpty() && title == record.spec.title) return failed(tr("Add a title or some text"))
        val exact = options.optBoolean("exact")
        if (exact && !MiniAppAccess.exactAlarms(context)) {
            return failed(tr("Allow Conduit to set alarms and reminders in Settings, then try again."))
        }
        val given = options.optString("id")
        if (given.isNotEmpty() && !MiniAppReminder.safeId(given)) return failed(tr("That reminder name isn't allowed"))
        val id = given.ifEmpty { "r" + UUID.randomUUID().toString().replace("-", "").take(8) }
        val fullScreen = options.optBoolean("fullScreen") && record.permissions[MiniAppFeature.FULL_SCREEN.id] == true
        val reminder = MiniAppReminder(id, at, title, body, exact = exact, fullScreen = fullScreen)
        // Setting the same name again for another time replaces the alarm it had.
        record.reminders.firstOrNull { it.id == id }?.let { MiniAppReminders.cancel(context, record.id, record.instance, it.id, it.at) }
        return when (MiniAppStore.putReminder(context, record.id, record.instance, reminder)) {
            MiniAppStore.Write.OK -> {
                MiniAppReminders.schedule(context, record, reminder)
                done(id)
            }
            MiniAppStore.Write.LIMIT -> failed(trf("This app already has %d reminders. Cancel one first.", MiniAppLimits.MAX_REMINDERS))
            MiniAppStore.Write.GONE -> failed(tr("This app was removed"))
            MiniAppStore.Write.FAILED -> failed(tr("Couldn't save that. Try again."))
        }
    }

    private fun cancelReminder(context: Context, record: MiniAppRecord, options: JSONObject): Result {
        val id = options.optString("id")
        if (id.isEmpty()) return failed(tr("Say which reminder to cancel"))
        val taken = MiniAppStore.takeReminder(context, record.id, record.instance, id) ?: return failed(tr("That reminder isn't set"))
        MiniAppReminders.cancel(context, record.id, record.instance, taken.id, taken.at)
        return done()
    }

    private fun refresh(context: Context, record: MiniAppRecord, options: JSONObject): Result {
        val minutes = options.optInt("minutes", 0)
        if (minutes < MiniAppLimits.MIN_REFRESH_MINUTES || minutes > MiniAppLimits.MAX_REFRESH_MINUTES) {
            return failed(
                trf(
                    "Choose between %d minutes and %d hours.",
                    MiniAppLimits.MIN_REFRESH_MINUTES,
                    MiniAppLimits.MAX_REFRESH_MINUTES / 60,
                ),
            )
        }
        if (MiniAppStore.setRefresh(context, record.id, record.instance, minutes) != MiniAppStore.Write.OK) {
            return failed(tr("Couldn't save that. Try again."))
        }
        if (!MiniAppRefresh.schedule(context, record, minutes)) {
            MiniAppStore.setRefresh(context, record.id, record.instance, 0)
            return failed(tr("Couldn't schedule that. Try again."))
        }
        return done(minutes)
    }

    /** What other apps are showing, as the listener sees it now. */
    private fun otherNotifications(context: Context): Result {
        if (!MiniAppAccess.listenerEnabled(context)) {
            return failed(tr("Allow Conduit to read notifications in Settings, then try again."))
        }
        val shown = MiniAppNotificationListener.visible() ?: return failed(tr("Notifications aren't ready. Try again."))
        val list = JSONArray()
        shown.take(MiniAppLimits.MAX_NOTIFICATIONS_READ).forEach { one ->
            list.put(
                JSONObject()
                    .put("app", one.app)
                    .put("package", one.packageName)
                    .put("title", one.title)
                    .put("text", one.text)
                    .put("time", one.time),
            )
        }
        return done(list)
    }

    /** Reads Do Not Disturb, or sets it to `mode`: all, priority, alarms or none. */
    private fun dnd(context: Context, options: JSONObject): Result {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return failed(tr("Couldn't change Do Not Disturb. Try again."))
        if (!MiniAppAccess.dndAllowed(context)) {
            return failed(tr("Allow Conduit to change Do Not Disturb in Settings, then try again."))
        }
        val mode = options.optString("mode").lowercase()
        if (mode.isEmpty()) return done(MiniAppAccess.dndMode(manager.currentInterruptionFilter))
        val filter = when (mode) {
            "all" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "none" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return failed(tr("Choose all, priority, alarms or none"))
        }
        if (runCatching { manager.setInterruptionFilter(filter) }.isFailure) {
            return failed(tr("Couldn't change Do Not Disturb. Try again."))
        }
        return done(MiniAppAccess.dndMode(manager.currentInterruptionFilter))
    }

    /**
     * Writes the page's text to a file Conduit's own FileProvider hands out, and
     * opens Android's share sheet for it: the picked app gets a read-only grant
     * to that one file.
     */
    private fun share(context: Context, options: JSONObject): Result {
        val text = options.optString("text")
        if (text.isEmpty()) return failed(tr("There's nothing to share"))
        if (text.length > MiniAppLimits.MAX_SHARE_CHARS) {
            return failed(trf("That's too big to share. Share at most %d characters.", MiniAppLimits.MAX_SHARE_CHARS))
        }
        val name = shareName(options.optString("name"))
        val given = options.optString("type").trim().lowercase()
        val mime = when {
            given.isEmpty() -> shareMime(name)
            MIME_TYPE.matches(given) -> given
            else -> return failed(tr("The file type must look like text/plain"))
        }
        val file = try {
            File(AttachmentStaging.directory(context), "mini-app-" + UUID.randomUUID().toString().take(8) + "-" + name)
                .also { it.writeText(text) }
        } catch (_: Exception) {
            return failed(tr("Couldn't make the file to share. Try again."))
        }
        val uri = runCatching { AttachmentStaging.contentUri(context, file) }.getOrNull()
            ?: return failed(tr("Couldn't make the file to share. Try again."))
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(send, tr("Share"))
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(chooser)
            done(true)
        } catch (_: ActivityNotFoundException) {
            failed(tr("Couldn't open the share sheet. Try again."))
        } catch (_: SecurityException) {
            failed(tr("Couldn't open the share sheet. Try again."))
        }
    }

    private fun cancelRefresh(context: Context, record: MiniAppRecord): Result {
        MiniAppRefresh.cancel(context, record.instance)
        return if (MiniAppStore.setRefresh(context, record.id, record.instance, 0) == MiniAppStore.Write.OK) {
            done()
        } else {
            failed(tr("Couldn't save that. Try again."))
        }
    }

    /** One safe file name for the shared file: no path, no leading dot, never empty. */
    private fun shareName(raw: String): String {
        val cleaned = raw.trim().map { ch -> if (ch.isLetterOrDigit() || ch in ".-_ ()[]") ch else '_' }.joinToString("")
            .trim().trimStart('.').trim()
        return cleaned.take(SHARE_NAME_MAX).ifEmpty { SHARE_DEFAULT_NAME }
    }

    private fun shareMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "csv" -> "text/csv"
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        else -> "text/plain"
    }
}
