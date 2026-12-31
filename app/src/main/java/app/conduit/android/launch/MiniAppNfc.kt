package app.conduit.android.launch

import android.app.Activity
import android.content.ComponentName
import android.net.Uri
import android.nfc.FormatException
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.NfcManager
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * NFC for one open mini app, from `hermes.device.nfc`, `nfcEmulate` and
 * `nfcReply`: reading and writing tags the user holds to the phone while the
 * page is open, and emulating a card whose AIDs the page names. Card emulation
 * goes through Conduit's [MiniAppHceService], asks Android 12 or newer for
 * dynamic AIDs, and only while this page is open.
 */
internal class MiniAppNfc(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private var pending: PendingApdu? = null

    private class PendingApdu(val id: String, val answer: (String) -> Unit)

    private fun adapter(): NfcAdapter? = runCatching { activity.getSystemService(NfcManager::class.java)?.defaultAdapter }.getOrNull()

    /** Reads tags the user holds to the phone, or writes [options]' message to the next one. */
    fun nfc(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val adapter = adapter() ?: throw MiniAppRefusal(tr("This phone has no NFC."))
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) throw MiniAppRefusal(tr("Turn NFC on, then try again."))
        val write = options.optString("op") == "write"
        val message = if (write) buildMessage(options) else null
        val encoding = MiniAppNet.encodingOf(options)
        val closed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val callback = NfcAdapter.ReaderCallback { tag ->
            if (closed.get()) return@ReaderCallback
            scope.launch { handle(adapter, tag, message, encoding, closed, send) }
        }
        try {
            adapter.enableReaderMode(activity, callback, READER_FLAGS, null)
        } catch (_: SecurityException) {
            scope.cancel()
            throw MiniAppRefusal(tr("Conduit can't read NFC tags. Check NFC is on, then try again."))
        }
        return {
            if (closed.compareAndSet(false, true)) {
                runCatching { adapter.disableReaderMode(activity) }
                scope.cancel()
            }
        }
    }

    private fun handle(adapter: NfcAdapter, tag: Tag, message: NdefMessage?, encoding: String, closed: AtomicBoolean, send: (JSONObject) -> Unit) {
        if (closed.get()) return
        val technologies = JSONArray()
        tag.techList.orEmpty().forEach { technologies.put(it.substringAfterLast('.').replaceFirstChar(Char::lowercase)) }
        if (message != null) {
            val problem = writeTag(tag, message)
            emit(send, closed) { if (problem != null) it.put("error", problem) else it.put("written", true) }
            return
        }
        val records = JSONArray()
        var problem: String? = null
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                ndef.ndefMessage?.records?.forEach { record -> records.put(recordJson(record, encoding)) }
            } catch (_: IOException) {
                problem = tr("The tag went away before it could be read.")
            } catch (_: FormatException) {
                problem = tr("That tag isn't formatted for text or links.")
            } finally {
                runCatching { ndef.close() }
            }
        }
        val id = tag.id?.joinToString("") { "%02X".format(it) } ?: JSONObject.NULL
        emit(send, closed) {
            if (problem != null) it.put("error", problem)
            else it.put("id", id).put("technologies", technologies).put("records", records)
        }
    }

    private fun writeTag(tag: Tag, message: NdefMessage): String? {
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            return try {
                ndef.connect()
                if (!ndef.isWritable) tr("That tag can't be written to.")
                else {
                    ndef.writeNdefMessage(message)
                    null
                }
            } catch (_: IOException) {
                tr("The tag went away before it could be written.")
            } catch (_: FormatException) {
                tr("That tag can't be written to.")
            } finally {
                runCatching { ndef.close() }
            }
        }
        val formatable = NdefFormatable.get(tag) ?: return tr("That tag can't be written to.")
        return try {
            formatable.connect()
            formatable.format(message)
            null
        } catch (_: IOException) {
            tr("The tag went away before it could be written.")
        } catch (_: FormatException) {
            tr("That tag can't be written to.")
        } finally {
            runCatching { formatable.close() }
        }
    }

    private fun buildMessage(options: JSONObject): NdefMessage {
        val text = options.optString("text")
        val url = options.optString("url")
        val mime = options.optString("mime")
        return when {
            text.isNotEmpty() -> NdefMessage(NdefRecord.createTextRecord("en", text))
            url.isNotEmpty() -> NdefMessage(NdefRecord.createUri(Uri.parse(url)))
            mime.isNotEmpty() -> NdefMessage(NdefRecord.createMime(mime, MiniAppNet.decode(options.optString("data"), MiniAppNet.encodingOf(options))))
            else -> throw MiniAppRefusal(tr("Give text, a link or a mime type with data to write."))
        }
    }

    /** Starts emulating a card for the AIDs in [options]; a reader's commands arrive as events. */
    fun emulate(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        if (Build.VERSION.SDK_INT < 31) throw MiniAppRefusal(tr("Card emulation needs Android 12 or newer."))
        val adapter = adapter() ?: throw MiniAppRefusal(tr("This phone has no NFC."))
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) throw MiniAppRefusal(tr("Turn NFC on, then try again."))
        val given = options.optJSONArray("aids") ?: throw MiniAppRefusal(tr("Give the AIDs the card answers to, as hex strings."))
        if (given.length() == 0) throw MiniAppRefusal(tr("Give the AIDs the card answers to, as hex strings."))
        val aids = List(minOf(given.length(), MAX_AIDS)) { index -> aid(given.optString(index)) }
        val emulation = CardEmulation.getInstance(adapter)
        val component = ComponentName(activity, MiniAppHceService::class.java)
        val registered = runCatching { emulation.registerAidsForService(component, CardEmulation.CATEGORY_OTHER, aids) }.getOrDefault(false)
        if (!registered) {
            throw MiniAppRefusal(tr("The phone didn't accept those AIDs. AIDs are 10 to 32 hex characters."))
        }
        val preferred = runCatching { emulation.setPreferredService(activity, component) }.getOrDefault(false)
        if (!preferred) {
            runCatching { emulation.removeAidsForService(component, CardEmulation.CATEGORY_OTHER) }
            throw MiniAppRefusal(tr("The phone can't emulate a card right now."))
        }
        val closed = AtomicBoolean(false)
        var exchanges = 0
        MiniAppHce.handler = { apdu, answer ->
            val id = "a" + (++exchanges)
            pending = PendingApdu(id, answer)
            emit(send, closed) { it.put("id", id).put("apdu", apdu) }
        }
        return {
            if (closed.compareAndSet(false, true)) {
                MiniAppHce.handler = null
                pending = null
                runCatching { emulation.unsetPreferredService(activity) }
                runCatching { emulation.removeAidsForService(component, CardEmulation.CATEGORY_OTHER) }
            }
        }
    }

    /** Sends the page's answer to the reader's last command. */
    fun reply(options: JSONObject): JSONObject {
        val current = pending ?: throw MiniAppRefusal(tr("No card reader is waiting for an answer."))
        val wanted = options.optString("id")
        if (wanted.isNotEmpty() && wanted != current.id) throw MiniAppRefusal(tr("That card exchange has ended."))
        val data = options.optString("data")
        if (!HEX.matches(data)) throw MiniAppRefusal(tr("Give the card's answer as hex, like 6F00."))
        pending = null
        current.answer(data)
        return JSONObject().put("id", current.id)
    }

    /** The page is gone: forgets any card exchange waiting for an answer. */
    fun close() {
        MiniAppHce.handler = null
        pending = null
    }

    private fun emit(send: (JSONObject) -> Unit, closed: AtomicBoolean, build: (JSONObject) -> JSONObject) {
        if (closed.get()) return
        main.post { if (!closed.get()) runCatching { send(build(JSONObject())) } }
    }

    private fun recordJson(record: NdefRecord, encoding: String): JSONObject {
        val payload = record.payload ?: ByteArray(0)
        if (record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type?.contentEquals(NdefRecord.RTD_TEXT) == true) {
            record.toUri()?.let { return JSONObject().put("type", "url").put("url", it.toString()) }
            return JSONObject().put("type", "text").put("text", text(payload))
        }
        record.toUri()?.let { return JSONObject().put("type", "url").put("url", it.toString()) }
        val mime = record.toMimeType()
        if (mime != null) {
            return JSONObject().put("type", "mime").put("mime", mime).put("data", MiniAppNet.encode(payload, MiniAppNet.BASE64))
        }
        return JSONObject()
            .put("type", "bytes")
            .put("tnf", record.tnf)
            .put("recordType", record.type?.let { hex(it) } ?: JSONObject.NULL)
            .put("data", MiniAppNet.encode(payload, MiniAppNet.BASE64))
    }

    /** A text record's payload: a status byte, the language code, then the text. */
    private fun text(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val status = payload[0].toInt() and 0xFF
        val languageLength = status and 0x3F
        val start = 1 + languageLength
        if (start >= payload.size) return ""
        val body = payload.copyOfRange(start, payload.size)
        val charset = if (status and 0x80 != 0) Charsets.UTF_16 else Charsets.UTF_8
        return String(body, charset)
    }

    companion object {
        private const val MAX_AIDS = 32
        private const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        private val HEX = Regex("^([0-9A-Fa-f]{2})+$")

        internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

        private fun aid(value: String): String {
            val text = value.trim().uppercase()
            if (!HEX.matches(text) || text.length !in 10..32) {
                throw MiniAppRefusal(tr("AIDs are 10 to 32 hex characters."))
            }
            return text
        }
    }
}
