package app.conduit.android.data

import app.conduit.android.location.LocationPrecision
import app.conduit.android.phone.PhoneCalendarAccess
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAccessGuidanceTest {
    @After
    fun reset() {
        PhoneAccessGuidance.snapshot = null
    }

    private fun fullState() = PhoneAccessGuidance.PhoneAccessState(
        microphone = true,
        camera = true,
        notifications = true,
        location = true,
        locationAllTheTime = true,
        locationSharing = PhoneAccessGuidance.LocationSharing(
            talking = true,
            talkingPrecision = LocationPrecision.PRECISE,
            background = true,
            backgroundPrecision = LocationPrecision.AREA,
        ),
        health = true,
        healthGroupsAllowed = true,
        calendar = PhoneCalendarAccess.FULL,
        calendarAllowed = true,
        reminders = true,
        status = true,
        focus = true,
        alarms = true,
        contacts = true,
        contactsEdit = true,
        contactsAllowed = true,
        contactsWritable = true,
        shortcuts = true,
    )

    private fun send(text: String, vararg history: ChatMessage) =
        ChatGuidance.middlewareAnnotation(text, "dash", history.toList())

    @Test
    fun asksAboutThePhoneGetTheGuide() {
        PhoneAccessGuidance.snapshot = { fullState() }
        for (ask in listOf(
            "Where am I?",
            "what's on my calendar tomorrow",
            "remind me to call Mum at 5",
            "set an alarm for 7am",
            "start a 10 minute timer",
            "what's my battery",
            "turn on Do Not Disturb",
            "run my Good night shortcut",
            "read my screen",
            "what notifications came in",
            "show me my contacts",
            "how many steps did I walk today",
            "what's my heart rate",
            "what's my phone status?",
        )) {
            val out = send(ask)
            assertNotNull(ask, out)
            assertTrue(ask, out!!.startsWith(ask))
            assertTrue(ask, out.endsWith(PhoneAccessGuidance.END))
            assertTrue(ask, out.contains(PhoneAccessGuidance.HEADER))
        }
    }

    @Test
    fun ordinaryMessagesAreUntouched() {
        PhoneAccessGuidance.snapshot = { fullState() }
        for (text in listOf(
            "how are you?", "what's the weather tomorrow", "write me a poem",
            "summarise my inbox", "help me focus on my essay", "", "   ",
        )) {
            assertNull(text, send(text))
        }
    }

    @Test
    fun quotedWordsAndTaggedNamesDontTrigger() {
        PhoneAccessGuidance.snapshot = { fullState() }
        assertNull(send("> where am I?\njust kidding"))
        assertNull(send("@location-bot good morning"))
        assertNull(send("> what's my battery\nthanks"))
    }

    @Test
    fun neverAddedTwice() {
        PhoneAccessGuidance.snapshot = { fullState() }
        val once = send("where am I?")!!
        assertNull(send(once))
        assertNull(send("where am I? " + once))
    }

    @Test
    fun stripRestoresTheUsersWords() {
        PhoneAccessGuidance.snapshot = { fullState() }
        val ask = "where am I?"
        val out = send(ask)!!
        assertEquals(ask, ChatGuidance.strippingAnnotation(out))
    }

    @Test
    fun textThatOnlyLooksLikeTheGuideIsKept() {
        val mentions = "Explain this:" + PhoneAccessGuidance.HEADER + "Keep this paragraph."
        assertEquals(mentions, ChatGuidance.strippingAnnotation(mentions))
        val userBlock = "Explain this:" + PhoneAccessGuidance.HEADER + "Keep this paragraph." + PhoneAccessGuidance.END
        assertEquals(userBlock, ChatGuidance.strippingAnnotation(userBlock))
        val guide = PhoneAccessGuidance.guide(fullState())
        assertEquals("a" + guide, ChatGuidance.strippingAnnotation("a" + guide + guide))
    }

    @Test
    fun noGuideUntilTheStateIsKnown() {
        assertNull(send("where am I?"))
        PhoneAccessGuidance.snapshot = { error("disk") }
        assertNull(send("where am I?"))
    }

    @Test
    fun aMiniAppOrWidgetRequestGetsThatGuideOnly() {
        PhoneAccessGuidance.snapshot = { fullState() }
        val app = send("make me a timer app for my reminders")!!
        assertTrue(app.endsWith(MiniAppGuidance.END))
        assertFalse(app.contains(PhoneAccessGuidance.HEADER))
        val widget = send("build me a widget showing my battery and steps")!!
        assertTrue(widget.endsWith(AgentWidgetGuidance.END))
        assertFalse(widget.contains(PhoneAccessGuidance.HEADER))
    }

    @Test
    fun theGuideNamesWhatIsAllowedFromAFixedState() {
        PhoneAccessGuidance.snapshot = { fullState() }
        val guide = send("what's my battery?")!!
        for (part in listOf(
            PhoneAccessGuidance.BODY_START,
            "- Location: on, precise while talking to Hermes and area in the background (Settings > Location)",
            "- Health data: on (Settings > Health)",
            "- Calendar: read and add; reminders: on (Settings > Calendar & phone)",
            "- Phone services: battery, Focus and Do Not Disturb, alarms and timers, contacts (read and edit), shortcuts (Settings > Calendar & phone)",
            "- Microphone: allowed",
            "- Camera: allowed",
            "- Notifications: allowed",
            "Ask Hermes About Screen",
            "Conduit cannot tap other apps",
        )) {
            assertTrue(part, guide.contains(part))
        }
    }

    @Test
    fun theGuideNamesWhatIsNotAllowedAndWhereToTurnItOn() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(
                microphone = true,
                camera = false,
                notifications = false,
                location = false,
                locationSharing = PhoneAccessGuidance.LocationSharing(talking = true, talkingPrecision = LocationPrecision.AREA),
                health = false,
                calendar = PhoneCalendarAccess.READ_ONLY,
                calendarAllowed = true,
                reminders = true,
                remindersReadOnly = true,
                status = true,
                alarms = true,
            )
        }
        val guide = send("where am I?")!!
        for (part in listOf(
            "- Location: on, area while talking to Hermes, but Android hasn't allowed location yet (Settings > Permissions)",
            "- Health data: off — the user turns it on in Settings > Health",
            "- Calendar: read only; reminders: read only (Settings > Calendar & phone)",
            "- Phone services: battery, alarms and timers (Settings > Calendar & phone)",
            "- Microphone: allowed",
            "- Camera: not allowed — ask the user to allow it in Settings > Permissions",
            "- Notifications: not allowed — ask the user to allow it in Settings > Permissions",
            "where to turn it on (Settings > Permissions",
        )) {
            assertTrue(part, guide.contains(part))
        }
    }

    @Test
    fun theGuideNamesMissingAndroidPermissions() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(
                location = true,
                locationAllTheTime = false,
                locationSharing = PhoneAccessGuidance.LocationSharing(background = true, backgroundPrecision = LocationPrecision.PRECISE),
                health = true,
                healthGroupsAllowed = false,
                calendar = PhoneCalendarAccess.FULL,
                calendarAllowed = false,
                reminders = true,
                contacts = true,
                contactsEdit = true,
                contactsAllowed = false,
                contactsWritable = false,
            )
        }
        val guide = send("what's my phone status?")!!
        for (part in listOf(
            "- Location: on, precise in the background, but Walking past needs location all the time (Settings > Permissions)",
            "- Health data: on, but Health Connect hasn't allowed every group yet (Settings > Health)",
            "- Calendar: read and add, but Android hasn't allowed calendar access (Settings > Permissions)",
            "- Phone services: contacts, and automatic contact refresh needs Contacts access (Settings > Permissions); editing contacts needs Contacts access (Settings > Permissions)",
        )) {
            assertTrue(part, guide.contains(part))
        }
    }

    @Test
    fun pausedOrOtherDashboardSharingIsNotReportedAsOn() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(
                locationSharing = PhoneAccessGuidance.LocationSharing(talking = true, paused = true),
                health = true,
                healthElsewhere = true,
                healthGroupsAllowed = true,
            )
        }
        val paused = send("where am I?")!!
        assertTrue(paused.contains("- Location: paused — the user resumes sharing in Settings > Location"))
        assertTrue(paused.contains("- Health data: off for this dashboard — sharing is on for another one (Settings > Health)"))

        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(
                locationSharing = PhoneAccessGuidance.LocationSharing(talking = true, elsewhere = true),
            )
        }
        val elsewhere = send("where am I?")!!
        assertTrue(elsewhere.contains("- Location: off for this dashboard — sharing is on for another one (Settings > Location)"))
    }

    @Test
    fun phoneServicesSharedToAnotherDashboardAreNotReportedAsOn() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(
                phoneElsewhere = true,
                calendar = PhoneCalendarAccess.FULL,
                calendarAllowed = true,
                reminders = true,
                status = true,
                focus = true,
                alarms = true,
                contacts = true,
                contactsAllowed = true,
                shortcuts = true,
            )
        }
        val guide = send("what's my battery?")!!
        assertTrue(guide.contains("- Calendar, reminders and phone services: off for this dashboard — sharing is on for another one (Settings > Calendar & phone)"))
        assertFalse(guide.contains("battery,"))
        assertFalse(guide.contains("alarms and timers"))
    }

    @Test
    fun alarmsAreNotReportedAsAvailableWithoutExactAlarmAccess() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(alarms = true, exactAlarmsAllowed = false)
        }
        val guide = send("set an alarm for 7am")!!
        assertTrue(
            guide,
            guide.contains("- Phone services: timers, and alarms need Android's Alarms & reminders access (Settings > Calendar & phone)"),
        )
    }

    @Test
    fun unknownHealthGrantsAreNotReportedAsAllowed() {
        PhoneAccessGuidance.snapshot = {
            PhoneAccessGuidance.PhoneAccessState(health = true, healthGroupsAllowed = null)
        }
        val guide = send("what's my health data?")!!
        assertTrue(guide.contains("- Health data: on, but Conduit couldn't check yet whether Health Connect allows every group (Settings > Health)"))
    }

    @Test
    fun noPermissionConstantAppearsInTheGuideOrTheRefusalMessages() {
        val texts = listOf(
            PhoneAccessGuidance.guide(fullState()),
            PhoneAccessGuidance.guide(PhoneAccessGuidance.PhoneAccessState()),
            PhonePermissionCopy.dictation(),
            PhonePermissionCopy.voice(),
            PhonePermissionCopy.wakePhrase(),
            PhonePermissionCopy.camera(),
            PhonePermissionCopy.scanner(),
            PhonePermissionCopy.notifications(),
            PhonePermissionCopy.contacts(),
            PhonePermissionCopy.calendar(),
            PhonePermissionCopy.location(),
            PhonePermissionCopy.screenCapture(),
            PhonePermissionCopy.health(),
        )
        for (text in texts) {
            for (constant in listOf(
                "android.permission", "RECORD_AUDIO", "POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION",
                "ACCESS_BACKGROUND_LOCATION", "READ_CONTACTS", "WRITE_CONTACTS", "READ_CALENDAR",
                "WRITE_CALENDAR", "health.READ", "Manifest", "MediaProjection", "permission.RECORD_AUDIO",
                "permission.CAMERA", "permission.POST_NOTIFICATIONS",
            )) {
                assertFalse("$constant in: $text", text.contains(constant))
            }
        }
    }

    @Test
    fun refusalMessagesNameThePermissionAndWhereToAllowIt() {
        for (message in listOf(PhonePermissionCopy.dictation(), PhonePermissionCopy.voice(), PhonePermissionCopy.wakePhrase())) {
            assertTrue(message, message.contains("microphone"))
            assertTrue(message, message.contains("Settings > Permissions"))
        }
        for (message in listOf(PhonePermissionCopy.camera(), PhonePermissionCopy.scanner())) {
            assertTrue(message, message.contains("camera"))
            assertTrue(message, message.contains("Settings > Permissions"))
        }
        assertTrue(PhonePermissionCopy.notifications().contains("Notifications"))
        assertTrue(PhonePermissionCopy.notifications().contains("Settings > Permissions"))
        assertTrue(PhonePermissionCopy.contacts().contains("contacts"))
        assertTrue(PhonePermissionCopy.contacts().contains("Settings > Permissions"))
        assertTrue(PhonePermissionCopy.calendar().contains("calendar"))
        assertTrue(PhonePermissionCopy.calendar().contains("Settings > Permissions"))
        assertTrue(PhonePermissionCopy.location().contains("location"))
        assertTrue(PhonePermissionCopy.location().contains("Settings > Permissions"))
        assertTrue(PhonePermissionCopy.screenCapture().contains("Screen capture"))
        assertTrue(PhonePermissionCopy.screenCapture().contains("prompt"))
        assertTrue(PhonePermissionCopy.health().contains("Health Connect"))
        assertTrue(PhonePermissionCopy.health().contains("Settings > Health"))
    }

    @Test
    fun aChatHistoryDoesNotAddTheGuideToUnrelatedText() {
        PhoneAccessGuidance.snapshot = { fullState() }
        val assistant = ChatMessage(id = "1", role = Role.Assistant, text = "Sure, here is a poem.")
        assertNull(send("thanks!", assistant))
        val ask = "what's on my calendar?"
        val out = send(ask, assistant)!!
        assertEquals(ask, ChatGuidance.strippingAnnotation(out))
    }
}
