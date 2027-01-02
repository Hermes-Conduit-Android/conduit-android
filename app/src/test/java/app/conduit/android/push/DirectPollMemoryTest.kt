package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectPollMemoryTest {

    @Test
    fun `claim deduplicates seen ids and rejects blank keys`() {
        val memory = DirectPollMemory(maxKeys = 10)
        assertFalse(memory.claim(""))
        assertFalse(memory.claim("   "))
        assertTrue(memory.claim("wait:default:1"))
        assertFalse(memory.claim("wait:default:1"))
        assertTrue(memory.hasSeen("wait:default:1"))
        assertEquals(1, memory.size())
    }

    @Test
    fun `bounded window evicts oldest key when full`() {
        val store = InMemoryPushStore()
        val memory = DirectPollMemory(store = store, maxKeys = 3)

        assertTrue(memory.claim("a"))
        assertTrue(memory.claim("b"))
        assertTrue(memory.claim("c"))
        assertTrue(memory.claim("d"))

        assertEquals(3, memory.size())
        assertFalse(memory.hasSeen("a"))
        assertTrue(memory.hasSeen("b"))
        assertTrue(memory.hasSeen("c"))
        assertTrue(memory.hasSeen("d"))
        assertEquals(listOf("b", "c", "d"), store.directPollMemory)
    }

    @Test
    fun `a waiting approval is not announced again after a thousand other alerts`() {
        val store = InMemoryPushStore()
        val memory = DirectPollMemory(store)
        assertTrue(memory.claim("wait:default:1"))
        repeat(1_000) { memory.claim("reply:default:$it") }

        assertFalse(memory.claim("wait:default:1"))
        assertFalse(DirectPollMemory(store).claim("wait:default:1"))
    }

    @Test
    fun `persisted ids survive fresh memory instance across process restart`() {
        val store = InMemoryPushStore()
        val firstRun = DirectPollMemory(store = store, maxKeys = 16)
        assertTrue(firstRun.claim("wait:work:42"))
        assertTrue(firstRun.claim("pulse:99"))

        val restarted = DirectPollMemory(store = store, maxKeys = 16)
        assertFalse(restarted.claim("wait:work:42"))
        assertFalse(restarted.claim("pulse:99"))
        assertTrue(restarted.claim("wait:work:43"))

        restarted.clear()
        assertEquals(0, restarted.size())
        assertTrue(store.directPollMemory.isEmpty())
        assertTrue(restarted.claim("wait:work:42"))
    }
}
