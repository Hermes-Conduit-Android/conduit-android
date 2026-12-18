package app.conduit.android.launch

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import app.conduit.android.MainActivity
import app.conduit.android.R
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SendToHermesActionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() = SendToHermesActionTestHooks.reset()

    private fun withAction(
        intent: Intent,
        counter: CountingBackend = CountingBackend(),
        locked: Boolean = false,
        block: (ConduitActionActivity, CountingBackend) -> Unit,
    ) {
        SendToHermesActionTestHooks.apply {
            backend = counter.backend()
            signedIn = true
            this.locked = locked
        }
        val controller = Robolectric.buildActivity(ConduitActionActivity::class.java, intent).setup()
        shadowOf(Looper.getMainLooper()).idle()
        try {
            block(controller.get(), counter)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun manifestRegistersShortcutsMetadataAndActionEntryPoint() {
        val main = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), PackageManager.GET_META_DATA)
        assertEquals(R.xml.shortcuts, main.metaData?.getInt("android.app.shortcuts"))

        val actionInfo = context.packageManager.getActivityInfo(ComponentName(context, ConduitActionActivity::class.java), PackageManager.GET_META_DATA)
        assertTrue(actionInfo.exported)
        assertTrue(actionInfo.name.endsWith("ConduitActionActivity"))

        val resolved = context.packageManager.resolveActivity(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES).setPackage(context.packageName),
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        assertNotNull(resolved)
        assertEquals(ConduitActionActivity::class.java.name, resolved!!.activityInfo.name)
    }

    @Test
    fun shortcutsXmlDeclaresCreateMessageCapabilityAndParameters() {
        val parser = context.resources.getXml(R.xml.shortcuts)
        var capabilityFound = false
        var inCapability = false
        var action: String? = null
        var targetPackage: String? = null
        var targetClass: String? = null
        val parameterNames = mutableListOf<String>()
        val parameterKeys = mutableListOf<String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val name = parser.getAttributeValue(ANDROID_NS, "name")
                when (parser.name) {
                    "capability" -> {
                        inCapability = name == "actions.intent.CREATE_MESSAGE"
                        if (inCapability) capabilityFound = true
                    }
                    "intent" -> if (inCapability) {
                        action = parser.getAttributeValue(ANDROID_NS, "action")
                        targetPackage = parser.getAttributeValue(ANDROID_NS, "targetPackage")
                        targetClass = parser.getAttributeValue(ANDROID_NS, "targetClass")
                    }
                    "parameter" -> if (inCapability) {
                        name?.let(parameterNames::add)
                        parser.getAttributeValue(ANDROID_NS, "key")?.let(parameterKeys::add)
                    }
                }
            } else if (event == XmlPullParser.END_TAG && parser.name == "capability") {
                inCapability = false
            }
            event = parser.next()
        }
        assertTrue("shortcuts.xml must declare an actions.intent.CREATE_MESSAGE capability", capabilityFound)
        assertEquals(SendToHermesAction.ACTION_SEND_TO_HERMES, action)
        assertEquals(context.packageName, targetPackage)
        assertEquals(ConduitActionActivity::class.java.name, targetClass)
        assertEquals(listOf("message.text", "message.recipient.name"), parameterNames)
        assertEquals(listOf(Intent.EXTRA_TEXT, "recipient"), parameterKeys)
    }

    @Test
    fun externalActionDoesNotSendWithoutExplicitConfirmation() {
        val intent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Hello Hermes")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, false)
            .putExtra(SendToHermesAction.EXTRA_CHAT_NAME, "Notes")
            .putExtra(SendToHermesAction.EXTRA_PROFILE, "work")
        withAction(intent) { activity, counter ->
            assertTrue(activity.uiState is ActionUiState.Confirm)
            assertEquals(0, counter.connects)
            assertEquals(0, counter.submits)
            assertFalse(activity.isFinishing)

            // Only the explicit confirmation tap runs the sender.
            activity.confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, counter.connects)
            assertEquals(1, counter.submits)
            assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            val result = shadowOf(activity).resultIntent
            assertNotNull(result)
            assertEquals("Sent to Hermes.", result!!.getStringExtra(SendToHermesAction.EXTRA_REPLY_TEXT))
            assertEquals("sent", result.getStringExtra(SendToHermesAction.EXTRA_OUTCOME))
        }
    }

    @Test
    fun blankTextShowsAnErrorAndNeverSends() {
        val intent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "   ")
        withAction(intent) { activity, counter ->
            assertTrue(activity.uiState is ActionUiState.Error)
            assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
            assertNotNull(shadowOf(activity).resultIntent?.getStringExtra(SendToHermesAction.EXTRA_ERROR))
            activity.confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, counter.connects)
            assertEquals(0, counter.submits)
        }
    }

    @Test
    fun lockedAppLockNeverConfirmSends() {
        val intent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Hello")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, false)
        withAction(intent, locked = true) { activity, counter ->
            assertTrue(activity.uiState is ActionUiState.Unlock)
            activity.confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, counter.connects)
            assertEquals(0, counter.submits)
        }
        // Even if App Lock engages while Confirm is on screen, Send refuses and locks.
        withAction(intent, locked = false) { activity, counter ->
            assertTrue(activity.uiState is ActionUiState.Confirm)
            SendToHermesActionTestHooks.locked = true
            activity.confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.uiState is ActionUiState.Unlock)
            assertEquals(0, counter.connects)
            assertEquals(0, counter.submits)
        }
    }

    @Test
    fun intentExtrasAreParsedAndSanitized() {
        val request = SendToHermesAction.readRequest(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES)
                .putExtra(Intent.EXTRA_TEXT, "  Hello  ")
                .putExtra(SendToHermesAction.EXTRA_CHAT_NAME, "  Notes  ")
                .putExtra(SendToHermesAction.EXTRA_PROFILE, "  work  ")
                .putExtra(SendToHermesAction.EXTRA_NEW_CHAT_TITLE, "t".repeat(100))
                .putExtra(SendToHermesAction.EXTRA_DASHBOARD_ID, "AAAAAAAA-0000-4000-8000-000000000001"),
        )
        assertEquals("  Hello  ", request.text)
        assertEquals("Notes", request.chatName)
        assertEquals("work", request.profile)
        assertEquals(80, request.newChatTitle?.length)
        assertTrue(request.waitsForAnswer)
        assertEquals("aaaaaaaa-0000-4000-8000-000000000001", request.onlyOnDashboard)
        assertNull(request.chat)

        val appAction = SendToHermesAction.readRequest(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES)
                .putExtra(SendToHermesAction.EXTRA_MESSAGE, "via App Actions")
                .putExtra(SendToHermesAction.EXTRA_RECIPIENT, "  Daily  ")
                .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, false),
        )
        assertEquals("via App Actions", appAction.text)
        assertEquals("Daily", appAction.chatName)
        assertFalse(appAction.waitsForAnswer)
        assertNull(appAction.profile)

        val picked = SendToHermesAction.readRequest(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES)
                .putExtra(Intent.EXTRA_TEXT, "picked")
                .putExtra(SendToHermesAction.EXTRA_DASHBOARD_ID, "not-a-uuid")
                .putExtra(SendToHermesAction.EXTRA_CHAT_SESSION_ID, " stored-1 ")
                .putExtra(SendToHermesAction.EXTRA_CHAT_SCOPE_PROFILE, "work")
                .putExtra(SendToHermesAction.EXTRA_CHAT_KIND, "dashboard")
                .putExtra(SendToHermesAction.EXTRA_CHAT_TITLE, "Trip"),
        )
        assertNull(picked.onlyOnDashboard)
        val pickedChat = picked.chat
        assertNotNull(pickedChat)
        assertEquals("stored-1", pickedChat!!.reference.sessionId)
        assertEquals("work", pickedChat.reference.scopeProfile)
        assertEquals("Trip", pickedChat.title)
        assertNull(pickedChat.reference.botName)

        val malformedPick = SendToHermesAction.readRequest(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES)
                .putExtra(Intent.EXTRA_TEXT, "bad pick")
                .putExtra(SendToHermesAction.EXTRA_CHAT_KIND, "nonsense")
                .putExtra(SendToHermesAction.EXTRA_CHAT_SESSION_ID, "s")
                .putExtra(SendToHermesAction.EXTRA_CHAT_SCOPE_PROFILE, "work"),
        )
        assertNull(malformedPick.chat)

        // Wrong extra types and unparcelable bundles must never crash the entry point.
        val wrongTypes = SendToHermesAction.readRequest(
            Intent(SendToHermesAction.ACTION_SEND_TO_HERMES)
                .putExtra(Intent.EXTRA_TEXT, 42)
                .putExtra(SendToHermesAction.EXTRA_MESSAGE, "fallback")
                .putExtra(SendToHermesAction.EXTRA_PROFILE, 123)
                .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, "not-a-bool")
                .putExtra(SendToHermesAction.EXTRA_DASHBOARD_ID, Bundle()),
        )
        assertEquals("fallback", wrongTypes.text)
        assertNull(wrongTypes.profile)
        assertTrue(wrongTypes.waitsForAnswer)
        assertNull(wrongTypes.onlyOnDashboard)

        val hostileIntent = object : Intent(SendToHermesAction.ACTION_SEND_TO_HERMES) {
            override fun getStringExtra(name: String?): String = throw BadParcelableException("hostile")
            override fun getCharSequenceExtra(name: String?): CharSequence = throw BadParcelableException("hostile")
            override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean = throw BadParcelableException("hostile")
        }
        val hostile = SendToHermesAction.readRequest(hostileIntent)
        assertEquals("", hostile.text)
        assertTrue(hostile.waitsForAnswer)
        assertNull(hostile.chat)
    }

    @Test
    fun onNewIntentUpdatesConfirmAndRecreatePreservesCompletedResult() {
        val first = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "First")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, false)
        val second = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Second")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, false)
        val counter = CountingBackend()
        SendToHermesActionTestHooks.apply {
            backend = counter.backend()
            signedIn = true
            locked = false
        }
        val controller = Robolectric.buildActivity(ConduitActionActivity::class.java, first).setup()
        shadowOf(Looper.getMainLooper()).idle()
        try {
            controller.newIntent(second)
            shadowOf(Looper.getMainLooper()).idle()
            val confirm = controller.get().uiState as ActionUiState.Confirm
            assertEquals("Second", confirm.request.text)
            assertEquals(0, counter.submits)

            controller.get().confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, counter.submits)
            assertEquals(Activity.RESULT_OK, shadowOf(controller.get()).resultCode)

            val saved = Bundle()
            controller.saveInstanceState(saved)
            controller.pause().stop().destroy()

            val recreated = Robolectric.buildActivity(ConduitActionActivity::class.java, second).setup(saved)
            shadowOf(Looper.getMainLooper()).idle()
            try {
                val resultState = recreated.get().uiState as ActionUiState.Result
                assertEquals("Sent to Hermes.", resultState.text)
                assertEquals(Activity.RESULT_OK, shadowOf(recreated.get()).resultCode)
                assertEquals("sent", shadowOf(recreated.get()).resultIntent?.getStringExtra(SendToHermesAction.EXTRA_OUTCOME))
                assertEquals(1, counter.submits)
            } finally {
                recreated.pause().stop().destroy()
            }
        } finally {
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun recreateDuringSendingSurvivesRotationWithoutDoubleSending() {
        val intent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Wait for reply")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, true)
        val pendingReply = CompletableDeferred<ShortcutReply>()
        var submits = 0
        SendToHermesActionTestHooks.apply {
            backend = ShortcutSendBackend(
                connect = { true },
                activeProfile = { "default" },
                createChat = { profile, title -> ShortcutChatTarget("run-1", "stored-1", title, profile) },
                resumeChat = { "run-1" },
                reopenChat = { "run-1" },
                submit = { _, _, _ -> submits++; PromptSubmissionOutcome.Accepted },
                liveSessions = { emptyList() },
                latestReply = { pendingReply.await() },
                sleep = {},
                now = { 1_000_000L },
            )
            signedIn = true
            locked = false
        }
        // The Sending screen shows ConduitLiveDot, an infinite pulse animation. With animations on,
        // ShadowLooper.idle() never drains the Choreographer frame queue and Robolectric's
        // ShadowTrace queue grows until the test JVM runs out of heap. Reduce Motion (animator
        // scale 0) renders the dot statically, exactly like a device with animations turned off.
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val controller = Robolectric.buildActivity(ConduitActionActivity::class.java, intent).setup()
        shadowOf(Looper.getMainLooper()).idle()
        try {
            controller.get().confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, submits)
            assertEquals(ActionUiState.Sending, controller.get().uiState)

            controller.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ActionUiState.Sending, controller.get().uiState)

            // Confirming again after rotation must be ignored while the original send is in flight.
            controller.get().confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, submits)

            pendingReply.complete(ShortcutReply("Done after rotate"))
            shadowOf(Looper.getMainLooper()).idle()
            val resultState = controller.get().uiState as ActionUiState.Result
            assertEquals("Done after rotate", resultState.text)
            assertEquals("answered", resultState.outcomeKey)
            assertEquals(Activity.RESULT_OK, shadowOf(controller.get()).resultCode)
            assertEquals("Done after rotate", shadowOf(controller.get()).resultIntent?.getStringExtra(SendToHermesAction.EXTRA_REPLY_TEXT))
            assertEquals(1, submits)
        } finally {
            if (!pendingReply.isCompleted) pendingReply.cancel()
            if (!controller.get().isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun processDeathDuringSendingDoesNotReturnToConfirm() {
        val intent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "In flight")
            .putExtra(SendToHermesAction.EXTRA_WAIT_FOR_ANSWER, true)
        val pendingReply = CompletableDeferred<ShortcutReply>()
        var submits = 0
        SendToHermesActionTestHooks.apply {
            backend = ShortcutSendBackend(
                connect = { true },
                activeProfile = { "default" },
                createChat = { profile, title -> ShortcutChatTarget("run-1", "stored-1", title, profile) },
                resumeChat = { "run-1" },
                reopenChat = { "run-1" },
                submit = { _, _, _ -> submits++; PromptSubmissionOutcome.Accepted },
                liveSessions = { emptyList() },
                latestReply = { pendingReply.await() },
                sleep = {},
                now = { 1_000_000L },
            )
            signedIn = true
            locked = false
        }
        // The Sending screen shows ConduitLiveDot, an infinite pulse animation. With animations on,
        // ShadowLooper.idle() never drains the Choreographer frame queue and Robolectric's
        // ShadowTrace queue grows until the test JVM runs out of heap. Reduce Motion (animator
        // scale 0) renders the dot statically, exactly like a device with animations turned off.
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val controller = Robolectric.buildActivity(ConduitActionActivity::class.java, intent).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val saved = Bundle()
        try {
            controller.get().confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, submits)
            assertEquals(ActionUiState.Sending, controller.get().uiState)
            controller.saveInstanceState(saved)
        } finally {
            if (!pendingReply.isCompleted) pendingReply.cancel()
            controller.pause().stop().destroy()
        }

        val restored = Robolectric.buildActivity(ConduitActionActivity::class.java, intent).setup(saved)
        shadowOf(Looper.getMainLooper()).idle()
        try {
            assertTrue(restored.get().uiState is ActionUiState.Error)
            restored.get().confirmSend()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, submits)
        } finally {
            restored.pause().stop().destroy()
        }
    }

    @Test
    fun pickedChatDestinationVerifiesTitleOrMarksUnverified() {
        val dashboardIntent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Deploy")
            .putExtra(SendToHermesAction.EXTRA_PROFILE, "personal")
            .putExtra(SendToHermesAction.EXTRA_CHAT_SESSION_ID, "prod-1")
            .putExtra(SendToHermesAction.EXTRA_CHAT_SCOPE_PROFILE, "work")
            .putExtra(SendToHermesAction.EXTRA_CHAT_KIND, "dashboard")
            .putExtra(SendToHermesAction.EXTRA_CHAT_TITLE, "Grocery list")

        SendToHermesActionTestHooks.chatTitleLookup = { "Production ops" }
        withAction(dashboardIntent) { activity, _ ->
            val confirm = activity.uiState as ActionUiState.Confirm
            assertEquals("Production ops", confirm.destination)
            assertFalse(confirm.destinationUnverified)
            assertEquals("work", confirm.profile)
        }

        SendToHermesActionTestHooks.chatTitleLookup = { null }
        withAction(dashboardIntent) { activity, _ ->
            val confirm = activity.uiState as ActionUiState.Confirm
            assertEquals("Unverified: Grocery list", confirm.destination)
            assertTrue(confirm.destinationUnverified)
            assertEquals("work", confirm.profile)
        }

        val untitledIntent = Intent(dashboardIntent).apply { removeExtra(SendToHermesAction.EXTRA_CHAT_TITLE) }
        withAction(untitledIntent) { activity, _ ->
            val confirm = activity.uiState as ActionUiState.Confirm
            assertEquals("Unverified chat", confirm.destination)
            assertTrue(confirm.destinationUnverified)
        }

        val botIntent = Intent(context, ConduitActionActivity::class.java)
            .setAction(SendToHermesAction.ACTION_SEND_TO_HERMES)
            .putExtra(Intent.EXTRA_TEXT, "Status")
            .putExtra(SendToHermesAction.EXTRA_PROFILE, "personal")
            .putExtra(SendToHermesAction.EXTRA_CHAT_SESSION_ID, "bot-session")
            .putExtra(SendToHermesAction.EXTRA_CHAT_SCOPE_PROFILE, "ops-bot")
            .putExtra(SendToHermesAction.EXTRA_CHAT_KIND, "bot")
            .putExtra(SendToHermesAction.EXTRA_CHAT_BOT, "ops-bot")
            .putExtra(SendToHermesAction.EXTRA_CHAT_TITLE, "Grocery list")
        withAction(botIntent) { activity, _ ->
            val confirm = activity.uiState as ActionUiState.Confirm
            assertEquals("ops-bot", confirm.destination)
            assertFalse(confirm.destinationUnverified)
            assertEquals("ops-bot", confirm.profile)
        }
    }

    @Test
    fun labelsAndResultExtrasAreBuiltFromTheOutcome() {
        val request = ShortcutSendRequest(text = "Hello", chatName = "Notes", profile = "work", waitsForAnswer = true)
        assertEquals("Notes", SendToHermesAction.destinationLabel(request))
        assertEquals("work", SendToHermesAction.profileLabel(request, "default"))
        assertEquals("default", SendToHermesAction.profileLabel(request.copy(profile = null), "default"))
        assertEquals("New chat", SendToHermesAction.destinationLabel(request.copy(chatName = null)))
        assertEquals("Card", SendToHermesAction.destinationLabel(request.copy(chatName = null, newChatTitle = "Card")))
        val long = "x".repeat(700)
        assertEquals(long, SendToHermesAction.messagePreview(long))
        val overLimit = "  " + "x".repeat(ShortcutSender.MAXIMUM_TEXT_LENGTH + 5) + "  "
        assertEquals(ShortcutSender.MAXIMUM_TEXT_LENGTH, SendToHermesAction.messagePreview(overLimit).length)
        assertEquals("x".repeat(ShortcutSender.MAXIMUM_TEXT_LENGTH), SendToHermesAction.messagePreview(overLimit))

        val success = SendToHermesAction.successResult(ShortcutSendOutcome.Answered(long))
        assertEquals(long, success.getStringExtra(SendToHermesAction.EXTRA_REPLY_TEXT))
        assertEquals(600, success.getStringExtra(SendToHermesAction.EXTRA_SPOKEN_TEXT)!!.length)
        assertEquals("answered", success.getStringExtra(SendToHermesAction.EXTRA_OUTCOME))

        val error = SendToHermesAction.errorResult("No connection")
        assertEquals("No connection", error.getStringExtra(SendToHermesAction.EXTRA_ERROR))
    }

    private class CountingBackend {
        var connects = 0
        var submits = 0

        fun backend() = ShortcutSendBackend(
            connect = { connects++; true },
            activeProfile = { "default" },
            createChat = { profile, title -> ShortcutChatTarget("run-1", "stored-1", title, profile) },
            resumeChat = { "run-1" },
            reopenChat = { "run-1" },
            submit = { _, _, _ -> submits++; PromptSubmissionOutcome.Accepted },
            liveSessions = { emptyList() },
            latestReply = { null },
            sleep = {},
            now = { 1_000_000L },
        )
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
