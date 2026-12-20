package app.conduit.android.messages

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.*
import app.conduit.android.phone.PhonePerson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Checks and opens Android's Notification Access settings for [ConduitNotificationListenerService]. */
object MessageAccess {
    fun isEnabled(context: Context): Boolean = runCatching {
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context.applicationContext)
    }.getOrDefault(false)

    fun openSettings(context: Context): Boolean = runCatching {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

/** Device-local choices for reading and responding to text messages and appointment alerts. */
class MessagePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("conduit_messages", Context.MODE_PRIVATE)

    var handlingMode: MessageHandlingMode
        get() = MessageHandlingMode.of(prefs.getString("handlingMode", null))
        set(v) = prefs.edit().putString("handlingMode", v.key).apply()

    var targetProfile: String?
        get() = prefs.getString("targetProfile", null)?.trim()?.takeIf { it.isNotEmpty() }
        set(v) = prefs.edit().apply {
            if (v.isNullOrBlank()) remove("targetProfile") else putString("targetProfile", v.trim())
        }.apply()

    var includeAppointmentNotifications: Boolean
        get() = prefs.getBoolean("includeAppointmentNotifications", true)
        set(v) = prefs.edit().putBoolean("includeAppointmentNotifications", v).apply()

    var offerInAssistant: Boolean
        get() = prefs.getBoolean("offerInAssistant", true)
        set(v) = prefs.edit().putBoolean("offerInAssistant", v).apply()

    var autoAttachOnIntent: Boolean
        get() = prefs.getBoolean("autoAttachOnIntent", false)
        set(v) = prefs.edit().putBoolean("autoAttachOnIntent", v).apply()

    var autoReplyEnabled: Boolean
        get() = prefs.getBoolean("autoReplyEnabled", false)
        set(v) = prefs.edit().putBoolean("autoReplyEnabled", v).apply()

    var autoReplyTrustedSenders: Set<String>
        get() = prefs.getStringSet("autoReplyTrustedSenders", emptySet()).orEmpty()
            .map(String::trim).filter(String::isNotEmpty).toSet()
        set(v) = prefs.edit()
            .putStringSet("autoReplyTrustedSenders", v.map(String::trim).filter(String::isNotEmpty).toSet())
            .apply()

    companion object {
        fun parseTrustedSenders(raw: String): Set<String> =
            raw.split(',', '\n').map(String::trim).filter(String::isNotEmpty).toSet()

        fun formatTrustedSenders(senders: Set<String>): String =
            senders.sorted().joinToString(", ")
    }
}

/** Reads SMS/RCS/chat and appointment notifications and dispatches replies via native [RemoteInput]. */
class ConduitNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        val app = application as? ConduitApp ?: return
        runCatching { activeNotifications }.getOrNull().orEmpty()
            .sortedBy { it.postTime }
            .forEach { ingest(app, it, forward = false) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val app = application as? ConduitApp ?: return
        sbn?.let { ingest(app, it, forward = true) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.key?.let { (application as? ConduitApp)?.messageBridge?.markNotificationRemoved(it) }
    }

    private fun ingest(app: ConduitApp, sbn: StatusBarNotification, forward: Boolean) {
        if (!app.messageBridge.isSignedIn()) return
        val (raw, replyAction) = runCatching { extractNotification(this, sbn) }.getOrNull() ?: return
        val classified = runCatching {
            MessageFilter.classify(raw, packageName, app.messagePrefs.includeAppointmentNotifications)
        }.getOrNull() ?: return
        val sender: ((String) -> String?)? = replyAction?.let { (pi, ri) ->
            { text -> sendRemoteInput(applicationContext, pi, ri, text) }
        }
        if (app.messageBridge.record(classified, sender) && forward) {
            app.messageBridge.onIncomingMessage(classified)
        }
    }

    companion object {
        internal fun extractNotification(
            context: Context,
            sbn: StatusBarNotification,
        ): Pair<RawNotificationData, Pair<PendingIntent, RemoteInput>?>? {
            val n = sbn.notification ?: return null
            val extras = n.extras ?: Bundle.EMPTY
            val replyAction = (0 until NotificationCompat.getActionCount(n)).firstNotNullOfOrNull { i ->
                val action = NotificationCompat.getAction(n, i) ?: return@firstNotNullOfOrNull null
                val pi = action.actionIntent ?: return@firstNotNullOfOrNull null
                val ri = action.remoteInputs?.firstOrNull { it.allowFreeFormInput } ?: return@firstNotNullOfOrNull null
                pi to ri
            }
            val ms = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
            val latest = ms?.messages?.lastOrNull()
            if (ms != null) {
                // In MessagingStyle, person == null (or matching ms.user) marks the local user's own reply.
                if (latest == null || latest.person == null || isSamePerson(latest.person, ms.user)) return null
            }
            val sender = latest?.person?.name?.toString()?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
            val title = ms?.conversationTitle?.toString()?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            val text = latest?.text?.toString()?.takeIf { it.isNotBlank() }
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
            val history = extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
            if (text != null && history != null && history.any { it?.toString()?.trim() == text.trim() }) return null

            val appLabel = runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
            }.getOrDefault(sbn.packageName)
            val timestamp = latest?.timestamp?.takeIf { it > 0L }
                ?: sbn.postTime.takeIf { it > 0L }
                ?: System.currentTimeMillis()
            val raw = RawNotificationData(
                notificationKey = sbn.key,
                packageName = sbn.packageName,
                appLabel = appLabel,
                sender = sender,
                conversationTitle = title,
                text = text,
                timestampMs = timestamp,
                isOngoing = (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0,
                isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
                hasMessagingStyle = ms != null,
                hasRemoteInput = replyAction != null,
                category = n.category,
            )
            return raw to replyAction
        }

        private fun isSamePerson(a: Person?, b: Person?): Boolean {
            if (a == null || b == null) return false
            if (!a.key.isNullOrBlank() && a.key == b.key) return true
            if (!a.uri.isNullOrBlank() && a.uri == b.uri) return true
            val an = a.name?.toString()?.trim().orEmpty()
            val bn = b.name?.toString()?.trim().orEmpty()
            return an.isNotEmpty() && an.equals(bn, ignoreCase = true)
        }

        private fun sendRemoteInput(context: Context, pi: PendingIntent, ri: RemoteInput, replyText: String): String? {
            val clean = cleanText(replyText).ifEmpty { return tr("Reply text is empty.") }
            return try {
                val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                RemoteInput.addResultsToIntent(arrayOf(ri), intent, Bundle().apply { putCharSequence(ri.resultKey, clean) })
                pi.send(context, 0, intent)
                null
            } catch (_: PendingIntent.CanceledException) {
                tr(MessageBridge.UNAVAILABLE_MSG)
            } catch (t: Throwable) {
                t.message ?: tr("Could not send reply.")
            }
        }
    }
}

internal fun isDeviceLocked(context: Context, appLockLocked: Boolean): Boolean =
    appLockLocked || (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true)

internal fun smsComposerIntent(phoneNumber: String?, body: String): Intent {
    val dialable = phoneNumber?.trim()?.filter { it.isDigit() || it == '+' }.orEmpty()
    return Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$dialable"))
        .putExtra("sms_body", body)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/**
 * Transparent activity trampoline launched by a compose notification's "Open Messages" action.
 * Using `PendingIntent.getActivity` satisfies Android 12+ notification trampoline rules while
 * enforcing lock-screen checks and marking the draft sent in [MessageBridge].
 */
class MessageComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val draftId = intent?.getStringExtra(MessageReplyActionReceiver.EXTRA_DRAFT_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val app = applicationContext as? ConduitApp
        if (draftId != null && app != null) {
            val draft = app.messageBridge.draftById(draftId)
            if (draft != null) {
                if (isDeviceLocked(this, app.appLock.locked.value)) {
                    MessageReplyNotifier(this).notifyError(draft, tr("Unlock your phone to open this draft."))
                } else {
                    val err = app.messageBridge.sendDraft(draftId)
                    if (err != null) MessageReplyNotifier(this).notifyError(draft, err)
                }
            }
        }
        finish()
    }
}

/** Handles Send and Dismiss actions tapped on a pending message-reply notification. */
class MessageReplyActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val draftId = intent.getStringExtra(EXTRA_DRAFT_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val app = context.applicationContext as? ConduitApp ?: return
        when (intent.action) {
            ACTION_SEND -> {
                val draft = app.messageBridge.draftById(draftId) ?: return
                if (isDeviceLocked(context, app.appLock.locked.value)) {
                    MessageReplyNotifier(context).notifyError(draft, tr("Unlock your phone to send this reply."))
                    return
                }
                val err = app.messageBridge.sendDraft(draftId)
                if (err != null) MessageReplyNotifier(context).notifyError(draft, err)
            }
            ACTION_DISMISS -> app.messageBridge.dismissDraft(draftId)
        }
    }

    companion object {
        const val ACTION_SEND = "app.conduit.android.messages.ACTION_SEND_REPLY"
        const val ACTION_DISMISS = "app.conduit.android.messages.ACTION_DISMISS_REPLY"
        const val EXTRA_DRAFT_ID = "draft_id"
    }
}

/** Posts confirmation and auto-sent notifications for Hermes-drafted text replies. */
internal class MessageReplyNotifier(private val context: Context) {
    fun ensureChannel() {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, tr("Message replies"), NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = tr("Reply drafts and sent-reply confirmations for text messages.")
        mgr.createNotificationChannel(channel)
    }

    fun notify(draft: MessageReplyDraft, pending: Boolean) {
        if (!canPostNotifications()) return
        ensureChannel()
        val id = notificationId(draft.id)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val title = when {
            pending && draft.isCompose -> trf("Text %s?", draft.target)
            pending -> trf("Reply to %s?", draft.target)
            else -> trf("Replied to %s", draft.target)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(title)
            .setContentText(draft.replyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(draft.replyText))
            .setSubText(draft.appLabel)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
        if (pending) {
            val open = openAppIntent(id, piFlags)
            builder.setContentIntent(open)
            if (draft.isCompose) {
                // Route through MessageComposeActivity via PendingIntent.getActivity so Android 12+
                // allows opening the SMS app while MessageBridge marks the draft sent.
                val composePi = PendingIntent.getActivity(
                    context,
                    id + 1,
                    Intent(context, MessageComposeActivity::class.java)
                        .putExtra(MessageReplyActionReceiver.EXTRA_DRAFT_ID, draft.id),
                    piFlags,
                )
                builder.addAction(0, tr("Open Messages"), composePi)
            } else {
                builder.addAction(0, tr("Send"), actionBroadcast(MessageReplyActionReceiver.ACTION_SEND, draft.id, id + 1, piFlags))
            }
            builder.addAction(0, tr("Dismiss"), actionBroadcast(MessageReplyActionReceiver.ACTION_DISMISS, draft.id, id + 2, piFlags))
        } else {
            builder.setSilent(true)
        }
        postSafe(id, builder.build())
    }

    fun notifyError(draft: MessageReplyDraft, reason: String) {
        if (!canPostNotifications()) return
        ensureChannel()
        val id = notificationId(draft.id)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(trf("Reply to %s not sent", draft.target))
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setSubText(draft.appLabel)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openAppIntent(id, piFlags))
            .setAutoCancel(true)
            .build()
        postSafe(id, notification)
    }

    fun cancel(draftId: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(draftId)) }
    }

    private fun openAppIntent(reqCode: Int, flags: Int) = PendingIntent.getActivity(
        context,
        reqCode,
        Intent(context, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        flags,
    )

    private fun actionBroadcast(action: String, draftId: String, reqCode: Int, flags: Int) = PendingIntent.getBroadcast(
        context,
        reqCode,
        Intent(context, MessageReplyActionReceiver::class.java)
            .setAction(action)
            .putExtra(MessageReplyActionReceiver.EXTRA_DRAFT_ID, draftId),
        flags,
    )

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun postSafe(id: Int, notification: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently; ignore cleanly.
        }
    }

    private fun notificationId(draftId: String): Int = BASE_ID + ((draftId.hashCode() and 0x3FFF) * 3)

    companion object {
        const val CHANNEL_ID = "message_replies"
        private const val BASE_ID = 42_000
    }
}

/** Wires [MessageBridge] to [ConduitApp] (prefs, notifier, SMS composer, contacts, Bot Chat, and chat hook). */
internal fun createMessageBridge(app: ConduitApp, prefs: MessagePrefs, isSignedIn: () -> Boolean): MessageBridge {
    val notifier = MessageReplyNotifier(app).also { it.ensureChannel() }
    val bridge = MessageBridge(
        scope = app.appScope,
        config = {
            MessageConfig(
                mode = prefs.handlingMode,
                profile = prefs.targetProfile ?: app.assistantPrefs.conversationProfile
                    ?: app.connection.savedCredentials()?.profile ?: app.credentialStore.load()?.profile ?: "default",
                autoReply = prefs.autoReplyEnabled,
                trustedSenders = prefs.autoReplyTrustedSenders,
                calendarEnabled = app.phoneSyncController.preferences.value.calendar.adds,
                signedIn = isSignedIn(),
                locked = isDeviceLocked(app, app.appLock.locked.value),
            )
        },
        logToInbox = { app.shortcutInbox.logShortcutEvent(it) },
        forwardToBotChat = { profile, prompt -> forwardMessagesToBotChat(app, profile, prompt) },
        onAfterBotTurn = {
            if (!isDeviceLocked(app, app.appLock.locked.value)) app.phoneSyncController.onPhoneChangesPush()
        },
        notifyDraft = notifier::notify,
        cancelDraftNotification = notifier::cancel,
        openSmsComposer = { phone, body ->
            runCatching {
                app.startActivity(smsComposerIntent(phone, body))
                null
            }.getOrElse { tr("No messaging app is available to compose this text.") }
        },
        knownContacts = {
            app.phoneSyncController.engine.people.value.mapNotNull { person ->
                val phone = person.phones.firstOrNull()?.number?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                MessageContact(person.name, phone, person.relation)
            }
        },
        resolveContact = { resolveMessageContact(app, it) },
    )
    MessageBridge.enrichOutboundPrompt = { rawText, payload ->
        if (!isDeviceLocked(app, app.appLock.locked.value) && isSignedIn() && prefs.autoAttachOnIntent) {
            bridge.buildContextPrompt(question = payload, forceAttach = false, intentText = rawText)
        } else payload
    }
    return bridge
}

private suspend fun resolveMessageContact(app: ConduitApp, query: String): MessageContact? {
    val needle = query.trim().lowercase().ifEmpty { return null }
    val people = app.phoneSyncController.engine.people.value.filter { it.phones.isNotEmpty() }
    fun fieldsOf(p: PhonePerson) = listOfNotNull(p.name, p.nickname, p.relation).map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    val picked = people.firstOrNull { p -> fieldsOf(p).any { it == needle } }
        ?: people.firstOrNull { p -> fieldsOf(p).any { it.startsWith(needle) } }
        ?: people.firstOrNull { p -> fieldsOf(p).any { it.contains(needle) } }
    picked?.let { return MessageContact(it.name, it.phones.first().number, it.relation) }

    if (!app.phoneSyncController.preferences.value.contacts) return null
    if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
        return null
    }
    val escaped = needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    return withContext(Dispatchers.IO) {
        runCatching {
            app.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "LOWER(${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME}) LIKE ? ESCAPE '\\'",
                arrayOf("%$escaped%"),
                null,
            )?.use { cursor ->
                var best: MessageContact? = null
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().orEmpty().ifEmpty { query }
                    val number = cursor.getString(1)?.trim().orEmpty()
                    if (!PhonePerson.isDialable(number)) continue
                    val candidate = MessageContact(name, number)
                    if (name.lowercase() == needle) return@use candidate
                    if (best == null) best = candidate
                }
                best
            }
        }.getOrNull()
    }
}

private suspend fun forwardMessagesToBotChat(app: ConduitApp, profile: String, prompt: String): ShortcutSendOutcome? {
    val dashboardId = app.dashboardRegistry.activeId().orEmpty().ifBlank { null }
    val backend = ShortcutSendRuntime.backend(app, onlyOnDashboard = dashboardId)
    val sender = ShortcutSender(backend, ShortcutChatStore(app))
    val botChat = dashboardId?.let {
        ShortcutPickedChat(it, WidgetConversationReference(WidgetConversationKind.Bot, profile, profile, "", false))
    }
    fun fallback() = ShortcutSendRequest(
        text = prompt,
        chatName = "Phone messages",
        profile = profile,
        waitsForAnswer = true,
        onlyOnDashboard = dashboardId,
    )
    val primary = botChat?.let {
        ShortcutSendRequest(prompt, profile = profile, waitsForAnswer = true, chat = it, onlyOnDashboard = dashboardId)
    } ?: fallback()
    return try {
        sender.send(primary, backend.now() + 45_000L)
    } catch (e: ShortcutSendError) {
        val retryable = e.kind == ShortcutSendErrorKind.ChatUnavailable || e.kind == ShortcutSendErrorKind.ChatUnconfirmed
        if (botChat != null && retryable) sender.send(fallback(), backend.now() + 45_000L) else throw e
    }
}
