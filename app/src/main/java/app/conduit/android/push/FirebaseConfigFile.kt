package app.conduit.android.push

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads a `google-services.json` chosen from the system file picker
 * (`ActivityResultContracts.OpenDocument`), so importing the file does not
 * mean pasting its text by hand.
 *
 * The picker hands back a `content://` stream from whichever app owns the
 * file, and that stream is unbounded: a real `google-services.json` is a
 * couple of kilobytes, so anything past [MAXIMUM_BYTES] is the wrong file and
 * is refused rather than read into memory. Pure enough to unit-test: it takes
 * an [InputStream] and returns the text, or null when the file is too large,
 * empty, or unreadable.
 */
object FirebaseConfigFile {
    /**
     * The largest file worth parsing. A `google-services.json` from the
     * Firebase console is ~1–3 KB; 256 KB leaves room for a hand-reformatted
     * one while still catching "I picked the wrong file".
     */
    const val MAXIMUM_BYTES = 256 * 1024

    /** The file's UTF-8 text, or null when it is empty, too large, or unreadable. */
    fun read(stream: InputStream, maximumBytes: Int = MAXIMUM_BYTES): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val n = try {
                stream.read(chunk)
            } catch (e: Exception) {
                return null
            }
            if (n < 0) break
            if (n == 0) continue
            if (buffer.size() + n > maximumBytes) return null
            buffer.write(chunk, 0, n)
        }
        val bytes = buffer.toByteArray()
        if (bytes.isEmpty()) return null
        return try {
            bytes.toString(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
