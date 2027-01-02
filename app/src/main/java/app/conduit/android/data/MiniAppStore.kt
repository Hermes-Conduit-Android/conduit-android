package app.conduit.android.data

import android.content.Context
import app.conduit.android.launch.MiniAppScheduling
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * On-device storage for mini apps: one JSON file per app under
 * `files/mini-apps/`, since a page can be far bigger than a preference.
 * Every write is atomic and reports whether it committed; a failed write
 * leaves the last committed record in place.
 */
object MiniAppStore {
    private const val DIR = "mini-apps"

    /** How many derived ids [idFor] tries before giving up on a contested id. */
    private const val MAX_ID_HOPS = 4

    private val _revision = MutableStateFlow(0L)

    /** Bumps on every change, so chat cards, Settings and running apps can re-read. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** What's stored under one id: nothing, a record, or a file that can't be read or decoded. */
    sealed interface Slot {
        data object Missing : Slot
        data class Saved(val record: MiniAppRecord) : Slot
        data object Unreadable : Slot
    }

    /** Why [reserveCall] did or didn't reserve a call. */
    enum class Reservation { RESERVED, DAILY_LIMIT, GONE, NOT_SAVED }

    /** Why a change to an app's reminders, refresh or notifications did or didn't happen. */
    enum class Write { OK, LIMIT, GONE, FAILED }

    /** The record read last, by its file's path, time and size: a running app's calls check theirs every second or so. */
    private var lastRead: Pair<String, MiniAppRecord>? = null

    /** The saved app with this id; null when there's none or it can't be read. */
    @Synchronized
    fun get(context: Context, id: String): MiniAppRecord? = (slot(context, id) as? Slot.Saved)?.record

    /**
     * Reads one id. An unreadable file is reported as [Slot.Unreadable], never
     * as missing, so nothing treats it as free and overwrites it.
     */
    @Synchronized
    fun slot(context: Context, id: String): Slot {
        if (!MiniAppParse.isSafeId(id)) return Slot.Unreadable
        val file = file(context, id)
        if (!file.exists()) return Slot.Missing
        val version = "${file.path} ${file.lastModified()} ${file.length()}"
        lastRead?.let { (read, record) -> if (read == version) return Slot.Saved(record) }
        val record = runCatching { file.readText() }.getOrNull()?.let(MiniAppCodec::decode)?.takeIf { it.id == id }
            ?: return Slot.Unreadable
        lastRead = version to record
        return Slot.Saved(record)
    }

    /**
     * The id [spec] is stored under on [dashboardId], or null if none is
     * usable. Candidates are the page's own id, then ids derived from it for
     * this dashboard ([MiniAppParse.scopedId], chained). The first candidate
     * this dashboard already owns wins, so a copy is found again even after
     * the original id is freed; otherwise the first free one. A candidate
     * owned by another dashboard is never returned, whether its id came from a
     * page or was derived. An id whose file can't be read is skipped: its
     * owner can't be verified, so it's neither ours nor free.
     */
    @Synchronized
    fun idFor(context: Context, spec: MiniAppSpec, dashboardId: String): String? {
        val candidates = generateSequence(spec.id) { MiniAppParse.scopedId(it, dashboardId) }.take(MAX_ID_HOPS).toList()
        val slots = candidates.map { slot(context, it) }
        candidates.indices.firstOrNull { i ->
            (slots[i] as? Slot.Saved)?.record?.let { it.dashboardId.equals(dashboardId, ignoreCase = true) } == true
        }?.let { return candidates[it] }
        return candidates.indices.firstOrNull { slots[it] == Slot.Missing }?.let { candidates[it] }
    }

    /**
     * Saves [spec] as a new app, or as an update to this dashboard's app with
     * the same id ([idFor]); another dashboard's app is never touched. Null
     * when no id is usable or the write failed.
     */
    @Synchronized
    fun createOrUpdate(
        context: Context,
        spec: MiniAppSpec,
        dashboardId: String,
        profile: String,
        now: Long = System.currentTimeMillis(),
    ): MiniAppRecord? {
        val id = idFor(context, spec, dashboardId) ?: return null
        // Re-check the final key: write only over nothing, or over this dashboard's own readable record.
        val existing = when (val slot = slot(context, id)) {
            Slot.Missing -> null
            Slot.Unreadable -> return null
            is Slot.Saved -> slot.record.takeIf { it.dashboardId.equals(dashboardId, ignoreCase = true) } ?: return null
        }
        val asks = profile.ifBlank { "default" }
        // Asking another profile is a new grant: the old instance's page loses its data owner,
        // so it's retired for cleanup before the replacement is written.
        val retiring = existing?.takeIf { !it.profile.equals(asks, ignoreCase = true) }?.let { Leftover(id, it.instance) }
        if (retiring != null && !setLeftover(context, retiring, pending = true)) return null
        val record = existing?.let {
            if (it.profile.equals(asks, ignoreCase = true)) {
                it.copy(spec = spec.copy(id = id))
            } else {
                // A new instance cuts off any page already running (and its in-flight call),
                // the old profile's chat isn't continued, and the phone's features are asked for again.
                // What the old instance scheduled belonged to it, so the new one starts with none of it.
                it.copy(
                    spec = spec.copy(id = id), profile = asks, instance = MiniAppParse.newInstance(),
                    sessionId = "", sessionTurns = 0, permissions = emptyMap(),
                    reminders = emptyList(), refreshMinutes = 0, notifications = emptyList(),
                )
            }
        }
            ?: MiniAppRecord(
                id, spec.copy(id = id), dashboardId, asks,
                createdAt = now, instance = MiniAppParse.newInstance(),
            )
        val committed = write(context, record)
        if (!committed && retiring != null) setLeftover(context, retiring, pending = false)
        return record.takeIf { committed }
    }

    /** Every saved app, newest first. */
    @Synchronized
    fun list(context: Context): List<MiniAppRecord> {
        val dir = File(context.applicationContext.filesDir, DIR)
        val ids = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().map { it.name.removeSuffix(".json") }
        return ids.mapNotNull { get(context, it) }.sortedByDescending { it.createdAt }
    }

    /**
     * Counts one agent call against today's cap before it is sent.
     * [Reservation.RESERVED] only when the app is still [instance] (not removed
     * or replaced since the page loaded), it's under the cap, and the new
     * count was written; otherwise which of those failed. A record that can't
     * be read can't be counted either: [Reservation.NOT_SAVED].
     */
    @Synchronized
    fun reserveCall(context: Context, id: String, instance: String, today: String = AgentWidgetLogic.today()): Reservation {
        val slot = slot(context, id)
        if (slot == Slot.Unreadable) return Reservation.NOT_SAVED
        val record = (slot as? Slot.Saved)?.record?.takeIf { it.instance == instance } ?: return Reservation.GONE
        if (!MiniAppLogic.canCall(record, today)) return Reservation.DAILY_LIMIT
        return if (write(context, MiniAppLogic.recordCall(record, today))) Reservation.RESERVED else Reservation.NOT_SAVED
    }

    /** Records which Hermes chat answered the app's last call, if the app is still [instance]. */
    @Synchronized
    fun noteSession(context: Context, id: String, instance: String, sessionId: String, reused: Boolean) {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return
        write(context, MiniAppLogic.noteSession(record, sessionId, reused))
    }

    /** The app's next call starts a new Hermes chat. */
    @Synchronized
    fun leaveSession(context: Context, id: String, instance: String) {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return
        write(context, record.copy(sessionId = "", sessionTurns = 0))
    }

    /** Saves whether the app may use [feature]. False if it's no longer [instance], or the write failed. */
    @Synchronized
    fun setPermission(context: Context, id: String, instance: String, feature: MiniAppFeature, allowed: Boolean): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        if (!write(context, record.copy(permissions = record.permissions + (feature.id to allowed)))) return false
        // Taking a permission back ends what it scheduled or left showing.
        if (!allowed) MiniAppScheduling.revoked(context, get(context, id)?.takeIf { it.instance == instance } ?: record, feature)
        return true
    }

    /** The one app whose Quick Settings tile is showing. */
    data class TileOwner(val id: String, val instance: String)

    /**
     * The app that owns the Quick Settings tile, or null when none does. It is
     * a file of its own, so the tile service reads one line rather than every
     * saved page.
     */
    @Synchronized
    fun tileOwner(context: Context): TileOwner? {
        val text = runCatching { tileOwnerFile(context).takeIf { it.isFile }?.readText() }.getOrNull() ?: return null
        val (id, instance) = text.trim().split(' ').takeIf { it.size == 2 } ?: return null
        return TileOwner(id, instance).takeIf { MiniAppParse.isSafeId(id) && instance.all(Char::isLetterOrDigit) }
    }

    /**
     * Saves [tile] as what the app shows on the Quick Settings tile (null
     * clears it) and makes this app the tile's owner; another app's tile
     * gives way.
     */
    @Synchronized
    fun setTile(context: Context, id: String, instance: String, tile: MiniAppTile?): Write {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return Write.GONE
        if (tile == null) return if (clearTile(context, id, instance)) Write.OK else Write.FAILED
        val before = tileOwner(context)
        if (!write(context, record.copy(tile = tile))) return Write.FAILED
        if (!writeTileOwner(context, TileOwner(id, instance))) return Write.FAILED
        // The tile service reads the owner too, so tell it once the owner is saved.
        _revision.value++
        // The app that had the tile no longer shows one, even if it is saved again later.
        if (before != null && before != TileOwner(id, instance)) {
            get(context, before.id)?.takeIf { it.instance == before.instance && it.tile != null }
                ?.let { write(context, it.copy(tile = null)) }
        }
        return Write.OK
    }

    /** Forgets the app's tile, and its claim on the tile when it is still the owner. */
    @Synchronized
    fun clearTile(context: Context, id: String, instance: String): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance }
        val ownerCleared = if (tileOwner(context) == TileOwner(id, instance)) {
            writeTileOwner(context, null).also { if (it) _revision.value++ }
        } else {
            true
        }
        if (record?.tile == null) return ownerCleared
        return write(context, record.copy(tile = null)) && ownerCleared
    }

    private fun writeTileOwner(context: Context, owner: TileOwner?): Boolean =
        writeAtomically(tileOwnerFile(context), owner?.let { "${it.id} ${it.instance}" }.orEmpty())

    private fun tileOwnerFile(context: Context) = File(File(context.applicationContext.filesDir, DIR), "tile-owner.txt")

    /** Adds [reminder], replacing one with the same id, while the app is under its cap. */
    @Synchronized
    fun putReminder(context: Context, id: String, instance: String, reminder: MiniAppReminder): Write {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return Write.GONE
        val known = record.reminders.any { it.id == reminder.id }
        if (!known && record.reminders.size >= MiniAppLimits.MAX_REMINDERS) return Write.LIMIT
        val reminders = (record.reminders.filter { it.id != reminder.id } + reminder).sortedBy { it.at }
        return if (write(context, record.copy(reminders = reminders))) Write.OK else Write.FAILED
    }

    /**
     * Removes and returns the reminder with [reminderId], or null when it isn't set or the write failed.
     * With [at], only a reminder still set for that time is taken: an alarm that went off before the
     * same id was set again leaves the newer reminder alone.
     */
    @Synchronized
    fun takeReminder(context: Context, id: String, instance: String, reminderId: String, at: Long? = null): MiniAppReminder? {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return null
        val reminder = record.reminders.firstOrNull { it.id == reminderId && (at == null || it.at == at) } ?: return null
        return reminder.takeIf { write(context, record.copy(reminders = record.reminders - reminder)) }
    }

    /** Drops every reminder, for a permission taken back or an app that's going. */
    @Synchronized
    fun clearReminders(context: Context, id: String, instance: String): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        return record.reminders.isEmpty() || write(context, record.copy(reminders = emptyList()))
    }

    /** Minutes between background refreshes, or 0 for none. */
    @Synchronized
    fun setRefresh(context: Context, id: String, instance: String, minutes: Int): Write {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return Write.GONE
        return if (write(context, record.copy(refreshMinutes = minutes))) Write.OK else Write.FAILED
    }

    /**
     * Records a notification the app is showing under [tag]. [capped] keeps
     * the app under its limit; a reminder's own notification isn't counted.
     */
    @Synchronized
    fun addNotification(context: Context, id: String, instance: String, tag: String, capped: Boolean = true): Write {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return Write.GONE
        if (tag in record.notifications) return Write.OK
        if (capped && record.notifications.count { !MiniAppNotifyTags.isReminder(it) } >= MiniAppLimits.MAX_NOTIFICATIONS) return Write.LIMIT
        return if (write(context, record.copy(notifications = record.notifications + tag))) Write.OK else Write.FAILED
    }

    /** The app's notification under [tag] is gone. */
    @Synchronized
    fun dropNotification(context: Context, id: String, instance: String, tag: String): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        if (tag !in record.notifications) return true
        return write(context, record.copy(notifications = record.notifications - tag))
    }

    /** Forgets [tags], when their notifications went away or the permission they belonged to was taken back. */
    @Synchronized
    fun dropNotifications(context: Context, id: String, instance: String, tags: Collection<String>): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        val kept = record.notifications.filterNot { it in tags }
        if (kept.size == record.notifications.size) return true
        return write(context, record.copy(notifications = kept))
    }

    /** Forgets every notification tag, when the permission is taken back. */
    @Synchronized
    fun clearNotifications(context: Context, id: String, instance: String): Boolean {
        val record = get(context, id)?.takeIf { it.instance == instance } ?: return false
        return record.notifications.isEmpty() || write(context, record.copy(notifications = emptyList()))
    }

    /**
     * Deletes the app's record, leaving it alone when a different [instance]
     * has replaced it since. True when it's gone (or was already, or was replaced).
     */
    @Synchronized
    fun delete(context: Context, id: String, instance: String? = null): Boolean {
        if (!MiniAppParse.isSafeId(id)) return false
        val file = file(context, id)
        if (!file.exists()) return true
        val replaced = instance != null && (slot(context, id) as? Slot.Saved)?.record?.instance?.let { it != instance } == true
        if (replaced) return true
        val gone = file.delete()
        if (gone) _revision.value++
        return gone
    }

    /** An app removed from the store whose shortcut or web storage may still need clearing. */
    data class Leftover(val id: String, val instance: String)

    /** Removed apps whose cleanup hasn't finished yet, oldest first. */
    @Synchronized
    fun leftovers(context: Context): List<Leftover> {
        val text = runCatching { leftoverFile(context).takeIf { it.isFile }?.readText() }.getOrNull() ?: return emptyList()
        return text.lines().mapNotNull { line ->
            val (id, instance) = line.split(' ').takeIf { it.size == 2 } ?: return@mapNotNull null
            Leftover(id, instance).takeIf { MiniAppParse.isSafeId(id) && instance.all(Char::isLetterOrDigit) }
        }.distinct()
    }

    /** Adds or drops one leftover; false if the list couldn't be saved. */
    @Synchronized
    fun setLeftover(context: Context, leftover: Leftover, pending: Boolean): Boolean {
        val now = leftovers(context).filter { it != leftover } + listOfNotNull(leftover.takeIf { pending })
        return writeAtomically(leftoverFile(context), now.joinToString("\n") { "${it.id} ${it.instance}" })
    }

    /** Drops [leftover] only while the app is still saved as that instance; false leaves it pending. */
    @Synchronized
    fun clearLeftoverIfSaved(context: Context, leftover: Leftover): Boolean {
        val saved = (slot(context, leftover.id) as? Slot.Saved)?.record ?: return false
        if (saved.instance != leftover.instance) return false
        return setLeftover(context, leftover, pending = false)
    }

    /** True once any app has been opened in the browser on this phone (installed copies may exist). */
    fun servedBefore(context: Context): Boolean = servedMarker(context).exists()

    /** Records that an app was opened in the browser; false if the marker couldn't be saved. */
    fun markServed(context: Context): Boolean =
        runCatching { servedMarker(context).apply { parentFile?.mkdirs() }.let { it.isFile || it.createNewFile() } }
            .getOrDefault(false)

    /** Writes beside the file, then atomically replaces it. False (and the old file kept) on any failure. */
    private fun write(context: Context, record: MiniAppRecord): Boolean {
        lastRead = null // Two writes within a millisecond can leave the same time and size.
        val committed = writeAtomically(file(context, record.id), MiniAppCodec.encode(record))
        if (committed) _revision.value++
        return committed
    }

    private fun writeAtomically(target: File, text: String): Boolean {
        val temp = File(target.parentFile, target.name + ".tmp")
        val committed = try {
            target.parentFile?.mkdirs()
            temp.writeText(text)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!committed) temp.delete()
        return committed
    }

    private fun servedMarker(context: Context) = File(File(context.applicationContext.filesDir, DIR), "served-in-browser")

    private fun leftoverFile(context: Context) = File(File(context.applicationContext.filesDir, DIR), "leftovers.txt")

    private fun file(context: Context, id: String) = File(File(context.applicationContext.filesDir, DIR), "$id.json")

}
