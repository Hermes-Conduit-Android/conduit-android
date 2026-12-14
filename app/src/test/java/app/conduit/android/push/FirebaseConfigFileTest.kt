package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** Reading a picked `google-services.json` without trusting its size (see [FirebaseConfigFile]). */
class FirebaseConfigFileTest {

    @Test
    fun `reads the file's text`() {
        val json = """{"project_info":{"project_id":"example"}}"""
        assertEquals(json, FirebaseConfigFile.read(ByteArrayInputStream(json.toByteArray())))
    }

    @Test
    fun `refuses a file larger than the cap`() {
        val big = ByteArray(FirebaseConfigFile.MAXIMUM_BYTES + 1) { 'x'.code.toByte() }
        assertNull(FirebaseConfigFile.read(ByteArrayInputStream(big)))
    }

    @Test
    fun `accepts a file exactly at the cap`() {
        val exact = ByteArray(FirebaseConfigFile.MAXIMUM_BYTES) { 'x'.code.toByte() }
        assertEquals(FirebaseConfigFile.MAXIMUM_BYTES, FirebaseConfigFile.read(ByteArrayInputStream(exact))?.length)
    }

    @Test
    fun `refuses an empty file`() {
        assertNull(FirebaseConfigFile.read(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun `refuses an unreadable stream instead of throwing`() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("provider went away")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("provider went away")
        }
        assertNull(FirebaseConfigFile.read(broken))
    }

    @Test
    fun `decodes UTF-8`() {
        val text = """{"project_id":"專案"}"""
        assertEquals(text, FirebaseConfigFile.read(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))))
    }
}
