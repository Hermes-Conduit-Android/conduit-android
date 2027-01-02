package app.conduit.android.voice

import android.app.Application
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** The audio has 1,000 samples a second, each its own number, so a sample is a millisecond and tells where it is from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeptPcmPlayerTest {
    /** Plays only when told, and only what it was given. */
    private class FakeTrack(override val bufferCapacityInFrames: Int = 100, val startsOnlyWhenFull: Boolean = false) : PcmTrack {
        private val buffer = ArrayDeque<Int>()
        private val out = mutableListOf<Int>()
        private var head = 0L
        private var playing = false
        private var running = false
        var lastSpeed = 0f
        var flushes = 0
        var released = false
        @Volatile var broken = false
        var playOutOnLook = false
        override val playbackHeadPosition: Long get() = synchronized(this) {
            val seen = head
            if (playOutOnLook && playing) while (playOne() != null) {}
            seen
        }
        override fun setStartThresholdInFrames(frames: Int) {}
        override fun setSpeed(rate: Float) { lastSpeed = rate }
        override fun setOnFirstFramePlayed(onPlayed: () -> Unit) {}
        override fun play() = synchronized(this) { playing = true }
        override fun pause() = synchronized(this) { playing = false }
        override fun flush(): Unit = synchronized(this) { check(!playing); buffer.clear(); head = 0L; running = false; flushes++ }
        override fun stop() = pause()
        override fun release() { released = true }
        override fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int = synchronized(this) {
            if (broken) return -1
            val frames = minOf(length / 2, bufferCapacityInFrames - buffer.size)
            repeat(frames) { buffer += (bytes[offset + it * 2].toInt() and 0xFF) or (bytes[offset + it * 2 + 1].toInt() shl 8) }
            frames * 2
        }

        private fun playOne(): Int? = synchronized(this) {
            if (startsOnlyWhenFull && !running && buffer.size < bufferCapacityInFrames) return null
            if (!playing || buffer.isEmpty()) return null
            running = true; head++
            buffer.removeFirst().also { out += it }
        }

        /** Plays [frames] and returns them, waiting for the player to supply them. */
        fun listen(frames: Int): List<Int> {
            val heard = mutableListOf<Int>()
            waitUntil("$frames frames") { while (heard.size < frames) heard += playOne() ?: return@waitUntil false; true }
            return heard
        }
        fun isSilent(): Boolean { Thread.sleep(60); return playOne() == null }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val track = FakeTrack()
    private val files = mutableListOf<FileChannel>()
    private val changes = AtomicInteger()
    private val starts = AtomicInteger()
    private val players = mutableListOf<KeptPcmPlayer>()

    private fun player(track: FakeTrack = this.track, maxInMemory: Long = 1 shl 20, stallMs: Long = 3_000, openFile: () -> FileChannel = { KeptPcmPlayer.openFile(app) }) =
        KeptPcmPlayer(0, { starts.incrementAndGet() }, { changes.incrementAndGet() }, maxInMemory, stallMs, { _, _ -> track }) { openFile().also { files += it } }
            .also { players += it; it.start(1_000, 1f) }

    private fun audio(range: IntRange) = ByteArray(range.count() * 2) { val v = range.first + it / 2; (if (it % 2 == 0) v else v shr 8).toByte() }
    /** In pieces, as a socket brings it. */
    private fun KeptPcmPlayer.arrive(range: IntRange) = range.chunked(50).forEach { enqueue(audio(it.first()..it.last())) }
    private fun KeptPcmPlayer.allKept() = waitUntil("the file has it all") { files.singleOrNull()?.takeIf { it.isOpen }?.size() == arrivedBytes(this) }
    private fun arrivedBytes(player: KeptPcmPlayer): Long = org.robolectric.util.ReflectionHelpers.getField(player, "arrived")

    @OptIn(DelicateCoroutinesApi::class)
    private fun KeptPcmPlayer.finish(): Deferred<Unit> = GlobalScope.async(start = CoroutineStart.UNDISPATCHED) { drainAndFinish() }
    private fun Deferred<Unit>.ends() = runBlocking { withTimeout(5_000) { await() } }

    private fun assertLetGo(track: FakeTrack = this.track) {
        waitUntil("the track and the file are let go") { track.released && files.none { it.isOpen } }
        assertEquals(emptyList<String>(), app.cacheDir.list().orEmpty().toList())
    }

    @After fun stopAll() = players.forEach { it.stopNow() }

    @Test fun `plays what arrives in order, tells the exact length once all has, and ends once`() {
        val player = player(); player.expect(800)
        assertEquals(0f, player.progress!!.speed); assertEquals(0L, player.progress!!.reachMs)
        player.arrive(0..499)
        assertEquals((0..199).toList(), track.listen(200))
        player.progress!!.run { assertEquals(200L, positionMs); assertEquals(1f, speed); assertEquals(800L, durationMs); assertTrue(estimated); assertEquals(500L, reachMs) }
        assertEquals(0, changes.get())
        val end = player.finish()
        player.progress!!.run { assertEquals(500L, durationMs); assertFalse(estimated) }; assertEquals(1, changes.get())
        assertEquals((200..499).toList(), track.listen(300))
        end.ends(); assertLetGo()
        assertEquals(1, starts.get()); assertEquals(500L, player.progress!!.positionMs)
    }

    @Test fun `more audio than expected raises the length in few steps, and never leaves it behind`() {
        val player = player(); player.expect(2_000)
        val lengths = (0 until 20_000 step 50).map { player.arrive(it until it + 50); player.progress!!.run { assertTrue(durationMs!! >= reachMs); durationMs } }
        assertEquals(lengths.sorted(), lengths); assertTrue(lengths.distinct().size in 2..15)
        assertEquals(lengths.distinct().size - 1, changes.get())
        player.expect(1_000); assertEquals(lengths.last(), player.progress!!.durationMs)
    }

    @Test fun `waiting at the edge of what has arrived, its clock stands still until more comes`() {
        val player = player(stallMs = 100); player.expect(5_000)
        player.arrive(0..299); track.listen(100)
        player.seekTo(4_000); waitUntil("it waits") { player.progress!!.speed == 0f }
        waitUntil("it tells") { changes.get() == 1 }; assertEquals(300L, player.progress!!.positionMs); assertTrue(track.isSilent())
        player.arrive(300..399); assertEquals((300..399).toList(), track.listen(100))
        waitUntil("it waits again") { player.progress!!.positionMs == 400L && player.progress!!.speed == 0f }
        player.arrive(400..499); waitUntil("it goes on") { player.progress!!.speed == 1f }
        assertEquals((400..499).toList(), track.listen(100))
        player.finish().ends(); assertLetGo()
    }

    @Test fun `audio that comes while paused before the first sound tells that it can be moved`() {
        val player = player(); player.expect(5_000); player.pause()
        player.arrive(0..299); assertEquals(1, changes.get()); assertEquals(300L, player.progress!!.reachMs)
        player.seekTo(200); waitUntil("moved") { track.flushes == 1 }; player.resume()
        assertEquals((200..299).toList(), track.listen(100))
    }

    @Test fun `goes back and forward while playing`() {
        val player = player()
        player.arrive(0..999); player.finish(); track.listen(600)
        player.seekTo(100); assertEquals(100L, player.progress!!.positionMs)
        waitUntil("moved") { track.flushes == 1 }
        assertEquals((100..399).toList(), track.listen(300)); assertEquals(400L, player.progress!!.positionMs)
        player.seekTo(900); waitUntil("moved") { track.flushes == 2 }
        assertEquals((900..949).toList(), track.listen(50)); assertEquals(950L, player.progress!!.positionMs)
    }

    @Test fun `moved while paused, it stays silent and goes on from there`() {
        val player = player()
        player.arrive(0..999); player.finish(); track.listen(600)
        player.pause(); player.seekTo(250); waitUntil("moved") { track.flushes == 1 }
        assertTrue(track.isSilent()); assertEquals(250L, player.progress!!.positionMs)
        player.resume(); assertEquals((250..299).toList(), track.listen(50))
    }

    @Test fun `forward past what has arrived stops there and goes on as more comes`() {
        val player = player()
        player.arrive(0..299); track.listen(100)
        player.seekTo(15_100); waitUntil("moved") { track.flushes == 1 }
        assertEquals(300L, player.progress!!.positionMs); assertTrue(track.isSilent())
        player.arrive(300..399); assertEquals((300..399).toList(), track.listen(100))
        player.seekTo(Long.MAX_VALUE); assertEquals(400L, player.progress!!.positionMs); waitUntil("moved") { track.flushes == 2 }
        player.seekTo(-14_600); waitUntil("moved") { track.flushes == 3 }
        assertEquals((0..49).toList(), track.listen(50))
    }

    @Test fun `a few samples before the end still play on a track that starts only when full`() {
        val track = FakeTrack(startsOnlyWhenFull = true)
        val player = player(track, stallMs = 1_000)
        player.arrive(0..999); val end = player.finish(); track.listen(500)
        player.seekTo(990); waitUntil("moved") { track.flushes == 1 }
        assertEquals((990..999).toList(), track.listen(10))
        end.ends(); assertLetGo(track)
    }

    @Test fun `moved to its very end, it is over`() {
        val player = player()
        player.arrive(0..999); val end = player.finish(); track.listen(500)
        player.seekTo(1_000)
        end.ends(); assertLetGo()
    }

    @Test fun `back while the end drains plays on from there and ends once`() {
        val player = player()
        player.arrive(0..499); val end = player.finish(); track.listen(480)
        player.seekTo(300); waitUntil("moved") { track.flushes == 1 }
        assertEquals((300..489).toList(), track.listen(190)); assertFalse(end.isCompleted)
        track.listen(10); end.ends(); assertLetGo()
        player.seekTo(0); assertEquals(1, starts.get())
    }

    @Test fun `a new speed stays after a move, and the position keeps to the reply's own time`() {
        val player = player()
        player.arrive(0..999); player.finish(); track.listen(100)
        player.setRate(2f); player.seekTo(500); waitUntil("moved") { track.flushes == 1 }
        track.listen(100)
        assertEquals(2f, track.lastSpeed); assertEquals(2f, player.progress!!.speed); assertEquals(600L, player.progress!!.positionMs)
    }

    @Test fun `quick moves end up where the last one led`() {
        val player = player()
        player.arrive(0..999); player.finish(); track.listen(500)
        for (to in 0..400 step 10) player.seekTo(to.toLong())
        assertEquals(400L, player.progress!!.positionMs)
        waitUntil("moved") { org.robolectric.util.ReflectionHelpers.getField<Long?>(player, "seek") == null }
        assertEquals((400..449).toList(), track.listen(50))
    }

    @Test fun `stopped during a move, it lets go of everything and still knows it was heard`() {
        val player = player()
        player.arrive(0..999); player.finish(); track.listen(500); player.allKept()
        player.seekTo(100)
        assertTrue(player.stopAndReportPlayed()); assertLetGo()
    }

    @Test fun `moved back to before its first sample again, it was still heard`() {
        val player = player()
        player.arrive(0..999); track.listen(1); player.pause()
        player.seekTo(0); waitUntil("moved") { track.flushes == 1 }
        assertEquals(0L, track.playbackHeadPosition); assertTrue(player.hasPlaybackStarted()); assertTrue(player.stopAndReportPlayed())
        assertEquals(1, starts.get())
    }

    @Test fun `a track that breaks or stalls fails the reading and lets go of everything`() {
        val player = player()
        player.arrive(0..299); track.listen(100); player.allKept(); track.broken = true
        waitUntil("noticed") { runCatching { player.arrive(300..399) }.isFailure }; assertTrue(runCatching { player.finish().ends() }.exceptionOrNull() is IOException)
        assertLetGo(); assertTrue(runCatching { player.arrive(400..499) }.exceptionOrNull() is IOException)

        val stuck = FakeTrack()
        val second = player(stuck, stallMs = 100); second.arrive(0..299)
        assertTrue(runCatching { second.finish().ends() }.exceptionOrNull() is IOException); assertLetGo(stuck)
    }

    @Test fun `the first sound doesn't wait for storage`() {
        val storage = CountDownLatch(1)
        val player = player { storage.await(); KeptPcmPlayer.openFile(app) }
        player.arrive(0..299)
        assertEquals((0..299).toList(), track.listen(300))
        // What isn't in the file yet can still be gone back to.
        player.seekTo(100); assertEquals((100..199).toList(), track.listen(100))
        storage.countDown()
    }

    @Test fun `one packet that both ends seeking and extends the estimate tells once`() {
        val storage = CountDownLatch(1)
        val player = player(maxInMemory = 2_000) { storage.await(); KeptPcmPlayer.openFile(app) }
        try {
            player.expect(1_000)
            player.enqueue(audio(0..99))
            track.listen(100)
            waitUntil("first write recorded") { player.progress?.positionMs == 100L }
            player.pause()
            val before = changes.get()
            player.enqueue(audio(100..1099))
            assertEquals(before + 1, changes.get())
            assertEquals(0L, player.progress!!.reachMs)
            assertTrue(player.progress!!.durationMs!! > 1_000L)
        } finally {
            storage.countDown()
        }
    }

    @Test fun `without storage it reads on to the end and can't be moved`() {
        val player = player { throw IOException("full") }; player.expect(5_000)
        player.arrive(0..299); track.listen(100)
        waitUntil("gave up") { changes.get() == 1 }
        player.progress!!.run { assertEquals(0L, reachMs); assertEquals(5_000L, durationMs) }; player.seekTo(0)
        player.arrive(300..399); val end = player.finish()
        assertEquals((100..399).toList(), track.listen(300)); end.ends(); assertLetGo()
    }

    @Test fun `storage that fails after a move back leaves out only what it lost`() {
        val player = player()
        player.arrive(0..999); track.listen(500); player.allKept()
        files.single().close()
        player.seekTo(100); waitUntil("gave up") { player.progress!!.reachMs == 0L }
        val heard = track.listen(200)
        assertEquals((heard.first()..heard.first() + 199).toList(), heard); assertTrue(heard.first() in 400..600)
    }

    @Test fun `storage that fails after a move back, with nothing left in memory, goes on with what comes next`() {
        val player = player()
        player.arrive(0..999); track.listen(1_000); player.allKept()
        files.single().close()
        player.seekTo(100); waitUntil("gave up") { player.progress!!.reachMs == 0L }
        player.arrive(1_000..1_099); assertEquals((1_000..1_099).toList(), track.listen(100))
        player.finish().ends(); assertLetGo()
    }

    @Test fun `a clip that is over between two looks still tells that it started`() {
        val track = FakeTrack()
        val player = player(track)
        player.pause(); player.arrive(0..9); val end = player.finish()
        // It plays all of it while the player waits for its next look.
        waitUntil("supplied") { player.progress!!.positionMs == 0L && org.robolectric.util.ReflectionHelpers.getField<Long>(player, "written") == 20L }
        player.resume(); track.listen(10); end.ends()
        assertEquals(1, starts.get())
    }

    @Test fun `a clip that plays out within one look still tells that it started`() {
        val track = FakeTrack()
        val player = player(track)
        player.pause(); player.arrive(0..9); val end = player.finish()
        waitUntil("supplied") { player.progress!!.positionMs == 0L && org.robolectric.util.ReflectionHelpers.getField<Long>(player, "written") == 20L }
        track.playOutOnLook = true
        player.resume(); end.ends()
        assertEquals(1, starts.get())
    }

    @Test fun `audio arriving faster than it is heard, also after a move back, waits in the file and not in memory`() {
        val player = player(maxInMemory = 400)
        var next = 0
        fun arrive(count: Int) = repeat(count) { player.arrive(next until next + 50); next += 50; player.allKeptSoon() }
        track.let { arrive(1); it.listen(10) }
        arrive(20); player.seekTo(0); arrive(20)
        waitUntil("moved") { track.flushes == 1 }
        val end = player.finish()
        assertEquals((0 until next).toList(), track.listen(next)); end.ends(); assertTrue(player.progress!!.reachMs > 0)
    }
    private fun KeptPcmPlayer.allKeptSoon() { waitUntil("a file") { files.isNotEmpty() || track.playbackHeadPosition == 0L }; if (files.isNotEmpty()) allKept() }

    @Test fun `what is neither heard nor in the file is still limited`() {
        val player = player(maxInMemory = 400) { throw IOException("full") }
        assertTrue(runCatching { player.arrive(0..999) }.exceptionOrNull() is IOException)
        assertLetGo()
    }

    private companion object {
        fun waitUntil(what: String, condition: () -> Boolean) {
            val limit = System.nanoTime() + 5_000_000_000L
            while (!condition()) { check(System.nanoTime() < limit) { "Waited too long: $what" }; Thread.sleep(1) }
        }
    }
}
