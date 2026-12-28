package app.conduit.android.ui

import android.app.Application
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.ShoppingCart
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import app.conduit.android.data.AppStrings
import app.conduit.android.data.ChatCategoriesScope
import app.conduit.android.data.ChatCategoriesStorage
import app.conduit.android.data.ChatCategoriesStore
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.NeedsYouItem
import app.conduit.android.data.NeedsYouKind
import app.conduit.android.data.SessionSource
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.theme.AccentChoice
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.CustomAccentColor
import app.conduit.android.ui.theme.CustomAccentColorPick
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/**
 * The Chats list with categories: what is listed where, and each menu's way to a change.
 * 320 dp wide: at 360 or more, Material's dialog with a text field never goes idle under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h900dp")
class ChatCategoriesUiTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Job())
    private val connection = FakeConnection()
    private val credentials = InMemoryCredentialStore().apply {
        save(Credentials("http://127.0.0.1:9120", AuthMode.Token("t"), "default"))
    }
    private val store = ChatCategoriesStore(
        storage = object : ChatCategoriesStorage {
            val values = HashMap<String, String?>()
            override fun read(key: String) = values[key]
            override fun write(key: String, value: String?) { values[key] = value }
        },
        scope = scope,
        activeScope = { ChatCategoriesScope("d1", "default") },
        request = { _, _, _ -> throw IOException("offline") },
        installationId = { "install-1" },
        deviceName = "Pixel",
    )

    @Before fun setUp() {
        AppStrings.resolver = null
    }

    @After fun tearDown() = scope.coroutineContext[Job]!!.cancel()

    /** A chat last active [days] ago (0: just now). */
    private fun chat(
        id: String, days: Int, pinned: Boolean = false, unread: Boolean = false, source: String = "gui",
    ) = SessionSummary(
        id = id, title = "Chat $id", preview = null, updatedAt = System.currentTimeMillis() / 1000.0 - days * 86_400,
        profile = "default", archived = false, pinned = pinned, unread = unread, source = source,
    )

    private fun file(name: String, vararg ids: String) = ids.forEach { store.file(setOf(it), it, "default", name) }

    private fun show(
        vararg rows: SessionSummary, search: String = "", sources: Set<SessionSource> = emptySet(), all: AllChats? = null,
        waits: List<NeedsYouItem> = emptyList(), local: LocalChatFilter = LocalChatFilter.None,
        onOpen: (String) -> Unit = {},
    ) {
        connection.sessionsResult = rows.toList()
        connection.saved = credentials.load()
        val viewModel = SessionsViewModel(connection, credentials, categoryStore = store).apply { setSources(sources) }
        compose.setContent {
            MaterialTheme {
                val state by viewModel.state.collectAsState()
                var prompt by remember { mutableStateOf<ChatCategoryPrompt?>(null) }
                var collapsed by remember { mutableStateOf(emptySet<String>()) }
                V2ChatsTab(
                    state = state,
                    stripProfiles = listOf("default"),
                    botsByName = emptyMap(),
                    botStatuses = emptyMap(),
                    needsYouItems = waits,
                    botPictures = emptyMap(),
                    profilePictures = rememberBotPictures({ null }),
                    projects = emptyList(),
                    searchQuery = search,
                    searchExpanded = false,
                    localFilter = local,
                    needsYouCount = 0,
                    inboxAvailable = false,
                    inboxUnreadCount = 0,
                    collapsedSections = collapsed,
                    allChats = all,
                    onPickProfile = {},
                    onOpenProfiles = {},
                    onOpenDashboards = {},
                    onSelectFilter = { _, _ -> },
                    onSelectSources = {},
                    onHideSources = {},
                    onToggleSearch = {},
                    onSearchChange = {},
                    onOpenNeedsYou = {},
                    onOpenInbox = {},
                    onOpenGroups = {},
                    onNewChat = {},
                    onPulse = {},
                    onProjects = {},
                    onOpenCapabilities = {},
                    onOpenWorkspace = {},
                    onOpenArtifacts = {},
                    onOpenScheduledJobs = {},
                    onOpenReorderPinned = {},
                    onToggleSection = { collapsed = if (it in collapsed) collapsed - it else collapsed + it },
                    categoryActions = ChatCategoryActions(
                        onUseFolders = viewModel::setUseFolders,
                        onToggleFolder = viewModel::toggleFolder,
                        onToggleFold = { viewModel.toggleCategoryFold(it) },
                        onMove = { name, step, shown -> viewModel.moveCategory(name, step, shown) },
                        onPrompt = { prompt = it },
                    ),
                    onOpenChat = { id, _ -> onOpen(id) },
                    onAction = { session, action ->
                        if (action == SessionAction.Category) prompt = ChatCategoryPrompt.File(session)
                    },
                    onRefresh = {},
                    onClearError = {},
                    offersDesktop = false,
                    onRetireDesktopOffer = {},
                )
                ChatCategoryPrompts(
                    prompt = prompt,
                    names = state.categories.names,
                    useFolders = state.useFolders,
                    onUseFolders = viewModel::setUseFolders,
                    categoryOf = state::categoryOf,
                    onPrompt = { prompt = it },
                    onFile = viewModel::fileChat,
                    onRename = { old, new -> viewModel.renameCategory(old, new) },
                    onDelete = { viewModel.deleteCategory(it) },
                )
            }
        }
        compose.waitForIdle()
    }

    private fun text(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
    private fun top(label: String) = text(label).getUnclippedBoundsInRoot().top
    private fun start(label: String) = text(label).getUnclippedBoundsInRoot().left

    private fun assertOrder(vararg labels: String) {
        val tops = labels.map(::top)
        assertEquals(labels.toList(), labels.toList().sortedBy { tops[labels.indexOf(it)] })
    }

    private fun assertGone(label: String) =
        compose.onAllNodesWithText(label, useUnmergedTree = true).assertCountEquals(0)

    @Test fun `headings sit between today and the older days`() {
        file("Work", "now", "last")
        file("Home", "yesterday")
        show(chat("now", 0), chat("yesterday", 1), chat("loose", 1), chat("last", 40), chat("pin", 40, pinned = true))
        assertOrder("Pinned", "Chat pin", "Today", "Chat now", "Home", "Chat yesterday", "Chat last", "Yesterday", "Chat loose")
        // The one listed today still says where it is filed.
        assertTrue(top("Chat now") < compose.onNodeWithContentDescription("Category", useUnmergedTree = true).getUnclippedBoundsInRoot().top)
    }

    @Test fun `a list with nothing filed has no headings`() {
        show(chat("a", 1), chat("b", 1))
        assertOrder("Yesterday", "Chat a", "Chat b")
        compose.onAllNodesWithContentDescription("Work, Category options").assertCountEquals(0)
    }

    @Test fun `a search finds filed chats by day`() {
        file("Work", "a")
        show(chat("a", 1), chat("b", 1), search = "chat A")
        assertOrder("Yesterday", "Chat a")
        compose.onAllNodesWithContentDescription("Work, Category options").assertCountEquals(0)
    }

    /** iOS keeps the list's sections for a source, unlike for its other filters. */
    @Test fun `a chosen source keeps the headings`() {
        file("Work", "mine", "tele")
        show(
            chat("mine", 1), chat("tele", 1, source = "telegram"), chat("loose", 1, source = "telegram"),
            sources = setOf(SessionSource.Telegram),
        )
        assertOrder("Work", "Chat tele", "Yesterday", "Chat loose")
        assertGone("Chat mine")
    }

    @Test fun `a long category shows its newest five, and marks what it hides`() {
        val ids = (1..7).map { "w$it" }
        file("Work", *ids.toTypedArray())
        show(*ids.mapIndexed { i, id -> chat(id, i + 1, unread = id == "w7") }.toTypedArray())
        text("Chat w5").assertExists()
        assertGone("Chat w6")
        compose.onNodeWithContentDescription("Unread", useUnmergedTree = true).assertExists()
        text("Show 2 more").performClick()
        text("Chat w7").assertExists()
        compose.onAllNodesWithContentDescription("Unread", useUnmergedTree = true).assertCountEquals(0)
        text("Show fewer").performClick()
        assertGone("Chat w6")
        // Folded, it hides every chat.
        text("Work").performClick()
        assertGone("Chat w1")
        compose.onNodeWithContentDescription("Unread", useUnmergedTree = true).assertExists()
        assertEquals(setOf("work"), store.folded.value)
    }

    @Test fun `a chat's menu files it and takes it out, and a pinned chat leaves Pinned for its category`() {
        show(chat("a", 1), chat("pin", 1, pinned = true))
        text("Chat a").performTouchInput { longClick() }
        text("Category").performClick()
        // Nothing to manage or leave yet.
        assertGone("Manage Categories…")
        assertGone("No Category")
        text("New Category…").performClick()
        compose.onNode(hasSetTextAction()).performTextInput(" Work ")
        text("Create").performClick()
        assertOrder("Pinned", "Work", "Chat a")
        assertEquals(0, ShadowToast.shownToastCount())

        text("Chat pin").performTouchInput { longClick() }
        text("Category").performClick()
        // What the host lists once the unpin reached it.
        connection.sessionsResult = connection.sessionsResult.map { it.copy(pinned = false) }
        compose.onAllNodesWithText("Work", useUnmergedTree = true)[1].performClick()
        compose.waitForIdle()
        assertGone("Pinned")
        assertEquals("“Chat pin” moved from Pinned to Work.", ShadowToast.getTextOfLatestToast())
        assertEquals(setOf("a", "pin"), store.categories.value.chats["default"]!!.keys)

        text("Chat a").performTouchInput { longClick() }
        text("Category").performClick()
        text("No Category").performClick()
        assertOrder("Work", "Chat pin", "Yesterday", "Chat a")
    }

    @Test fun `a heading's menu moves and deletes it`() {
        file("Art", "a")
        file("Work", "b")
        show(chat("a", 1), chat("b", 1))
        assertOrder("Art", "Work")
        compose.onNodeWithContentDescription("Work, Category options").performClick()
        text("Move Later").assertDoesNotExist()
        text("Move Earlier").performClick()
        assertOrder("Work", "Art")

        compose.onNodeWithContentDescription("Work, Category options").performClick()
        text("Delete").performClick()
        text("Its chats go back to the list by date.").assertExists()
        text("Delete").performClick()
        assertGone("Work")
        assertOrder("Art", "Chat a", "Yesterday", "Chat b")
    }

    @Test fun `manage renames and deletes a category that has no heading`() {
        file("Archive", "elsewhere")
        show(chat("a", 1))
        assertGone("Archive")
        text("Chat a").performTouchInput { longClick() }
        text("Category").performClick()
        text("Manage Categories…").performClick()
        compose.onNodeWithContentDescription("Rename Archive", useUnmergedTree = true).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("Old chats")
        text("Save").performClick()
        compose.waitForIdle()
        assertEquals(listOf("Old chats"), store.categories.value.names)

        compose.onNodeWithContentDescription("Delete Old chats", useUnmergedTree = true).performClick()
        text("Delete").performClick()
        text("No categories yet.").assertExists()
        assertTrue(store.categories.value.isEmpty)
    }

    @Test fun `Chats in the All list, which has no headings, offer no Category`() {
        connection.profilesResult = listOf("default")
        connection.profileChatsResult = mapOf("default" to listOf(chat("c1", 0)))
        val home = DashboardMark("home", "Home", "H", 0)
        val list = CombinedChatsViewModel(MutableStateFlow(listOf(CombinedDashboard(home, connection))))
        show(all = AllChats(list, listOf(home), faceOf = { null }, onOpen = {}, onRename = {}, onDelete = {}))
        compose.onNodeWithText("Chat c1", useUnmergedTree = true).performTouchInput { longClick() }
        compose.onNodeWithText("Archive").assertExists()
        compose.onNodeWithText("Category").assertDoesNotExist()
    }

    @Test fun `All lists the chosen source's chats and leaves Show in Chats to each profile's list`() {
        connection.profilesResult = listOf("default")
        connection.profileChatsResult = mapOf("default" to listOf(chat("own", 0), chat("tele", 0, source = "telegram")))
        val home = DashboardMark("home", "Home", "H", 0)
        val list = CombinedChatsViewModel(MutableStateFlow(listOf(CombinedDashboard(home, connection))))
        show(
            sources = setOf(SessionSource.Telegram),
            all = AllChats(list, listOf(home), faceOf = { null }, onOpen = {}, onRename = {}, onDelete = {}),
        )
        compose.onNodeWithText("Chat tele", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Chat own", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Filter chats", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Sources").assertExists()
        compose.onNodeWithText("Show in Chats").assertDoesNotExist()
    }

    @Test fun `only folders indent filed chats and Show more`() {
        val rows = (1..6).map { chat("w$it", it) }
        file("Work", *rows.map { it.id }.toTypedArray())
        show(chat("loose", 0), *rows.toTypedArray())
        assertEquals(start("Chat loose"), start("Chat w1"))
        fun more() = compose.onNodeWithText("Show 1 more").getUnclippedBoundsInRoot().left
        val before = more()

        compose.onNodeWithContentDescription("Filter chats", useUnmergedTree = true).performClick()
        text("Folders").performClick()
        text("Work").performClick()
        assertEquals(FOLDER_INDENT.value, (start("Chat w1") - start("Chat loose")).value, 1f)
        assertEquals(FOLDER_INDENT.value, (more() - before).value, 1f)
    }

    @Test fun `the start of an indented row still opens the chat`() {
        store.setUseFolders(true)
        file("Work", "a")
        var opened: String? = null
        show(chat("a", 1), onOpen = { opened = it })
        text("Work").performClick()
        val title = text("Chat a").getUnclippedBoundsInRoot()
        compose.onRoot().performTouchInput {
            click(center.copy(x = 8.dp.toPx(), y = ((title.top + title.bottom) / 2).toPx()))
        }
        compose.runOnIdle { assertEquals("a", opened) }
    }

    @Test fun `folders keep filed chats together below pins and above today`() {
        file("Travel", "pin", "now", "last")
        show(chat("pin", 0, pinned = true), chat("now", 0).copy(preview = "Flight options"),
            chat("loose", 0), chat("old", 1), chat("last", 2))
        compose.onNodeWithContentDescription("Filter chats", useUnmergedTree = true).performClick()
        text("Category display").assertExists()
        text("Folders").performClick()
        assertOrder("Pinned", "Chat pin", "Folders", "Travel", "Chat now · Flight options", "Today", "Chat loose", "Yesterday", "Chat old")
        assertGone("Chat last")
        compose.onNodeWithContentDescription("Travel folder, 2 chats, Closed").assertExists()
        text("Travel").performClick()
        assertOrder("Chat pin", "Travel", "Chat now", "Chat last", "Today", "Chat loose", "Yesterday", "Chat old")
    }

    @Test fun `hidden marks move from closed folder to show more and folded group`() {
        store.setUseFolders(true)
        val rows = (1..7).map { chat("r$it", it, unread = it == 7) }
        file("Travel", *rows.map { it.id }.toTypedArray())
        val wait = NeedsYouItem("wait", "default", NeedsYouKind.APPROVAL, listOf("r7"))
        show(*rows.toTypedArray(), waits = listOf(wait))
        fun marks() {
            compose.onNodeWithContentDescription("Unread", useUnmergedTree = true).assertExists()
            compose.onNodeWithContentDescription("1 waiting", useUnmergedTree = true).assertExists()
        }
        text("Chat r7 · Awaiting your approval").assertExists()
        marks()
        text("Travel").performClick()
        text("Chat r5").assertExists()
        assertGone("Chat r6")
        marks()
        val dot = compose.onNodeWithContentDescription("Unread", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(dot.left > text("Show 2 more").getUnclippedBoundsInRoot().right)
        text("Show 2 more").performClick()
        text("Chat r7").assertExists()
        text("Folders").performClick()
        assertGone("Travel")
        marks()
    }

    @Test fun `search ignores folders`() {
        store.setUseFolders(true)
        file("Travel", "a")
        show(chat("a", 1), search = "chat A")
        assertGone("Folders")
        assertOrder("Yesterday", "Chat a")
    }

    @Test fun `unread stays flat with folders on`() {
        store.setUseFolders(true)
        file("Travel", "a", "b")
        show(chat("a", 1, unread = true), chat("b", 1), local = LocalChatFilter.Unread)
        assertGone("Folders")
        assertGone("Chat b")
        text("Chat a").assertExists()
    }

    @Test fun `source alone keeps folders and last filing leaving removes its folder`() {
        store.setUseFolders(true)
        file("Travel", "a", "b")
        show(chat("a", 1), chat("b", 1, source = "telegram").copy(model = "example"),
            sources = setOf(SessionSource.Telegram))
        assertOrder("Travel", "Chat b")
        compose.onNodeWithContentDescription("Travel folder, 1 chat, Closed").assertExists()
        compose.runOnIdle { store.file(setOf("b"), "b", "default", null) }
        assertGone("Folders")
        assertOrder("Yesterday", "Chat b")
    }

    @Test fun `manage categories switches the list and the folder menu follows a rename`() {
        file("Shopping", "a")
        show(chat("loose", 0), chat("a", 1))
        text("Chat loose").performTouchInput { longClick() }
        text("Category").performClick()
        text("Manage Categories…").performClick()
        text("Folders").performClick()
        compose.onNodeWithContentDescription("Close Manage Categories").performClick()
        compose.onNodeWithContentDescription("Shopping, Category options").performClick()
        text("Rename").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("Travel")
        text("Save").performClick()
        text("Travel").assertExists()
        assertEquals(Icons.Rounded.Flight, folderIcon(store.categories.value.names.single()))
        compose.onNodeWithContentDescription("Travel, Category options").performClick()
        text("Delete").performClick()
        text("Delete").performClick()
        assertGone("Folders")
        assertOrder("Yesterday", "Chat a")
    }

    @Test fun `folder icons share feed matches and use a plain fallback`() {
        assertEquals(Icons.Rounded.ShoppingCart, folderIcon("Shopping"))
        assertEquals(Icons.Rounded.Folder, folderIcon("Reports"))
        assertEquals(Icons.Rounded.Flight, folderIcon("Flights"))
    }

    @Test fun `folder tint stays separate from teal accents`() {
        assertEquals(ConduitColors.feed(3), ConduitColors.folder(AccentChoice.AMBER))
        assertEquals(ConduitColors.feed(6), ConduitColors.folder(AccentChoice.TEAL))
        val custom = CustomAccentColorPick(CustomAccentColor.fromHex("#39B6BF")!!)
        assertEquals(ConduitColors.feed(6), ConduitColors.folder(custom))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `long folder name yields to count waiting badge and time at 150 percent`() {
        val name = "Travel plans and flight options"
        val rows = listOf(chat("a", 1), chat("b", 2, unread = true))
        val time = sessionTime(ApplicationProvider.getApplicationContext<Application>(), rows.first().updatedAt!!)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                ChatFolderRow(
                    name, rows, true, { it.id == "b" }, { false }, emptyMap(), true, listOf(name), ChatCategoryActions(),
                )
            }
        }
        fun layout(label: String): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            text(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        fun bounds(label: String) = compose.onNodeWithContentDescription(label, useUnmergedTree = true)
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        val title = text(name).assertIsDisplayed().getUnclippedBoundsInRoot()
        val count = text("2").assertIsDisplayed().getUnclippedBoundsInRoot()
        val badge = bounds("1 waiting")
        val stamp = text(time).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(layout(name).isLineEllipsized(0))
        for (label in listOf("2", time)) {
            val result = layout(label)
            assertTrue(
                "$label at ${result.layoutInput.style.fontSize} in ${result.size} needs ${result.multiParagraph.maxIntrinsicWidth}",
                !result.hasVisualOverflow,
            )
        }
        assertTrue(bounds("Unread").right < title.left)
        assertTrue(title.right < count.left && count.right < badge.left && badge.right < stamp.left)
        assertTrue(stamp.top < title.bottom && stamp.bottom > title.top)
        assertEquals(68f, title.left.value, 1f)
        assertEquals(304f, bounds("$name, Category options").right.value, 1f)
    }

    @Test fun `large text folder speaks its state and fits a narrow screen`() {
        val rows = listOf(chat("a", 0), chat("b", 1, unread = true))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                var closed by remember { mutableStateOf(true) }
                ChatFolderRow(
                    "Travel", rows, closed, { it.id == "b" }, { true }, emptyMap(), true, listOf("Travel"),
                    ChatCategoryActions(onToggleFolder = { closed = !closed }),
                )
            }
        }
        compose.onNodeWithContentDescription("Travel folder, 2 chats, Closed").assertIsDisplayed()
        compose.onNodeWithContentDescription("Unread").assertExists()
        compose.onNodeWithContentDescription("1 waiting").assertExists()
        val preview = text("Chat b · Awaiting your approval").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(preview.left.value >= 0 && preview.right.value <= 320 && preview.bottom.value <= 900)
        text("Travel").performClick()
        compose.onNodeWithContentDescription("Travel folder, 2 chats, Open").assertIsDisplayed()
    }

    @Test fun `working takes priority over a newer cached preview and the preview switch hides text`() {
        val rows = listOf(chat("a", 0), chat("b", 1))
        // Keep the working orb still so Compose can reach idle between updates.
        Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Application>().contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f,
        )
        var running by mutableStateOf(true)
        var previews by mutableStateOf(true)
        compose.setContent {
            ChatFolderRow(
                "Travel", rows, true, { false }, { running && it.id == "b" },
                mapOf("a" to "Flight options"), previews, listOf("Travel"), ChatCategoryActions(),
            )
        }
        text("Chat b · Working").assertExists()
        compose.runOnIdle { running = false }
        text("Chat a · Flight options").assertExists()
        compose.runOnIdle { previews = false }
        text("Chat a").assertExists()
    }

    @Test fun `folder sorts same day updates newest first`() {
        file("Travel", "a", "b")
        store.setUseFolders(true)
        val latest = chat("b", 0).copy(preview = "Flight options")
        show(chat("a", 0).copy(updatedAt = latest.updatedAt!! - 1), latest)
        text("Chat b · Flight options").assertExists()
        text("Travel").performClick()
        assertOrder("Chat b", "Chat a")
    }
}
