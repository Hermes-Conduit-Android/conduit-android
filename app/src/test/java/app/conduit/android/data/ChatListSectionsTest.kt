package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The Chats list's saved open/closed sections (see ChatListSections.kt). */
class ChatListSectionsTest {

    // --- a first launch closes Last 7 days and Older (iOS collapsedByDefault) ---

    @Test
    fun `nothing saved is the two older sections closed`() {
        assertEquals(setOf("lastSevenDays", "older"), ChatListSections.collapsed(null))
    }

    @Test
    fun `pinned and the recent days start open`() {
        val collapsed = ChatListSections.collapsed(null)
        assertFalse(collapsed.contains("pinned"))
        assertFalse(collapsed.contains("today"))
        assertFalse(collapsed.contains("yesterday"))
    }

    // --- reading what was saved ---

    @Test
    fun `a saved value names the closed sections`() {
        assertEquals(
            setOf("lastSevenDays", "older"),
            ChatListSections.collapsed("lastSevenDays,older"),
        )
        assertEquals(setOf("today"), ChatListSections.collapsed("today"))
    }

    @Test
    fun `an empty value is every section open`() {
        assertEquals(emptySet<String>(), ChatListSections.collapsed(""))
    }

    @Test
    fun `an unknown name is dropped`() {
        assertEquals(
            setOf("today"),
            ChatListSections.collapsed("today,someday,nextWeek"),
        )
    }

    @Test fun `folded folders survive a restart`() {
        val collapsed = setOf("folders", "today")
        assertEquals(collapsed, ChatListSections.collapsed(ChatListSections.stored(collapsed)))
    }

    // --- writing it back ---

    @Test
    fun `the saved value lists the sections in list order`() {
        assertEquals("lastSevenDays,older", ChatListSections.stored(setOf("older", "lastSevenDays")))
        assertEquals("pinned,lastSevenDays", ChatListSections.stored(setOf("lastSevenDays", "pinned")))
        assertEquals("", ChatListSections.stored(emptySet()))
    }

    @Test
    fun `a value reads back as it was saved`() {
        val collapsed = setOf("yesterday", "older")
        assertEquals(collapsed, ChatListSections.collapsed(ChatListSections.stored(collapsed)))
    }

    @Test
    fun `a closed projects shelf reads back closed`() {
        val collapsed = setOf("projects_shelf")
        assertEquals(collapsed, ChatListSections.collapsed(ChatListSections.stored(collapsed)))
    }
}
