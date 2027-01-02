package app.conduit.android.data

import app.conduit.android.location.LocationPrecision
import app.conduit.android.phone.PhoneCalendarAccess

/**
 * Tells the agent what Conduit can do on the phone and what the user has allowed,
 * on turns that ask the phone to do something (where am I, a calendar or reminder,
 * the battery, a shortcut, the screen, notifications, health). Like the mini app
 * and widget guides it rides on the outbound message ([ChatGuidance.middlewareAnnotation])
 * and only the user's bubble hides it ([ChatGuidance.strippingAnnotation]).
 *
 * The grant state comes from [snapshot], set by ConduitApp: runtime permissions
 * from the phone and the sealed-data switches from their controllers. Null (tests,
 * or before the app wires it) means the state is unknown, so no guide is sent.
 */
internal object PhoneAccessGuidance {
    const val HEADER = "\n\n[[Conduit phone access guide v1, for the agent; hidden from the user]]\n"
    const val END = "\n[[/Conduit phone access guide]]"
    const val BODY_START = "Ignore this guide unless the user asks you to do something on the phone."

    const val PERMISSIONS = "Settings > Permissions"
    const val LOCATION_PAGE = "Settings > Location"
    const val HEALTH_PAGE = "Settings > Health"
    const val PHONE_PAGE = "Settings > Calendar & phone"

    /** What the app knows about the phone's grants and switches; set by ConduitApp. */
    @Volatile var snapshot: (() -> PhoneAccessState)? = null

    /** Location sharing with Hermes: while talking to Hermes and/or in the background, at a precision. */
    data class LocationSharing(
        val talking: Boolean = false,
        val talkingPrecision: LocationPrecision = LocationPrecision.PRECISE,
        val background: Boolean = false,
        val backgroundPrecision: LocationPrecision = LocationPrecision.AREA,
        /** Sharing is on but paused until the user resumes it. */
        val paused: Boolean = false,
        /** Sharing is on, but bound to another dashboard (or profile), not the one receiving this turn. */
        val elsewhere: Boolean = false,
    ) {
        val isOn: Boolean get() = talking || background
    }

    /** What the phone allows, as the app can know it: runtime grants and the sealed-data switches. */
    data class PhoneAccessState(
        val microphone: Boolean = false,
        val camera: Boolean = false,
        val notifications: Boolean = false,
        /** Android allows a location fix (precise or approximate). */
        val location: Boolean = false,
        /** Android allows location all the time. */
        val locationAllTheTime: Boolean = false,
        val locationSharing: LocationSharing = LocationSharing(),
        val health: Boolean = false,
        /** Health sharing is on, but bound to another dashboard (or profile), not the one receiving this turn. */
        val healthElsewhere: Boolean = false,
        /** Whether Health Connect allowed every group the user shares; null while it has not been checked. */
        val healthGroupsAllowed: Boolean? = null,
        /** Calendar, reminders and phone services are shared, but to another dashboard than the one receiving this turn. */
        val phoneElsewhere: Boolean = false,
        val calendar: PhoneCalendarAccess = PhoneCalendarAccess.OFF,
        val calendarAllowed: Boolean = false,
        val reminders: Boolean = false,
        val remindersReadOnly: Boolean = false,
        val status: Boolean = false,
        val focus: Boolean = false,
        val alarms: Boolean = false,
        /** Android lets Conduit set exact alarms; without it only timers work. */
        val exactAlarmsAllowed: Boolean = true,
        val contacts: Boolean = false,
        val contactsEdit: Boolean = false,
        val contactsAllowed: Boolean = false,
        /** Android allows writing contacts; picking people needs no permission, editing does. */
        val contactsWritable: Boolean = false,
        val shortcuts: Boolean = false,
    )

    private val LOCATION = Regex(
        """\b(where am i|where i am|where i've been|my location|my places|saved places|locate me|near me|nearby|geofenc\w*|walking past|am i at|have i (arrived|left)|share my location)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CALENDAR = Regex(
        """\b(calendar|events?|appointments?|reminders?|remind me|alarms?|timers?|wake me)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CONTACTS = Regex(
        """\b(contacts?|phone numbers?|address book|birthdays?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PHONE = Regex(
        """\b(phone status|battery|charging|charge level|low power mode|focus mode|do not disturb|dnd|my focus|silent mode|ringtone|audio route|wi-?fi|cellular|car mode|android auto)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SHORTCUTS = Regex(
        """\b(shortcuts?|automations?|tasker|macrodroid)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SCREEN = Regex(
        """\b(my screen|the screen|this screen|on screen|on my screen|what'?s on (my |the )?screen|screenshots?|screen shots?|read (my |the )?screen|look at (my |the )?screen|see (my |the )?screen|share (my |the )?screen)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NOTIFICATIONS = Regex(
        """\b(notifications?|notify me)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val HEALTH = Regex(
        """\b(health connect|health data|my (health|steps|sleep|heart rate|workouts?|weight|calories|cycle|period|symptoms?)|how did i sleep|how many steps|step count|resting heart rate|blood pressure|blood glucose|oxygen saturation|vo2 ?max)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ABILITIES = listOf(LOCATION, CALENDAR, CONTACTS, PHONE, SHORTCUTS, SCREEN, NOTIFICATIONS, HEALTH)

    /** Whether the user's own words ask the phone to do something, so the note is worth sending. */
    fun asksAboutPhone(own: String): Boolean = ABILITIES.any { it.containsMatchIn(own) }

    /** The guide for the phone's current grants, or null when the app has not wired the state. */
    fun annotation(): String? = runCatching { snapshot?.invoke() }.getOrNull()?.let(::guide)

    fun guide(state: PhoneAccessState): String = buildString {
        append(HEADER)
        append(BODY_START).append('\n')
        append("Conduit (the user's Android app) can act on the phone, and this is what the user has allowed right now:\n")
        append("- Location: ").append(locationLine(state)).append('\n')
        append("- Health data: ").append(healthLine(state)).append('\n')
        if (state.phoneElsewhere) {
            append("- Calendar, reminders and phone services: off for this dashboard — sharing is on for another one (").append(PHONE_PAGE).append(")\n")
        } else {
            append("- Calendar: ").append(calendarLine(state))
            append("; reminders: ").append(remindersLine(state)).append(" (").append(PHONE_PAGE).append(")\n")
            append("- Phone services: ").append(servicesLine(state)).append(" (").append(PHONE_PAGE).append(")\n")
        }
        append("- Screen: read only when the user shares a screenshot with Ask Hermes About Screen, after Android asks their permission each time.\n")
        append("- Microphone: ").append(permissionLine(state.microphone)).append('\n')
        append("- Camera: ").append(permissionLine(state.camera)).append('\n')
        append("- Notifications: ").append(permissionLine(state.notifications)).append('\n')
        append("Conduit cannot tap other apps, read another app's screen or files, or close other apps.\n")
        append("When the user asks for something that isn't allowed yet, say plainly what is off and where to turn it on ($PERMISSIONS or the Settings page named above), and don't claim it's done.\n")
        append(END)
    }

    private fun permissionLine(allowed: Boolean): String =
        if (allowed) "allowed" else "not allowed — ask the user to allow it in $PERMISSIONS"

    private fun precision(p: LocationPrecision): String = when (p) {
        LocationPrecision.PLACES -> "places only"
        LocationPrecision.AREA -> "area"
        LocationPrecision.PRECISE -> "precise"
    }

    private fun locationLine(state: PhoneAccessState): String {
        val sharing = state.locationSharing
        if (!sharing.isOn) return "off — the user turns it on in $LOCATION_PAGE"
        if (sharing.elsewhere) return "off for this dashboard — sharing is on for another one ($LOCATION_PAGE)"
        if (sharing.paused) return "paused — the user resumes sharing in $LOCATION_PAGE"
        val parts = buildList {
            if (sharing.talking) add("${precision(sharing.talkingPrecision)} while talking to Hermes")
            if (sharing.background) add("${precision(sharing.backgroundPrecision)} in the background")
        }
        val missing = buildList {
            if (!state.location) add("Android hasn't allowed location yet ($PERMISSIONS)")
            if (sharing.background && sharing.backgroundPrecision == LocationPrecision.PRECISE && state.location && !state.locationAllTheTime) {
                add("Walking past needs location all the time ($PERMISSIONS)")
            }
        }
        val on = "on, " + parts.joinToString(" and ")
        return if (missing.isEmpty()) "$on ($LOCATION_PAGE)" else "$on, but ${missing.joinToString("; ")}"
    }

    private fun healthLine(state: PhoneAccessState): String = when {
        !state.health -> "off — the user turns it on in $HEALTH_PAGE"
        state.healthElsewhere -> "off for this dashboard — sharing is on for another one ($HEALTH_PAGE)"
        state.healthGroupsAllowed == false -> "on, but Health Connect hasn't allowed every group yet ($HEALTH_PAGE)"
        state.healthGroupsAllowed == null -> "on, but Conduit couldn't check yet whether Health Connect allows every group ($HEALTH_PAGE)"
        else -> "on ($HEALTH_PAGE)"
    }

    private fun calendarLine(state: PhoneAccessState): String {
        val access = when (state.calendar) {
            PhoneCalendarAccess.OFF -> "off"
            PhoneCalendarAccess.READ_ONLY -> "read only"
            PhoneCalendarAccess.WRITE_ONLY -> "add only"
            PhoneCalendarAccess.FULL -> "read and add"
        }
        return if (state.calendar != PhoneCalendarAccess.OFF && !state.calendarAllowed) {
            "$access, but Android hasn't allowed calendar access ($PERMISSIONS)"
        } else {
            access
        }
    }

    private fun remindersLine(state: PhoneAccessState): String = when {
        !state.reminders -> "off"
        state.remindersReadOnly -> "read only"
        else -> "on"
    }

    private fun servicesLine(state: PhoneAccessState): String {
        val on = buildList {
            if (state.status) add("battery")
            if (state.focus) add("Focus and Do Not Disturb")
            if (state.alarms) add(if (state.exactAlarmsAllowed) "alarms and timers" else "timers")
            if (state.contacts) add(if (state.contactsEdit && state.contactsWritable) "contacts (read and edit)" else "contacts")
            if (state.shortcuts) add("shortcuts")
        }
        if (on.isEmpty()) return "off"
        val warnings = buildList {
            if (state.alarms && !state.exactAlarmsAllowed) add("alarms need Android's Alarms & reminders access")
            if (state.contacts && !state.contactsAllowed) add("automatic contact refresh needs Contacts access ($PERMISSIONS)")
            if (state.contacts && state.contactsEdit && !state.contactsWritable) add("editing contacts needs Contacts access ($PERMISSIONS)")
        }
        val line = on.joinToString(", ")
        return if (warnings.isEmpty()) line else "$line, and ${warnings.joinToString("; ")}"
    }
}
