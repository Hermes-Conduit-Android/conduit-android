package app.conduit.android.launch

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * USB and MIDI devices for one open mini app, from `hermes.device.usb` and
 * `hermes.device.midi` / `midiListen`. USB devices are opened only after
 * Android's own permission prompt for that device; MIDI devices need no
 * Android permission and are opened by their id from `list`. The app works
 * with one opened device at a time per id, closes them when it stops or
 * leaves, and the phone refuses anything the kernel or another app holds.
 */
internal class MiniAppUsb(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private val opened = mutableMapOf<String, OpenedUsb>()
    private val pendingUsb = mutableListOf<() -> Unit>()
    private val pendingMidi = mutableListOf<(String) -> Unit>()
    private var midiGeneration = 0
    private var usbStopReason: String? = null
    private var midiStopReason: String? = null
    private val midi = mutableMapOf<Int, OpenedMidi>()
    private val midiListeners = mutableListOf<() -> Unit>()

    private class OpenedUsb(val device: UsbDevice, val connection: UsbDeviceConnection)
    private class OpenedMidi(val info: MidiDeviceInfo, val device: MidiDevice) {
        var input: MidiInputPort? = null
    }

    // ---- USB

    suspend fun usb(options: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        when (val op = options.optString("op").ifEmpty { "list" }) {
            "list" -> list()
            "open" -> openDevice(options)
            "control" -> control(options)
            "bulk" -> bulk(options)
            "close" -> {
                val id = options.optString("id")
                val closed = synchronized(this) { opened.remove(id) }
                closed?.let { runCatching { it.connection.close() } }
                JSONObject().put("closed", true)
            }
            else -> throw MiniAppRefusal(tr("Ask to list, open, control, bulk or close USB devices."))
        }
    }

    private fun manager(): UsbManager =
        activity.applicationContext.getSystemService(UsbManager::class.java) ?: throw MiniAppRefusal(tr("This phone can't use USB devices."))

    private fun list(): JSONObject {
        val manager = manager()
        val items = JSONArray()
        runCatching { manager.deviceList }.getOrNull().orEmpty().values.forEach { device -> items.put(deviceJson(manager, device)) }
        return JSONObject().put("items", items)
    }

    private fun deviceJson(manager: UsbManager, device: UsbDevice): JSONObject {
        val name = runCatching { device.productName }.getOrNull()?.takeIf { it.isNotBlank() } ?: tr("USB device")
        return JSONObject()
            .put("id", address(device))
            .put("name", name)
            .put("manufacturer", runCatching { device.manufacturerName }.getOrNull() ?: JSONObject.NULL)
            .put("vendorId", device.vendorId)
            .put("productId", device.productId)
            .put("permission", manager.hasPermission(device))
            .put("interfaces", interfaces(device))
    }

    private fun interfaces(device: UsbDevice): JSONArray {
        val list = JSONArray()
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index)
            val endpoints = JSONArray()
            for (port in 0 until iface.endpointCount) {
                val endpoint = iface.getEndpoint(port)
                endpoints.put(
                    JSONObject()
                        .put("address", endpoint.address)
                        .put("direction", if ((endpoint.address and UsbConstants.USB_ENDPOINT_DIR_MASK) == UsbConstants.USB_DIR_IN) "in" else "out")
                        .put("type", endpointType(endpoint.type))
                        .put("maxPacketSize", endpoint.maxPacketSize),
                )
            }
            list.put(
                JSONObject()
                    .put("index", index)
                    .put("class", interfaceClass(iface.interfaceClass))
                    .put("subclass", iface.interfaceSubclass)
                    .put("protocol", iface.interfaceProtocol)
                    .put("endpoints", endpoints),
            )
        }
        return list
    }

    private suspend fun openDevice(options: JSONObject): JSONObject {
        usbStopReason = null
        val manager = manager()
        val device = device(options) ?: throw MiniAppRefusal(tr("That USB device isn't connected."))
        synchronized(this) { opened[address(device)] }?.let { return JSONObject().put("id", address(device)).put("interfaces", interfaces(device)) }
        if (!manager.hasPermission(device)) {
            val granted = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) { requestPermission(manager, device) } ?: false
            if (!granted) throw MiniAppRefusal(usbStopReason ?: tr("You didn't allow that USB device."))
        }
        val connection = manager.openDevice(device) ?: throw MiniAppRefusal(tr("The phone didn't open that USB device."))
        synchronized(this) { opened[address(device)] = OpenedUsb(device, connection) }
        usbStopReason?.let { reason ->
            // The app left while Android was opening it: don't keep it open.
            synchronized(this) { opened.remove(address(device)) }
            runCatching { connection.close() }
            throw MiniAppRefusal(reason)
        }
        return JSONObject().put("id", address(device)).put("interfaces", interfaces(device))
    }

    private suspend fun requestPermission(manager: UsbManager, device: UsbDevice): Boolean = suspendCancellableCoroutine { result ->
        val action = activity.packageName + ".USB_PERMISSION"
        var receiver: BroadcastReceiver? = null
        var ended = false
        lateinit var stop: () -> Unit
        fun finish(granted: Boolean) {
            if (ended) return
            ended = true
            synchronized(this@MiniAppUsb) { pendingUsb -= stop }
            receiver?.let { runCatching { activity.unregisterReceiver(it) } }
            if (result.isActive) result.resume(granted)
        }
        stop = { finish(false) }
        synchronized(this@MiniAppUsb) { pendingUsb += stop }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                @Suppress("DEPRECATION")
                val changed = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (changed != null && changed.deviceId != device.deviceId) return
                finish(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (ended) {
            // Stopped between setting up and registering: unregister and don't ask.
            runCatching { activity.unregisterReceiver(receiver) }
            return@suspendCancellableCoroutine
        }
        val pending = PendingIntent.getBroadcast(
            activity,
            0,
            Intent(action).setPackage(activity.packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        result.invokeOnCancellation { synchronized(this@MiniAppUsb) { pendingUsb -= stop }; finish(false) }
        runCatching { manager.requestPermission(device, pending) }.onFailure { finish(false) }
    }

    private fun control(options: JSONObject): JSONObject {
        val open = opened(options)
        val requestType = number(options, "requestType", 0..255)
        val request = number(options, "request", 0..255)
        val value = number(options, "value", 0..0xFFFF)
        val index = if (options.has("index")) number(options, "index", 0..0xFFFF) else 0
        val encoding = MiniAppNet.encodingOf(options)
        val timeout = options.optInt("timeoutMs", 1000).coerceIn(1, 10_000)
        if (requestType and UsbConstants.USB_DIR_IN != 0) {
            val length = number(options, "length", 1..MAX_TRANSFER)
            val buffer = ByteArray(length)
            val read = try {
                open.connection.controlTransfer(requestType, request, value, index, buffer, length, timeout)
            } catch (_: IllegalArgumentException) {
                throw MiniAppRefusal(tr("The phone refused that USB request."))
            }
            if (read < 0) throw MiniAppRefusal(tr("The USB device didn't answer."))
            return JSONObject().put("data", MiniAppNet.encode(buffer.copyOf(read), encoding)).put("length", read)
        }
        val bytes = MiniAppNet.decode(options.optString("data"), encoding)
        if (bytes.size > MAX_TRANSFER) throw MiniAppRefusal(tr("That is too much to send to a USB device at once."))
        val sent = try {
            open.connection.controlTransfer(requestType, request, value, index, bytes, bytes.size, timeout)
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("The phone refused that USB request."))
        }
        if (sent < 0) throw MiniAppRefusal(tr("The USB device didn't take that."))
        return JSONObject().put("sent", sent)
    }

    private fun bulk(options: JSONObject): JSONObject {
        val open = opened(options)
        val encoding = MiniAppNet.encodingOf(options)
        val timeout = options.optInt("timeoutMs", 1000).coerceIn(1, 10_000)
        val endpointAddress = number(options, "endpoint", 0..255)
        val writeEndpoint = endpoint(open.device, endpointAddress)
        val readAddress = if (options.has("readEndpoint")) number(options, "readEndpoint", 0..255) else null
        val readEndpoint = readAddress?.let { endpoint(open.device, it) }
        val iface = interfaceOf(open.device, options.optInt("iface", -1), listOfNotNull(writeEndpoint, readEndpoint))
        val force = options.optBoolean("force", false)
        val claimed = try {
            open.connection.claimInterface(iface, force)
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!claimed) throw MiniAppRefusal(tr("The phone is using that USB device, or it refused the request."))
        val result = JSONObject()
        if (options.has("data")) {
            if ((writeEndpoint.address and UsbConstants.USB_ENDPOINT_DIR_MASK) != UsbConstants.USB_DIR_OUT) {
                throw MiniAppRefusal(tr("That isn't an endpoint for sending to the device."))
            }
            val bytes = MiniAppNet.decode(options.optString("data"), encoding)
            if (bytes.isEmpty() || bytes.size > MAX_TRANSFER) throw MiniAppRefusal(tr("That is too much to send to a USB device at once."))
            val sent = open.connection.bulkTransfer(writeEndpoint, bytes, bytes.size, timeout)
            if (sent < 0) throw MiniAppRefusal(tr("The USB device didn't take that."))
            result.put("sent", sent)
        }
        if (readEndpoint != null) {
            if ((readEndpoint.address and UsbConstants.USB_ENDPOINT_DIR_MASK) != UsbConstants.USB_DIR_IN) {
                throw MiniAppRefusal(tr("That isn't an endpoint for reading from the device."))
            }
            val size = number(options, "maxBytes", 1..MAX_TRANSFER)
            val buffer = ByteArray(size)
            val read = open.connection.bulkTransfer(readEndpoint, buffer, size, timeout)
            if (read < 0) throw MiniAppRefusal(tr("The USB device didn't answer."))
            result.put("data", MiniAppNet.encode(buffer.copyOf(read), encoding)).put("length", read)
        }
        if (!result.has("sent") && !result.has("data")) throw MiniAppRefusal(tr("Give data to send, a read endpoint, or both."))
        return result
    }

    private fun opened(options: JSONObject): OpenedUsb {
        val id = options.optString("id")
        if (id.isEmpty()) throw MiniAppRefusal(tr("Open the USB device first."))
        return synchronized(this) { opened[id] } ?: throw MiniAppRefusal(tr("Open the USB device first."))
    }

    private fun device(options: JSONObject): UsbDevice? {
        val id = options.optString("id")
        if (id.isEmpty()) throw MiniAppRefusal(tr("Give the id of a USB device."))
        return runCatching { manager().deviceList }.getOrNull().orEmpty().values.firstOrNull { address(it) == id }
    }

    private fun endpoint(device: UsbDevice, address: Int): UsbEndpoint {
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index)
            for (port in 0 until iface.endpointCount) {
                val endpoint = iface.getEndpoint(port)
                if (endpoint.address == address) return endpoint
            }
        }
        throw MiniAppRefusal(tr("That USB device doesn't have that endpoint."))
    }

    private fun interfaceOf(device: UsbDevice, index: Int, endpoints: List<UsbEndpoint>): UsbInterface {
        if (index in 0 until device.interfaceCount) return device.getInterface(index)
        if (index >= 0) throw MiniAppRefusal(tr("That USB device doesn't have that interface."))
        val wanted = endpoints.firstOrNull() ?: throw MiniAppRefusal(tr("Give the endpoint to use."))
        for (candidate in 0 until device.interfaceCount) {
            val iface = device.getInterface(candidate)
            for (port in 0 until iface.endpointCount) {
                if (iface.getEndpoint(port).address == wanted.address) return iface
            }
        }
        throw MiniAppRefusal(tr("That USB device doesn't have that endpoint."))
    }

    private fun number(options: JSONObject, name: String, range: IntRange): Int {
        if (!options.has(name)) throw MiniAppRefusal(tr("Give the request's number fields."))
        val value = options.optInt(name, -1)
        if (value !in range) throw MiniAppRefusal(tr("Give the request's number fields."))
        return value
    }

    // ---- MIDI

    suspend fun midi(options: JSONObject): JSONObject = when (val op = options.optString("op").ifEmpty { "list" }) {
        "list" -> {
            val manager = midiManager()
            val items = JSONArray()
            runCatching { manager.devices }.getOrNull().orEmpty().forEach { info -> items.put(infoJson(info)) }
            JSONObject().put("items", items)
        }
        "send" -> send(options)
        "close" -> {
            val id = id(options)
            val closed = synchronized(this) { midi.remove(id) }
            closed?.let { close(it) }
            JSONObject().put("closed", true)
        }
        else -> throw MiniAppRefusal(tr("Ask to list, send or close MIDI devices."))
    }

    /** Listens to a MIDI device until stopped; notes arrive as events. */
    fun listen(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val wanted = id(options)
        val manager = midiManager()
        val info = info(wanted) ?: throw MiniAppRefusal(tr("That MIDI device isn't connected."))
        if (info.outputPortCount == 0) throw MiniAppRefusal(tr("That MIDI device doesn't send anything."))
        val closed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var port: MidiOutputPort? = null
        var receiver: MidiReceiver? = null
        val generation = midiGeneration
        scope.launch {
            try {
                val openedDevice = open(manager, info)
                if (closed.get() || generation != midiGeneration) {
                    synchronized(this@MiniAppUsb) { midi.remove(info.id, openedDevice) }
                    close(openedDevice)
                    return@launch
                }
                val device = openedDevice.device
                val receiverFor = object : MidiReceiver() {
                    override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                        if (closed.get()) return
                        val data = JSONArray()
                        for (index in offset until offset + count) data.put(msg[index].toInt() and 0xFF)
                        main.post { if (!closed.get()) runCatching { send(JSONObject().put("data", data)) } }
                    }
                }
                val openedPort = device.openOutputPort(0) ?: throw MiniAppRefusal(tr("This phone can't listen to that MIDI device."))
                openedPort.connect(receiverFor)
                port = openedPort
                receiver = receiverFor
                if (!closed.get()) main.post { if (!closed.get()) runCatching { send(JSONObject().put("listening", true)) } }
            } catch (e: MiniAppRefusal) {
                if (!closed.get()) main.post { runCatching { send(JSONObject().put("error", e.message.orEmpty())) } }
            } catch (_: Exception) {
                if (!closed.get()) main.post { runCatching { send(JSONObject().put("error", tr("The phone didn't open that MIDI device."))) } }
            }
        }
        val stop: () -> Unit = {
            if (closed.compareAndSet(false, true)) {
                runCatching { port?.disconnect(receiver) }
                runCatching { receiver?.flush() }
                runCatching { port?.close() }
            }
        }
        synchronized(this) { midiListeners += stop }
        return stop
    }

    private fun midi(): MidiManager? = runCatching { activity.applicationContext.getSystemService(MidiManager::class.java) }.getOrNull()

    private fun midiManager(): MidiManager = midi() ?: throw MiniAppRefusal(tr("This phone can't use MIDI devices."))

    private fun id(options: JSONObject): Int {
        val id = options.optInt("id", -1)
        if (id < 0) throw MiniAppRefusal(tr("Give the id of a MIDI device."))
        return id
    }

    private fun info(id: Int): MidiDeviceInfo? =
        runCatching { midi()?.devices }.getOrNull().orEmpty().firstOrNull { it.id == id }

    private fun infoJson(info: MidiDeviceInfo): JSONObject = JSONObject()
        .put("id", info.id)
        .put("name", runCatching { info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) }.getOrNull() ?: tr("MIDI device"))
        .put("manufacturer", runCatching { info.properties.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER) }.getOrNull() ?: JSONObject.NULL)
        .put("product", runCatching { info.properties.getString(MidiDeviceInfo.PROPERTY_PRODUCT) }.getOrNull() ?: JSONObject.NULL)
        .put("type", when (info.type) {
            MidiDeviceInfo.TYPE_USB -> "usb"
            MidiDeviceInfo.TYPE_BLUETOOTH -> "bluetooth"
            MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
            else -> "unknown"
        })
        .put("inputs", info.outputPortCount)
        .put("outputs", info.inputPortCount)

    private suspend fun open(manager: MidiManager, info: MidiDeviceInfo): OpenedMidi {
        synchronized(this) { midi[info.id] }?.let { return it }
        midiStopReason = null
        val generation = midiGeneration
        val device = suspendCancellableCoroutine<MidiDevice> { result ->
            var done = false
            lateinit var cancel: (String) -> Unit
            fun finish(opened: MidiDevice?, reason: String?) {
                if (done) {
                    // A handle that arrives after cancellation or stop is closed here.
                    opened?.let { runCatching { it.close() } }
                    return
                }
                done = true
                synchronized(this@MiniAppUsb) { pendingMidi -= cancel }
                if (!result.isActive || generation != midiGeneration) {
                    // The app left or lost MIDI while Android was opening it: close what arrived.
                    opened?.let { runCatching { it.close() } }
                    if (result.isActive) result.resumeWithException(MiniAppRefusal(midiStopReason ?: tr("Open the app, then try again")))
                    return
                }
                if (opened == null) result.resumeWithException(MiniAppRefusal(reason ?: tr("The phone didn't open that MIDI device.")))
                else result.resume(opened)
            }
            cancel = { reason -> finish(null, reason) }
            synchronized(this@MiniAppUsb) { pendingMidi += cancel }
            result.invokeOnCancellation { finish(null, midiStopReason) }
            runCatching { manager.openDevice(info, { opened -> finish(opened, null) }, main) }.onFailure { finish(null, null) }
        }
        if (generation != midiGeneration) {
            runCatching { device.close() }
            throw MiniAppRefusal(midiStopReason ?: tr("Open the app, then try again"))
        }
        val opened = OpenedMidi(info, device)
        synchronized(this) { midi[info.id] = opened }
        return opened
    }

    private suspend fun send(options: JSONObject): JSONObject {
        val id = id(options)
        val given = options.optJSONArray("data") ?: throw MiniAppRefusal(tr("Give the MIDI bytes as numbers from 0 to 255."))
        if (given.length() == 0 || given.length() > MAX_MIDI) throw MiniAppRefusal(tr("Give the MIDI bytes as numbers from 0 to 255."))
        val bytes = ByteArray(given.length())
        for (index in 0 until given.length()) {
            val value = given.optInt(index, -1)
            if (value !in 0..255) throw MiniAppRefusal(tr("Give the MIDI bytes as numbers from 0 to 255."))
            bytes[index] = value.toByte()
        }
        val manager = midiManager()
        val info = info(id) ?: throw MiniAppRefusal(tr("That MIDI device isn't connected."))
        if (info.inputPortCount == 0) throw MiniAppRefusal(tr("That MIDI device doesn't take anything."))
        val opened = open(manager, info)
        val port = opened.input ?: opened.device.openInputPort(0)?.also { opened.input = it }
            ?: throw MiniAppRefusal(tr("This phone can't send to that MIDI device."))
        return try {
            port.send(bytes, 0, bytes.size)
            JSONObject().put("sent", bytes.size)
        } catch (_: IOException) {
            throw MiniAppRefusal(tr("The phone couldn't send to that MIDI device."))
        }
    }

    private fun close(opened: OpenedMidi) {
        runCatching { opened.input?.close() }
        runCatching { opened.device.close() }
    }

    /** Ends USB permission questions and closes the USB devices this page opened. */
    fun stopUsb() {
        usbStopReason = tr("Open the app, then try again")
        val waiting = synchronized(this) { pendingUsb.toList().also { pendingUsb.clear() } }
        waiting.forEach { runCatching { it() } }
        val closing = synchronized(this) { opened.values.toList().also { opened.clear() } }
        closing.forEach { runCatching { it.connection.close() } }
    }

    /** Stops every MIDI listener and pending open, and closes the MIDI devices this page opened. */
    fun stopMidi() {
        midiStopReason = tr("Open the app, then try again")
        midiGeneration++
        val away = tr("Open the app, then try again")
        val waiting = synchronized(this) { pendingMidi.toList().also { pendingMidi.clear() } }
        waiting.forEach { runCatching { it(away) } }
        val listeners = synchronized(this) { midiListeners.toList().also { midiListeners.clear() } }
        listeners.forEach { listener -> runCatching { listener() } }
        val closing = synchronized(this) { midi.values.toList().also { midi.clear() } }
        closing.forEach(::close)
    }

    /** Closes everything this page opened. */
    fun stop() {
        stopUsb()
        stopMidi()
    }

    companion object {
        private const val PERMISSION_TIMEOUT_MS = 60_000L
        private const val MAX_TRANSFER = 16_384
        private const val MAX_MIDI = 256

        internal fun address(device: UsbDevice): String = "%04x:%04x:%d".format(device.vendorId, device.productId, device.deviceId)

        internal fun interfaceClass(value: Int): String = when (value) {
            UsbConstants.USB_CLASS_AUDIO -> "audio"
            UsbConstants.USB_CLASS_COMM -> "serial"
            UsbConstants.USB_CLASS_HID -> "hid"
            UsbConstants.USB_CLASS_MASS_STORAGE -> "mass-storage"
            UsbConstants.USB_CLASS_VIDEO -> "video"
            UsbConstants.USB_CLASS_WIRELESS_CONTROLLER -> "wireless"
            UsbConstants.USB_CLASS_MISC -> "misc"
            UsbConstants.USB_CLASS_VENDOR_SPEC -> "vendor"
            else -> "class-$value"
        }

        internal fun endpointType(value: Int): String = when (value) {
            UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
            UsbConstants.USB_ENDPOINT_XFER_INT -> "interrupt"
            UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isochronous"
            else -> "control"
        }
    }
}
