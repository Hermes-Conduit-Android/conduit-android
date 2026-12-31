package app.conduit.android.launch

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * The bridge between a card reader and the open mini app that asked to emulate
 * a card ([MiniAppNfc.emulate]). Android starts this service when a reader
 * sends a command to an AID the page registered; the command goes to the page
 * as an event and the page's answer goes back through [answer]. With no page
 * open it answers 6F00 (no specific diagnosis), and when emulation stops its
 * AIDs are removed so Android stops bringing this service up.
 */
object MiniAppHce {
    /** Set by the running service: sends one answer to the reader. */
    @Volatile
    var answer: ((ByteArray) -> Unit)? = null

    /** Set by the open page: receives the command as hex, calls the answer with hex. */
    @Volatile
    var handler: ((String, (String) -> Unit) -> Unit)? = null

    private val UNSUPPORTED = byteArrayOf(0x6F, 0x00)

    /** Called by the service for each command. Returns bytes to answer at once, or null when the page answers. */
    fun command(apdu: ByteArray): ByteArray? {
        val page = handler ?: return UNSUPPORTED
        val send = answer ?: return UNSUPPORTED
        page(MiniAppNfc.hex(apdu)) { reply ->
            val bytes = bytes(reply)
            runCatching { send(bytes ?: UNSUPPORTED) }
        }
        return null
    }

    private fun bytes(hex: String): ByteArray? {
        val text = hex.trim()
        if (text.isEmpty() || text.length % 2 != 0) return null
        return runCatching { ByteArray(text.length / 2) { index -> text.substring(index * 2, index * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }
}

class MiniAppHceService : HostApduService() {
    override fun onCreate() {
        super.onCreate()
        MiniAppHce.answer = { bytes -> sendResponseApdu(bytes) }
    }

    override fun onDestroy() {
        MiniAppHce.answer = null
        super.onDestroy()
    }

    override fun processCommandApdu(apdu: ByteArray?, extras: Bundle?): ByteArray? {
        if (apdu == null) return byteArrayOf(0x6F, 0x00)
        return MiniAppHce.command(apdu)
    }

    override fun onDeactivated(reason: Int) = Unit
}
