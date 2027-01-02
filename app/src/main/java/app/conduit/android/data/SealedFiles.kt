package app.conduit.android.data

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The offline copy's files, each sealed with AES-256-GCM. A file is a row of sections that open one
 * by one, so a chat's summary is read without its messages. A file an older build wrote is plain
 * text; it reads as one section, and [isSealed] tells it apart until it is written again.
 *
 * With no [key] at all files stay plain text, as most tests want them.
 */
class SealedFiles(private val key: ChatKey? = null) {

    val seals: Boolean get() = key != null

    /** The file is damaged, or sealed with a key that is gone. */
    class Unreadable(cause: Throwable?) : IOException(cause)

    /**
     * The memory files are opened in. A search gives each of its threads one and opens hundreds of
     * chats in it: new arrays for every chat took most of its time.
     */
    class Buffers {
        internal var sealed = ByteArray(0)
        internal var packed = ByteArray(0)
        internal var bytes = ByteArray(BUFFER_BYTES)
        private var chars = CharBuffer.allocate(0)
        private val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)

        /** The first [size] of [bytes] as text, valid until the next file is opened. */
        internal fun text(size: Int): CharSequence {
            if (chars.capacity() < size) chars = CharBuffer.allocate(roomy(size))
            chars.clear()
            decoder.reset()
            decoder.decode(ByteBuffer.wrap(bytes, 0, size), chars, true)
            decoder.flush(chars)
            return Letters(chars.array(), chars.position())
        }
    }

    private class Letters(private val array: CharArray, override val length: Int) : CharSequence {
        override fun get(index: Int): Char = array[index]
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = String(array, startIndex, endIndex - startIndex)
        override fun toString(): String = String(array, 0, length)
    }

    /**
     * The first [count] sections, or null when there is no file or no key to open it with now.
     * @throws Unreadable when the file can never be read, so the caller can delete it.
     */
    fun read(file: File, count: Int = Int.MAX_VALUE): List<String>? {
        val buffers = Buffers()
        val sections = mutableListOf<String>()
        val isRead = read(file, count, buffers) { _, size -> sections += String(buffers.bytes, 0, size, Charsets.UTF_8) }
        return sections.takeIf { isRead }
    }

    /** As [read], but [take] gets each section's number and its size in [buffers]. False where that gives null. */
    fun read(file: File, count: Int, buffers: Buffers, take: (index: Int, size: Int) -> Unit): Boolean {
        if (!file.isFile) return false
        try {
            DataInputStream(file.inputStream()).use { input ->
                val start = ByteArray(MAGIC.size)
                val read = input.readUpTo(start)
                if (read < MAGIC.size || !start.contentEquals(MAGIC)) {
                    val text = start.copyOf(read) + input.readBytes()
                    buffers.bytes = text
                    take(0, text.size)
                    return true
                }
                val key = key?.get() ?: return false
                val total = try {
                    input.readUnsignedByte()
                } catch (e: EOFException) {
                    throw Damaged(e)
                }
                if (total == 0) throw Damaged()
                for (index in 0 until minOf(total, count)) {
                    val size = try {
                        input.readInt()
                    } catch (e: EOFException) {
                        throw Damaged(e)
                    }
                    if (size !in NONCE_BYTES..file.length().toInt()) throw Damaged()
                    if (buffers.sealed.size < size) buffers.sealed = ByteArray(roomy(size))
                    try {
                        input.readFully(buffers.sealed, 0, size)
                    } catch (e: EOFException) {
                        throw Damaged(e)
                    }
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, buffers.sealed, 0, NONCE_BYTES))
                    cipher.updateAAD(place(file, index, total))
                    if (buffers.packed.size < size) buffers.packed = ByteArray(roomy(size))
                    val packed = cipher.doFinal(buffers.sealed, NONCE_BYTES, size - NONCE_BYTES, buffers.packed)
                    take(index, inflate(buffers, packed))
                }
                return true
            }
        } catch (e: FileNotFoundException) {
            return false // deleted meanwhile
        } catch (e: Damaged) {
            throw Unreadable(e.cause ?: e)
        } catch (e: GeneralSecurityException) {
            throw Unreadable(e)
        } catch (e: DataFormatException) {
            throw Unreadable(e)
        } catch (e: IOException) {
            // A disk that failed to read now may work later: not a damaged file, so nothing deletes it.
            return false
        }
    }

    /** The bytes inside a file that are not sealed: a section that won't open, or one cut short. */
    private class Damaged(cause: Throwable? = null) : Exception(cause)

    /** The file is there but can't be opened or replaced now: what is in it isn't known, so nothing may take its place. */
    fun isLocked(file: File): Boolean = key != null && file.isFile && key.get() == null

    /** Replaces the file in one step; on any failure what was there stays. */
    @Synchronized
    fun write(file: File, vararg sections: String): Boolean {
        val data = bytesFor(file, *sections) ?: return false
        return writeBytes(file, data)
    }

    /** What [write] would put on disk for [file]; null when it can't be sealed now. */
    fun bytesFor(file: File, vararg sections: String): ByteArray? = try {
        if (key == null) sections.single().toByteArray() else seal(file, key.get() ?: return null, sections)
    } catch (e: GeneralSecurityException) {
        null
    }

    /** Puts [bytes] in [file] in one step; on any failure what was there stays. */
    @Synchronized
    fun writeBytes(file: File, bytes: ByteArray): Boolean {
        val temp = File(file.parentFile, file.name + TEMP)
        return try {
            file.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                // On disk before it takes the old file's place, so a power cut can't leave an empty one.
                out.fd.sync()
            }
            temp.renameTo(file)
        } catch (e: IOException) {
            false
        }.also { if (!it) temp.delete() }
    }

    /** Seals a one-section file an older build left readable, keeping its age. True once it is sealed. */
    @Synchronized
    fun sealInPlace(file: File): Boolean {
        val modified = file.lastModified()
        val text = runCatching { read(file) }.getOrNull()?.singleOrNull() ?: return false
        return write(file, text).also { if (it) file.setLastModified(modified) }
    }

    /** Deletes what a write that never finished left: under the lock, no write is under way. */
    @Synchronized
    fun dropLeftover(file: File) {
        if (file.name.endsWith(TEMP)) file.delete()
    }

    /** Runs [wipe], then drops the key, so a block the storage hasn't erased yet can't be read either. */
    @Synchronized
    fun wipe(wipe: () -> Unit) {
        wipe()
        key?.forget()
    }

    fun isSealed(file: File): Boolean = runCatching {
        val start = ByteArray(MAGIC.size)
        file.inputStream().use { it.readUpTo(start) } == MAGIC.size && start.contentEquals(MAGIC)
    }.getOrDefault(false)

    private fun seal(file: File, key: SecretKey, sections: Array<out String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.write(MAGIC)
        out.writeByte(sections.size)
        sections.forEachIndexed { index, text ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(place(file, index, sections.size))
            val sealed = cipher.doFinal(deflate(text))
            out.writeInt(NONCE_BYTES + sealed.size)
            out.write(nonce)
            out.write(sealed)
        }
        return bytes.toByteArray()
    }

    /** Which section of which file this is, so none opens in another's place. */
    private fun place(file: File, index: Int, total: Int) = "${file.name}/$index/$total".toByteArray()

    private fun deflate(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED, true)
        try {
            DeflaterOutputStream(out, deflater).use { it.write(text.toByteArray()) }
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    /** Unpacks the first [packed] bytes of [Buffers.packed] into [Buffers.bytes], and gives how many came out. */
    private fun inflate(buffers: Buffers, packed: Int): Int {
        val inflater = Inflater(true)
        try {
            inflater.setInput(buffers.packed, 0, packed)
            var size = 0
            while (!inflater.finished()) {
                if (size == buffers.bytes.size) buffers.bytes = buffers.bytes.copyOf(size * 2)
                val more = inflater.inflate(buffers.bytes, size, buffers.bytes.size - size)
                if (more == 0 && !inflater.finished()) throw Damaged()
                size += more
            }
            return size
        } finally {
            inflater.end()
        }
    }

    private companion object {
        /** Not how any JSON text starts. */
        val MAGIC = byteArrayOf(0x43, 0x43, 0x53, 0x01)
        const val TEMP = ".tmp"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val BUFFER_BYTES = 16 * 1024
        val random = SecureRandom()

        /** Room for [size] and for somewhat larger files after it. */
        fun roomy(size: Int): Int = maxOf(BUFFER_BYTES, size + size / 2)

        /** As many bytes as there are, up to the array's size (`readNBytes` needs API 33). */
        fun InputStream.readUpTo(into: ByteArray): Int {
            var at = 0
            while (at < into.size) {
                val n = read(into, at, into.size - at)
                if (n < 0) break
                at += n
            }
            return at
        }
    }
}
