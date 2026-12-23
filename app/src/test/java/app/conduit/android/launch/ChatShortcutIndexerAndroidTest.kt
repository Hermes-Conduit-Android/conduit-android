package app.conduit.android.launch

import android.app.Application
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.LocusId
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import androidx.core.content.pm.ShortcutManagerCompat
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.proto.BotCanonicalSession
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowShortcutManager
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatShortcutIndexerAndroidTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(ShortcutManager::class.java)
    private val dashboardId = "3f2b8c1e-4d5a-4b6c-8d7e-9f0a1b2c3d4e"
    private val androidNs = "http://schemas.android.com/apk/res/android"

    /** Reads what a launcher sees but the SDK hides from apps. */
    private fun hidden(info: android.content.pm.ShortcutInfo, getter: String): Any? =
        android.content.pm.ShortcutInfo::class.java.getMethod(getter).invoke(info)

    private fun isLongLived(info: android.content.pm.ShortcutInfo): Boolean = hidden(info, "isLongLived") as Boolean

    @Before
    fun resetShortcuts() {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        shadowOf(manager).setMaxShortcutCountPerActivity(10)
    }

    @Test
    fun manifestAndShortcutsXmlDeclareGetThingCapability() {
        val activity = context.packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java),
            PackageManager.GET_META_DATA,
        )
        assertNotNull(activity.metaData)
        assertEquals(R.xml.shortcuts, activity.metaData.getInt("android.app.shortcuts"))

        val parser = context.resources.getXml(R.xml.shortcuts)
        var capability: String? = null
        var targetPackage: String? = null
        var targetClass: String? = null
        var parameter: String? = null
        var insideGetThing = false
        var foundGetThing = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG) {
                if (parser.name == "capability") insideGetThing = false
                continue
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "capability" -> {
                    val name = parser.getAttributeValue(androidNs, "name")
                    insideGetThing = name == AppShortcuts.ACTION_GET_THING
                    if (insideGetThing) {
                        capability = name
                        foundGetThing = true
                    }
                }
                "intent" -> if (insideGetThing) {
                    targetPackage = parser.getAttributeValue(androidNs, "targetPackage")
                    targetClass = parser.getAttributeValue(androidNs, "targetClass")
                }
                "parameter" -> if (insideGetThing) {
                    parameter = parser.getAttributeValue(androidNs, "name")
                }
            }
        }
        assertTrue(
            "shortcuts.xml must declare a ${AppShortcuts.ACTION_GET_THING} capability",
            foundGetThing,
        )
        assertEquals(AppShortcuts.ACTION_GET_THING, capability)
        assertEquals(context.packageName, targetPackage)
        assertTrue(targetClass.orEmpty().endsWith("MainActivity"))
        assertEquals(AppShortcuts.PARAM_THING_NAME, parameter)
    }

    @Test
    fun pushedChatShortcutsAreLongLivedBoundAndPrivacySafe() {
        val secrets = listOf("PRIVATE_PREVIEW", "PRIVATE_LAST", "PRIVATE_BOT_PREVIEW")
        val entries = ChatIndex.build(
            context = ChatIndexContext(dashboardId, "Home", "default"),
            sessions = listOf(
                SessionSummary(
                    id = "s1",
                    title = "Planning",
                    preview = secrets[0],
                    updatedAt = 1.0,
                    profile = "default",
                    archived = false,
                    lastMessagePreview = secrets[1],
                ),
            ),
            bots = listOf(
                BotProfile(
                    name = "hermes",
                    botTitle = "Hermes",
                    canonicalSession = BotCanonicalSession("bot-s1", null, 1.0, secrets[2]),
                ),
            ),
        )
        AppShortcuts.publishChatShortcuts(context, entries)

        val dynamic = manager.dynamicShortcuts
        val ids = dynamic.map { it.id }.toSet()
        assertTrue(ids.contains("new_chat"))
        assertTrue(ids.contains("talk"))
        assertTrue(ids.containsAll(entries.map { it.id }))

        for (entry in entries) {
            val pushed = dynamic.first { it.id == entry.id }
            assertTrue(pushed.id.startsWith(if (entry.kind == WidgetConversationKind.Bot) "bot_" else "chat_"))
            assertTrue(isLongLived(pushed))
            assertTrue(pushed.categories.orEmpty().contains(AppShortcuts.ACTION_GET_THING))
            val extras = pushed.extras
            assertNotNull(extras)
            val params = extras!!.getStringArray("${AppShortcuts.ACTION_GET_THING}/${AppShortcuts.PARAM_THING_NAME}")
            assertEquals(listOf(entry.capabilityValue), params?.toList())
            val intent = pushed.intent
            assertNotNull(intent)
            for (secret in secrets) {
                assertFalse(pushed.shortLabel.toString().contains(secret))
                assertFalse(pushed.longLabel.toString().contains(secret))
                assertFalse(intent!!.toUri(android.content.Intent.URI_INTENT_SCHEME).contains(secret))
                assertFalse(extras.toString().contains(secret))
                assertFalse(intent.extras?.toString().orEmpty().contains(secret))
            }
        }

        val built = AppShortcuts.chatShortcut(context, entries.first()).toShortcutInfo()
        assertTrue(isLongLived(built))
        assertTrue(built.categories.orEmpty().contains(AppShortcuts.ACTION_GET_THING))
        assertEquals(
            listOf(entries.first().capabilityValue),
            built.extras?.getStringArray("${AppShortcuts.ACTION_GET_THING}/${AppShortcuts.PARAM_THING_NAME}")?.toList(),
        )
    }

    @Test
    fun staleChatShortcutsAreRemovedAndBaseShortcutsStay() {
        val ctx = ChatIndexContext(dashboardId, "Home", "default")
        fun entry(id: String, title: String) = ChatIndex.build(
            context = ctx,
            sessions = listOf(
                SessionSummary(
                    id = id,
                    title = title,
                    preview = null,
                    updatedAt = 1.0,
                    profile = "default",
                    archived = false,
                ),
            ),
        ).single()

        AppShortcuts.publish(context)
        assertEquals(setOf("new_chat", "talk"), ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.toSet())

        val one = entry("s1", "One")
        val two = entry("s2", "Two")
        AppShortcuts.publishChatShortcuts(context, listOf(one, two))
        var ids = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.toSet()
        assertTrue(ids.containsAll(setOf("new_chat", "talk", one.id, two.id)))

        val renamed = entry("s2", "Two renamed")
        val three = entry("s3", "Three")
        AppShortcuts.publishChatShortcuts(context, listOf(renamed, three))
        val dynamic = ShortcutManagerCompat.getDynamicShortcuts(context)
        ids = dynamic.map { it.id }.toSet()
        assertFalse(ids.contains(one.id))
        assertTrue(ids.contains("new_chat"))
        assertTrue(ids.contains("talk"))
        assertTrue(ids.containsAll(setOf(renamed.id, three.id)))
        assertEquals("Two renamed", dynamic.first { it.id == renamed.id }.shortLabel.toString())

        AppShortcuts.clearChatShortcuts(context)
        assertEquals(setOf("new_chat", "talk"), ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.toSet())
    }

    @Test
    fun publishedChatCountRespectsPerActivityCapBesideBaseShortcuts() {
        shadowOf(manager).setMaxShortcutCountPerActivity(5)
        val ctx = ChatIndexContext(dashboardId, "Home", "default")
        val rows = (1..6).map { i ->
            SessionSummary(
                id = "s$i",
                title = "Chat $i",
                preview = null,
                updatedAt = 1.0,
                profile = "default",
                archived = false,
            )
        }
        val entries = ChatIndex.build(ctx, sessions = rows, limit = 10)
        assertEquals(6, entries.size)
        AppShortcuts.publishChatShortcuts(context, entries)

        val ids = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.toSet()
        assertEquals(5, ids.size)
        assertTrue(ids.containsAll(setOf("new_chat", "talk")))
        assertEquals(3, ids.count { it.startsWith("chat_") })
    }

    @Test
    fun lowCapLauncherKeepsBaseShortcutsChatsAndReservedBot() {
        shadowOf(manager).setMaxShortcutCountPerActivity(5)
        val ctx = ChatIndexContext(dashboardId, "Home", "default")
        val rows = (1..6).map { i ->
            SessionSummary(
                id = "s$i",
                title = "Chat $i",
                preview = null,
                updatedAt = 1.0,
                profile = "default",
                archived = false,
            )
        }
        val bots = listOf(
            BotProfile(name = "hermes", botTitle = "Hermes", isPinned = true),
            BotProfile(name = "helper", botTitle = "Helper"),
        )
        val entries = ChatIndex.build(ctx, sessions = rows, bots = bots, limit = AppShortcuts.maxChatShortcuts(context))
        AppShortcuts.publishChatShortcuts(context, entries)

        val dynamic = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertEquals(5, dynamic.size)
        assertEquals(listOf("new_chat", "talk"), dynamic.sortedBy { it.rank }.take(2).map { it.id })
        val chatLabels = dynamic.filter { it.id !in setOf("new_chat", "talk") }.sortedBy { it.rank }.map { it.shortLabel.toString() }
        assertEquals(listOf("Chat 1", "Chat 2", "Hermes"), chatLabels)
    }

    @Test
    fun aBotsShortcutCanBeAnAndroidConversation() {
        val entry = ChatIndex.build(
            ChatIndexContext(dashboardId, "Home", "default"),
            bots = listOf(BotProfile(name = "atlas", botTitle = "Atlas")),
        ).single()
        val photo = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)

        val conversation = AppShortcuts.publishBotConversation(context, entry, photo)!!
        AppShortcuts.publishChatShortcuts(context, listOf(entry)) { photo }

        // The launcher list and a notification publish the same shortcut, so neither replaces the other's name or photo.
        assertEquals(entry.id, conversation.id)
        val pushed = manager.dynamicShortcuts.single { it.id == entry.id }
        for (info in listOf(pushed, conversation.toShortcutInfo())) {
            assertTrue(isLongLived(info))
            assertEquals("Atlas", info.longLabel)
            assertEquals(entry.id, (hidden(info, "getLocusId") as LocusId).id)
            assertEquals(Icon.TYPE_BITMAP, (hidden(info, "getIcon") as Icon).type)
            val person = (hidden(info, "getPersons") as Array<*>).single() as Person
            assertEquals("Atlas", person.name)
            // Android 12+ takes a shortcut whose people are all bots out of the conversations.
            assertFalse(person.isBot)
        }
    }

    /** Robolectric's own `removeLongLivedShortcuts` does nothing; on a phone it deletes the conversation's settings. */
    @Implements(ShortcutManager::class)
    class RecordingShortcutManager : ShadowShortcutManager() {
        @Implementation
        public override fun removeLongLivedShortcuts(shortcutIds: List<String>) {
            removed += shortcutIds
        }

        companion object {
            val removed = mutableListOf<String>()
        }
    }

    @Test
    @Config(shadows = [RecordingShortcutManager::class])
    fun onlyGoneBotsLoseTheirConversation() {
        RecordingShortcutManager.removed.clear()
        val atHome = ChatIndexContext(dashboardId, "Home", "default")
        val atWork = ChatIndexContext("work-dashboard", "Work", "default")
        fun publish(on: ChatIndexContext, name: String): String {
            val entry = ChatIndex.build(on, bots = listOf(BotProfile(name = name)), limit = 1).single()
            return AppShortcuts.publishBotConversation(context, entry, photo = null)!!.id
        }
        val atlas = publish(atHome, "atlas")
        val mira = publish(atHome, "mira")
        val workAtlas = publish(atWork, "atlas")
        AppShortcuts.publish(context)

        AppShortcuts.removeBotConversations(context) { it == mira }
        assertEquals(setOf("new_chat", "talk", atlas, workAtlas), manager.dynamicShortcuts.map { it.id }.toSet())
        AppShortcuts.removeBotConversations(context) { !it.startsWith(ChatIndex.botShortcutPrefix("work-dashboard")) }
        assertEquals(setOf("new_chat", "talk", workAtlas), manager.dynamicShortcuts.map { it.id }.toSet())
        assertEquals(listOf(mira, atlas), RecordingShortcutManager.removed)

        // App Lock, a dashboard switch and a full list only take a bot off the launcher.
        AppShortcuts.clearChatShortcuts(context)
        assertEquals(setOf("new_chat", "talk"), manager.dynamicShortcuts.map { it.id }.toSet())
        assertEquals(listOf(mira, atlas), RecordingShortcutManager.removed)
    }

    @Test
    fun publishPreservesExistingChatShortcutsAndRankOrder() {
        val ctx = ChatIndexContext(dashboardId, "Home", "default")
        val entries = ChatIndex.build(
            context = ctx,
            sessions = listOf(
                SessionSummary(id = "s1", title = "Pinned Chat", preview = null, updatedAt = 1.0, profile = "default", archived = false),
                SessionSummary(id = "s2", title = "Recent Chat", preview = null, updatedAt = 1.0, profile = "default", archived = false),
            ),
            pinnedIds = listOf("s1"),
        )
        AppShortcuts.publishChatShortcuts(context, entries)
        // Re-publishing base shortcuts (e.g. startup or language refresh) must keep indexed chats intact.
        AppShortcuts.publish(context)

        val dynamic = manager.dynamicShortcuts.associateBy { it.id }
        assertEquals(4, dynamic.size)
        assertEquals(0, dynamic.getValue("new_chat").rank)
        assertEquals(1, dynamic.getValue("talk").rank)
        assertEquals(2, dynamic.getValue(entries[0].id).rank)
        assertEquals(3, dynamic.getValue(entries[1].id).rank)
        for (entry in entries) {
            val shortcut = dynamic.getValue(entry.id)
            assertTrue(isLongLived(shortcut))
            assertTrue(shortcut.categories.orEmpty().contains(AppShortcuts.ACTION_GET_THING))
        }
    }
}
