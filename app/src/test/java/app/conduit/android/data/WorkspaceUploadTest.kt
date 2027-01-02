package app.conduit.android.data

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** What goes out for an uploaded file, and how a picked one is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkspaceUploadTest {
    @get:Rule val temp = TemporaryFolder()

    private val fields = buildJsonObject {
        put("root", "/w")
        put("name", "ñ \"a\".txt")
    }

    private fun file(size: Long): File = temp.newFile().also { made -> RandomAccessFile(made, "rw").use { it.setLength(size) } }

    @Test
    fun `the body is the fields and the file, as long as it says`() {
        listOf(0, 1, 2, 3, 4, 24 * 1024 - 1, 24 * 1024, 24 * 1024 + 1, 100_000).forEach { size ->
            val bytes = Random(size).nextBytes(size)
            var calls = 0
            val body = Base64FileBody(fields, "data", temp.newFile().apply { writeBytes(bytes) }) { calls++ }
            assertEquals(0, calls)
            // Twice: an expired sign-in sends it again.
            repeat(2) {
                val sent = Buffer().also(body::writeTo)
                assertEquals("$size", body.contentLength(), sent.size)
                val json = Json.parseToJsonElement(sent.readUtf8()).jsonObject
                assertEquals(fields, JsonObject(json - "data"))
                assertArrayEquals(bytes, Base64.getDecoder().decode(json.getValue("data").jsonPrimitive.content))
            }
            assertEquals(2, calls)
        }
    }

    @Test
    fun `the largest file goes out in small pieces, read as they are sent`() {
        val file = file(WorkspaceApi.MAX_UPLOAD_BYTES)
        val body = Base64FileBody(fields, "data", file)
        var total = 0L
        var largest = 0L
        val end = Buffer()
        object : Sink {
            override fun write(source: Buffer, byteCount: Long) {
                // The file's end changes once its start is out, which a body made beforehand would miss.
                if (total == 0L) RandomAccessFile(file, "rw").use { it.seek(file.length() - 1); it.write('!'.code) }
                largest = maxOf(largest, source.size)
                total += byteCount
                end.write(source, byteCount)
                end.skip(maxOf(0, end.size - 6))
            }
            override fun flush() = Unit
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer().use(body::writeTo)
        assertEquals(body.contentLength(), total)
        assertTrue("$largest bytes at once", largest <= 64 * 1024)
        assertEquals("IQ==\"}", end.readUtf8())
    }

    @Test
    fun `the bytes read decide, whatever size was declared`() = runBlocking {
        val limit = 1000L
        val copy = temp.newFile()
        suspend fun copied(size: Int, declared: Long?) =
            PickedFile("a", declared) { ByteArray(size).inputStream() }.copyTo(copy, limit)
        listOf(null, -1L, 0L).forEach { declared ->
            assertEquals(CopyOutcome.TooLarge, copied(1001, declared))
            assertTrue(copy.length() <= limit)
            assertEquals(CopyOutcome.Copied, copied(1000, declared))
            assertEquals(1000L, copy.length())
            assertEquals(CopyOutcome.Copied, copied(0, declared))
            assertEquals(0L, copy.length())
        }
        assertEquals(CopyOutcome.TooLarge, copied(1001, 5))
        assertEquals(CopyOutcome.Copied, copied(6, 5))
        assertEquals("cut short", CopyOutcome.Failed, copied(4, 5))
    }

    @Test
    fun `a copy that ends after it was stopped is deleted, even before its app is told`() = runBlocking {
        val copy = File(temp.root, "copy")
        val opening = CountDownLatch(1)
        val open = CountDownLatch(1)
        lateinit var told: CancellationSignal
        val job = launch(Dispatchers.Default) {
            PickedFile("a", 4) { signal ->
                told = signal
                opening.countDown()
                open.await(30, TimeUnit.SECONDS)
                "part".byteInputStream()
            }.copyTo(copy, 100)
        }
        assertTrue(opening.await(10, TimeUnit.SECONDS))
        // With every other IO thread taken, the app is told only when the copy lets go of its own.
        val free = CountDownLatch(1)
        val others = maxOf(64, Runtime.getRuntime().availableProcessors()) - 1
        val taken = CountDownLatch(others)
        repeat(others) { launch(Dispatchers.IO) { taken.countDown(); free.await(30, TimeUnit.SECONDS) } }
        assertTrue(taken.await(10, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertFalse(told.isCanceled)
        open.countDown()
        withTimeout(10_000) { while (!told.isCanceled) delay(5) }
        free.countDown()
        assertFalse(copy.exists())
    }

    /** A provider that sends "part" and then ends it, well or not. Robolectric's pipes don't carry the error themselves. */
    class Cloud : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = null
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = File.createTempFile("cloud", null, context!!.cacheDir).apply { writeText("part") }
            return object : ParcelFileDescriptor(open(file, MODE_READ_ONLY)) {
                override fun checkError() {
                    if (uri.lastPathSegment == "fails") throw IOException("lost the network")
                }
            }
        }
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Test
    fun `a provider that fails halfway isn't taken for the end of the file`() = runBlocking {
        Robolectric.setupContentProvider(Cloud::class.java, "cloud")
        val copy = temp.newFile()
        suspend fun copied(name: String) = PickedFile
            .of(RuntimeEnvironment.getApplication().contentResolver, Uri.parse("content://cloud/$name"), CancellationSignal())
            .copyTo(copy, 100)
        assertEquals(CopyOutcome.Copied, copied("ends"))
        assertEquals("part", copy.readText())
        assertEquals(CopyOutcome.Failed, copied("fails"))
    }

    @Test
    fun `a file that can't be opened or read isn't copied, and is always closed`() = runBlocking {
        val copy = temp.newFile()
        var closed = 0
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("gone")
            override fun close() { closed++ }
        }
        assertEquals(CopyOutcome.Failed, PickedFile("a", 1) { broken }.copyTo(copy, 10))
        assertEquals(1, closed)
        assertEquals(CopyOutcome.Failed, PickedFile("a", 1) { null }.copyTo(copy, 10))
        assertEquals(CopyOutcome.Failed, PickedFile("a", 1) { throw SecurityException() }.copyTo(copy, 10))
    }
}
