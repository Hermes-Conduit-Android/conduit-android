package app.conduit.android.phone

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.location.SharingStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

sealed class PhoneAlarmError(message: String) : Exception(message) {
    class Denied : PhoneAlarmError(tr("Conduit isn't allowed to set exact alarms. Allow it in Android Settings."))
    class Past : PhoneAlarmError(tr("That alarm time has already passed."))
    class NotFound : PhoneAlarmError(tr("That alarm isn't on this phone any more."))
    class Unavailable : PhoneAlarmError(tr("Alarms couldn't be reached just now. Try again."))
    class NotOnScreen : PhoneAlarmError(tr("Open Conduit to start a timer in the Clock app."))
    class NoClockApp : PhoneAlarmError(tr("No Clock app on this phone can handle timers."))
    class SystemTimerFailed : PhoneAlarmError(tr("Couldn't start the timer in the Clock app."))
}

/** What Conduit persists for each alarm/timer it owns (`phone.alarms.v1`). */
@Serializable
data class PhoneAlarmRecord(
    val id: String,
    val kind: String,
    val label: String? = null,
    val firesAtMs: Long,
    val hour: Int? = null,
    val minute: Int? = null,
    val repeats: List<String>? = null,
    val state: String = STATE_SCHEDULED,
) {
    val isRepeating: Boolean get() = !repeats.isNullOrEmpty() && hour != null && minute != null

    fun toWireJson(zoneId: ZoneId = ZoneId.systemDefault()): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", kind)
        label?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
        put("fires_at", PhoneDates.format(firesAtMs, zoneId))
        repeats?.takeIf { it.isNotEmpty() }?.let { put("repeats", JsonArray(it.map(::JsonPrimitive))) }
        put("state", state)
    }

    companion object {
        const val STORAGE_KEY = "phone.alarms.v1"
        /** Alarms told to the host, which refuses more (phone_store's MAX_ALARMS_LISTED). The phone keeps every alarm. */
        const val MAXIMUM = 50
        const val STATE_SCHEDULED = "scheduled"
        const val STATE_COUNTDOWN = "countdown"
        const val STATE_ALERTING = "alerting"

        fun loadAll(storage: SharingStorage): List<PhoneAlarmRecord> = storage.readObj(STORAGE_KEY) ?: emptyList()
        fun saveAll(storage: SharingStorage, records: List<PhoneAlarmRecord>) = storage.writeList(STORAGE_KEY, records)
    }
}

object PhoneAlarmSources {
    private val weekdayMap = PhoneChangeFields.WEEKDAYS.zip(DayOfWeek.entries).toMap()

    /** Next ring epoch millis strictly after [afterMs] for a local clock time and optional repeating weekdays. */
    fun nextRing(time: PhoneClockTime, repeats: List<String>?, afterMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long? {
        val base = Instant.ofEpochMilli(afterMs).atZone(zoneId).toLocalDate()
        val target = LocalTime.of(time.hour, time.minute)
        fun at(d: LocalDate) = LocalDateTime.of(d, target).atZone(zoneId).toInstant().toEpochMilli()
        val days = repeats.orEmpty().mapNotNull { weekdayMap[it.lowercase(Locale.ROOT)] }.distinct()
        if (days.isEmpty()) return at(base).takeIf { it > afterMs } ?: at(base.plusDays(1))
        return days.minOfOrNull { dow ->
            val delta = (dow.value - base.dayOfWeek.value + 7) % 7
            val candidate = at(base.plusDays(delta.toLong()))
            if (delta == 0 && candidate <= afterMs) at(base.plusDays(7)) else candidate
        }
    }
}

/** Delegates timers to Android's system Clock app and schedules Conduit-owned alarms through `AlarmManager.setAlarmClock`. */
class AndroidPhoneAlarmSource(
    private val context: Context,
    private val storage: SharingStorage,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
    private val isForeground: () -> Boolean = { true },
    private val resolveIntent: (Intent) -> Boolean = { it.resolveActivity(context.packageManager) != null },
    private val startIntent: (Intent) -> Unit = { context.startActivity(it) },
) : PhoneAlarmSource {
    private val lock = Any()
    private val alarmManager: AlarmManager? get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    val canScheduleExactAlarms: Boolean
        get() = alarmManager?.let { Build.VERSION.SDK_INT < Build.VERSION_CODES.S || it.canScheduleExactAlarms() } == true
    val hasSystemTimerApp: Boolean get() = resolveIntent(setTimerIntent(60, null))
    val canShowSystemTimers: Boolean get() = resolveIntent(showTimersIntent())

    override val isSupported: Boolean = true
    override val authorized: Boolean get() = canScheduleExactAlarms || hasSystemTimerApp
    override val canLaunchSystemTimer: Boolean get() = isForeground()

    fun exactAlarmSettingsIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null))
        } else null

    fun openSystemTimers(): Boolean {
        val intent = showTimersIntent()
        return isForeground() && resolveIntent(intent) && runCatching { startIntent(intent); true }.getOrDefault(false)
    }

    fun activeRecords(nowMs: Long = System.currentTimeMillis()): List<PhoneAlarmRecord> = synchronized(lock) {
        val loaded = PhoneAlarmRecord.loadAll(storage)
        val kept = loaded.filter { it.isRepeating || it.state == PhoneAlarmRecord.STATE_ALERTING || it.firesAtMs > nowMs }
            .sortedBy { it.firesAtMs }
        if (kept != loaded) PhoneAlarmRecord.saveAll(storage, kept)
        kept
    }

    override fun alarms(nowMs: Long, zoneId: ZoneId): List<JsonObject> =
        if (canScheduleExactAlarms) {
            // One that rang and wasn't stopped is in the past, and must not take the place of one to come.
            activeRecords(nowMs).sortedBy { it.state == PhoneAlarmRecord.STATE_ALERTING }
                .take(PhoneAlarmRecord.MAXIMUM).map { it.toWireJson(zoneId) }
        } else emptyList()

    override suspend fun apply(change: PhoneChange, nowMs: Long): PhoneAlarmApplyResult {
        val f = change.fields
        return when (change.kind) {
            PhoneChange.Kind.CANCEL_ALARM ->
                PhoneAlarmApplyResult(itemId = (change.alarmId?.lowercase(Locale.ROOT) ?: throw PhoneAlarmError.NotFound()).also(::cancel))
            PhoneChange.Kind.SET_TIMER -> {
                startSystemTimer(f.seconds?.takeIf { it in 5..86_400 } ?: throw PhoneAlarmError.NotFound(), f.label)
                PhoneAlarmApplyResult(note = SYSTEM_TIMER_APPLIED_NOTE)
            }
            PhoneChange.Kind.SET_ALARM -> {
                if (!canScheduleExactAlarms) throw PhoneAlarmError.Denied()
                val id = UUID.randomUUID().toString().lowercase(Locale.ROOT)
                val record = when {
                    f.atMillis != null -> {
                        if (f.atMillis <= nowMs) throw PhoneAlarmError.Past()
                        PhoneAlarmRecord(id, "alarm", f.label, f.atMillis)
                    }
                    f.time != null -> {
                        val next = PhoneAlarmSources.nextRing(f.time, f.repeats, nowMs, zoneId()) ?: throw PhoneAlarmError.NotFound()
                        PhoneAlarmRecord(id, "alarm", f.label, next, f.time.hour, f.time.minute, f.repeats)
                    }
                    else -> throw PhoneAlarmError.NotFound()
                }
                PhoneAlarmApplyResult(itemId = scheduleRecord(record))
            }
            else -> throw PhoneAlarmError.NotFound()
        }
    }

    private fun startSystemTimer(seconds: Int, label: String?) {
        // Android 10+ silently blocks startActivity() from background processes without throwing.
        if (!isForeground()) throw PhoneAlarmError.NotOnScreen()
        val intent = setTimerIntent(seconds, label)
        if (!resolveIntent(intent)) throw PhoneAlarmError.NoClockApp()
        try {
            startIntent(intent)
        } catch (_: ActivityNotFoundException) {
            throw PhoneAlarmError.NoClockApp()
        } catch (_: Exception) {
            throw PhoneAlarmError.SystemTimerFailed()
        }
    }

    private fun scheduleRecord(record: PhoneAlarmRecord, nowMs: Long = System.currentTimeMillis()): String {
        val am = alarmManager ?: throw PhoneAlarmError.Unavailable()
        try {
            schedulePlatformAlarm(am, record)
        } catch (_: SecurityException) {
            throw PhoneAlarmError.Denied()
        }
        synchronized(lock) {
            val active = PhoneAlarmRecord.loadAll(storage)
                .filter { it.id != record.id && (it.isRepeating || it.state == PhoneAlarmRecord.STATE_ALERTING || it.firesAtMs > nowMs) }
            PhoneAlarmRecord.saveAll(storage, active + record)
        }
        return record.id
    }

    override fun cancel(id: String) {
        val target = id.lowercase(Locale.ROOT)
        val removed = synchronized(lock) {
            val records = PhoneAlarmRecord.loadAll(storage)
            if (records.none { it.id == target }) return@synchronized false
            PhoneAlarmRecord.saveAll(storage, records.filter { it.id != target })
            true
        }
        if (!removed) throw PhoneAlarmError.NotFound()
        cancelPlatformAlarm(target)
        NotificationManagerCompat.from(context).cancel(notificationIdFor(target))
    }

    private fun cancelPlatformAlarm(id: String) {
        val existing = PendingIntent.getBroadcast(
            context,
            requestCodeFor(id, 1),
            Intent(context, ConduitAlarmReceiver::class.java).apply { action = ConduitAlarmReceiver.ACTION_FIRE },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            alarmManager?.cancel(existing)
            existing.cancel()
        }
    }

    /** Re-registers active Conduit alarms after reboot, permission grant, or timezone change. */
    fun rescheduleAll(nowMs: Long = System.currentTimeMillis()) {
        val am = alarmManager ?: return
        if (!canScheduleExactAlarms) return
        val zone = zoneId()
        synchronized(lock) {
            val kept = rescheduleRecords(PhoneAlarmRecord.loadAll(storage), nowMs, zone)
            kept.forEach { record -> runCatching { schedulePlatformAlarm(am, record) } }
            PhoneAlarmRecord.saveAll(storage, kept)
        }
    }

    internal fun onAlarmFired(alarmId: String, nowMs: Long = System.currentTimeMillis()): PhoneAlarmRecord? {
        val id = alarmId.lowercase(Locale.ROOT)
        val zone = zoneId()
        return synchronized(lock) {
            val records = PhoneAlarmRecord.loadAll(storage)
            val record = records.firstOrNull { it.id == id } ?: return@synchronized null
            val next = record.nextRepeatingMs(maxOf(nowMs, record.firesAtMs), zone)
            val updated = if (next != null) {
                record.copy(firesAtMs = next, state = PhoneAlarmRecord.STATE_SCHEDULED).also { rescheduled ->
                    alarmManager?.takeIf { canScheduleExactAlarms }?.let { runCatching { schedulePlatformAlarm(it, rescheduled) } }
                }
            } else {
                record.copy(state = PhoneAlarmRecord.STATE_ALERTING)
            }
            PhoneAlarmRecord.saveAll(storage, records.map { if (it.id == id) updated else it })
            record
        }
    }

    internal fun onAlarmStopped(alarmId: String) {
        val id = alarmId.lowercase(Locale.ROOT)
        NotificationManagerCompat.from(context).cancel(notificationIdFor(id))
        synchronized(lock) {
            val records = PhoneAlarmRecord.loadAll(storage)
            val target = records.firstOrNull { it.id == id } ?: return
            val next = if (target.isRepeating) {
                records.map { if (it.id == id) it.copy(state = PhoneAlarmRecord.STATE_SCHEDULED) else it }
            } else {
                records.filter { it.id != id }
            }
            PhoneAlarmRecord.saveAll(storage, next)
        }
    }

    private fun PhoneAlarmRecord.nextRepeatingMs(nowMs: Long, zone: ZoneId): Long? =
        if (isRepeating) PhoneAlarmSources.nextRing(PhoneClockTime(hour!!, minute!!), repeats, nowMs, zone) else null

    private fun schedulePlatformAlarm(am: AlarmManager, record: PhoneAlarmRecord) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) throw PhoneAlarmError.Denied()
        am.setAlarmClock(
            AlarmManager.AlarmClockInfo(record.firesAtMs, openAppPendingIntent(context, record.id, 0)),
            alarmBroadcastIntent(context, record.id, 1, ConduitAlarmReceiver.ACTION_FIRE, record.label, record.kind),
        )
    }

    companion object {
        const val CHANNEL_ALARMS = "conduit-phone-alarms"
        internal const val SYSTEM_TIMER_APPLIED_NOTE =
            "Started in the Android Clock app. Android doesn't let Conduit read or cancel system timers."
        private const val PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        fun setTimerIntent(seconds: Int, label: String?): Intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            label?.takeIf { it.isNotBlank() }?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun showTimersIntent(): Intent = Intent(AlarmClock.ACTION_SHOW_TIMERS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun requestCodeFor(id: String, salt: Int): Int = ((id.hashCode() * 31) + salt) and 0x7fffffff
        fun notificationIdFor(id: String): Int = ("alarm|$id").hashCode() and 0x7fffffff

        internal fun rescheduleRecords(records: List<PhoneAlarmRecord>, nowMs: Long, zone: ZoneId): List<PhoneAlarmRecord> =
            records.mapNotNull { record ->
                when {
                    record.isRepeating -> PhoneAlarmSources.nextRing(
                        PhoneClockTime(record.hour!!, record.minute!!),
                        record.repeats,
                        nowMs,
                        zone,
                    )?.let { record.copy(firesAtMs = it, state = PhoneAlarmRecord.STATE_SCHEDULED) }
                        ?: record.takeIf { it.firesAtMs > nowMs }
                    record.firesAtMs > nowMs -> record
                    else -> null
                }
            }

        internal fun openAppPendingIntent(context: Context, id: String, salt: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                requestCodeFor(id, salt),
                Intent(context, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP },
                PI_FLAGS,
            )

        internal fun alarmBroadcastIntent(
            context: Context,
            id: String,
            salt: Int,
            action: String,
            label: String? = null,
            kind: String = "alarm",
        ): PendingIntent = PendingIntent.getBroadcast(
            context,
            requestCodeFor(id, salt),
            Intent(context, ConduitAlarmReceiver::class.java).apply {
                this.action = action
                putExtra(ConduitAlarmReceiver.EXTRA_ALARM_ID, id)
                putExtra(ConduitAlarmReceiver.EXTRA_KIND, kind)
                label?.let { putExtra(ConduitAlarmReceiver.EXTRA_LABEL, it) }
            },
            PI_FLAGS,
        )

        fun ensureChannel(context: Context): String {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ALARMS) == null) {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ALARMS, tr("Alarms and timers"), NotificationManager.IMPORTANCE_HIGH).apply {
                        description = tr("Alarms and timers set by Hermes.")
                        setSound(uri, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 600, 400, 600, 400)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setBypassDnd(true)
                    },
                )
            }
            return CHANNEL_ALARMS
        }
    }
}

/** Non-exported receiver for Conduit-owned alarms and timers firing or being stopped. */
class ConduitAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val id = intent.getStringExtra(EXTRA_ALARM_ID)?.lowercase(Locale.ROOT) ?: return
        val app = context.applicationContext as? ConduitApp
        val source = app?.phoneSyncController?.alarmSource
        when (action) {
            ACTION_FIRE -> {
                val record = source?.onAlarmFired(id)
                if (source != null && record == null) return
                val kind = record?.kind ?: intent.getStringExtra(EXTRA_KIND) ?: "alarm"
                val title = record?.label?.takeIf { it.isNotBlank() }
                    ?: intent.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() }
                    ?: if (kind == "timer") tr("Timer") else tr("Alarm")
                postAlarmNotification(context, id, title, kind)
                app?.phoneSyncController?.onAlarmsChanged()
            }
            ACTION_STOP -> {
                source?.onAlarmStopped(id) ?: NotificationManagerCompat.from(context).cancel(AndroidPhoneAlarmSource.notificationIdFor(id))
                app?.phoneSyncController?.onAlarmsChanged()
            }
        }
    }

    private fun postAlarmNotification(context: Context, id: String, title: String, kind: String) {
        val stop = AndroidPhoneAlarmSource.alarmBroadcastIntent(context, id, 2, ACTION_STOP)
        val open = AndroidPhoneAlarmSource.openAppPendingIntent(context, id, 3)
        val notification = NotificationCompat.Builder(context, AndroidPhoneAlarmSource.ensureChannel(context))
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(title)
            .setContentText(if (kind == "timer") tr("Timer") else tr("Alarm"))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(stop)
            .setFullScreenIntent(open, true)
            .addAction(0, tr("Stop"), stop)
            .setDeleteIntent(stop)
            .build().apply { flags = flags or Notification.FLAG_INSISTENT }
        try {
            NotificationManagerCompat.from(context).notify(AndroidPhoneAlarmSource.notificationIdFor(id), notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted.
        }
    }

    companion object {
        const val ACTION_FIRE = "app.conduit.android.phone.ALARM_FIRE"
        const val ACTION_STOP = "app.conduit.android.phone.ALARM_STOP"
        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_LABEL = "label"
        const val EXTRA_KIND = "kind"
    }
}
