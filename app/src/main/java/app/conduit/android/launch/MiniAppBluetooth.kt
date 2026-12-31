package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bluetooth for one open mini app, from `hermes.device.bluetoothScan`,
 * `bluetoothConnect`, `bluetoothNotify` and `bluetoothAdvertise`: looking for
 * nearby devices, and connecting to the one device the user picks from the
 * list Conduit shows. On that device the app can read and write GATT
 * characteristics, hear notifications, pair it, and exchange data over a
 * classic (RFCOMM) socket. Android's BLUETOOTH_SCAN, _CONNECT and _ADVERTISE
 * permissions are asked for after Conduit's question (location and the
 * install permissions before Android 12).
 */
// Every call here is reached only after MiniAppDevice asked the user and then
// Android for the permission (BLUETOOTH_SCAN/_CONNECT/_ADVERTISE, or location
// before Android 12); a permission taken back mid-call becomes a refusal.
@SuppressLint("MissingPermission")
internal class MiniAppBluetooth(
    private val activity: Activity,
    private val appTitle: String,
    /** Asks the user to pick: with no [names], Allow or Cancel; otherwise the index chosen, or -1. */
    private val pickDevice: suspend (title: String, message: String, names: List<String>) -> Int,
) {
    private val main = Handler(Looper.getMainLooper())

    /** The one device the user picked for this page. */
    private var picked: BluetoothDevice? = null

    /** Addresses this page's scans have seen, for the picker. */
    private val seen = LinkedHashMap<String, String?>()

    private var session: Session? = null

    /** RFCOMM sockets still open for a one-off exchange, closed when the app leaves or the page goes. */
    private val classicSockets = mutableSetOf<java.io.Closeable>()

    /** One GATT read, write or subscription at a time: Android answers them one by one. */
    private val gattOps = Mutex()

    /** One GATT connection and what it is waiting for. */
    private class Session(val device: BluetoothDevice) {
        val ready = CompletableDeferred<Session>()
        @Volatile
        var alive = true
        var gatt: BluetoothGatt? = null
        var read: CompletableDeferred<ByteArray>? = null
        var write: CompletableDeferred<Int>? = null
        var subscribed: CompletableDeferred<Int>? = null
        var notify: ((ByteArray) -> Unit)? = null
        var failed: ((String) -> Unit)? = null
        var readTicket = 0
        var writeTicket = 0
        var subscribedTicket = 0
        private var opSeq = 0
        private val readTickets = ArrayDeque<Int>()
        private val writeTickets = ArrayDeque<Int>()
        private val descriptorTickets = ArrayDeque<Int>()

        /** The ticket for a new read; callbacks are answered in the order Android was asked. */
        @Synchronized fun nextRead() = (++opSeq).also { readTickets.addLast(it) }
        @Synchronized fun nextWrite() = (++opSeq).also { writeTickets.addLast(it) }
        @Synchronized fun nextDescriptor() = (++opSeq).also { descriptorTickets.addLast(it) }
        @Synchronized fun tookRead() = readTickets.removeFirstOrNull()
        @Synchronized fun tookWrite() = writeTickets.removeFirstOrNull()
        @Synchronized fun tookDescriptor() = descriptorTickets.removeFirstOrNull()
        @Synchronized fun dropRead(ticket: Int) { readTickets.remove(ticket) }
        @Synchronized fun dropWrite(ticket: Int) { writeTickets.remove(ticket) }
        @Synchronized fun dropDescriptor(ticket: Int) { descriptorTickets.remove(ticket) }

        fun fail(message: String) {
            val refusal = MiniAppRefusal(message)
            if (!ready.isCompleted) ready.completeExceptionally(refusal)
            read?.completeExceptionally(refusal)
            write?.completeExceptionally(refusal)
            subscribed?.completeExceptionally(refusal)
            // A stream already listening learns that the connection dropped.
            failed?.let { notifyError -> failed = null; notifyError(message) }
        }

        fun callback() = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                        fail(tr("Couldn't read the device's services."))
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    alive = false
                    fail(tr("The Bluetooth device disconnected."))
                    runCatching { gatt.close() }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) ready.complete(this@Session)
                else fail(tr("Couldn't read the device's services."))
            }

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                val ticket = tookRead()
                val waiting = read
                // A late answer to a read that timed out is dropped, never given to the next one.
                if (waiting == null || ticket != readTicket) return
                if (status == BluetoothGatt.GATT_SUCCESS) waiting.complete(value)
                else waiting.completeExceptionally(MiniAppRefusal(tr("The Bluetooth device didn't give that.")))
            }

            @Deprecated("Deprecated in Android 13")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT >= 33) return
                val ticket = tookRead()
                val waiting = read
                if (waiting == null || ticket != readTicket) return
                if (status == BluetoothGatt.GATT_SUCCESS) waiting.complete(characteristic.value ?: ByteArray(0))
                else waiting.completeExceptionally(MiniAppRefusal(tr("The Bluetooth device didn't give that.")))
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                val ticket = tookWrite()
                val waiting = write
                if (waiting == null || ticket != writeTicket) return
                if (status == BluetoothGatt.GATT_SUCCESS) waiting.complete(status)
                else waiting.completeExceptionally(MiniAppRefusal(tr("The Bluetooth device didn't take that.")))
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                val ticket = tookDescriptor()
                val waiting = subscribed
                if (waiting == null || ticket != subscribedTicket) return
                if (status == BluetoothGatt.GATT_SUCCESS) waiting.complete(status)
                else waiting.completeExceptionally(MiniAppRefusal(tr("The Bluetooth device didn't allow that.")))
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                notify?.invoke(value)
            }

            @Deprecated("Deprecated in Android 13")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT >= 33) return
                notify?.invoke(characteristic.value ?: ByteArray(0))
            }
        }
    }

    // ---- Scanning

    fun scan(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val adapter = requireEnabled()
        val scanner = adapter.bluetoothLeScanner ?: throw MiniAppRefusal(tr("Turn Bluetooth on, then try again."))
        val filters = filters(options)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val closed = AtomicBoolean(false)
        val reported = mutableMapOf<String, Pair<String?, Long>>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = report(result)

            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::report)

            private fun report(result: ScanResult) {
                if (closed.get()) return
                val device = result.device ?: return
                val address = runCatching { device.address }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
                val name = runCatching { device.name }.getOrNull()
                val now = SystemClock.elapsedRealtime()
                val before = reported[address]
                if (before != null && before.first == name && now - before.second < REPORT_EVERY_MS) return
                reported[address] = name to now
                seen[address] = name
                emit(send) { it.put("id", address).put("name", name ?: JSONObject.NULL).put("rssi", result.rssi) }
            }
        }
        try {
            scanner.startScan(filters, settings, callback)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(permissionRefused)
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("Bluetooth couldn't look for devices."))
        }
        return {
            if (closed.compareAndSet(false, true)) runCatching { scanner.stopScan(callback) }
        }
    }

    private fun filters(options: JSONObject): List<ScanFilter> {
        val given = options.optJSONArray("services") ?: return emptyList()
        return List(given.length()) { index ->
            val service = uuid(given.optString(index))
            ScanFilter.Builder().setServiceUuid(ParcelUuid(service)).build()
        }
    }

    // ---- Picking and connecting

    suspend fun connect(options: JSONObject): JSONObject = when (val op = options.optString("op").ifEmpty { "services" }) {
        "pick" -> pick(options)
        "paired" -> paired()
        "pair" -> pair()
        "services" -> {
            pickedOrRefuse(options.optString("id").takeIf { it.isNotEmpty() })
            val session = openSession()
            describe(session.gatt ?: throw MiniAppRefusal(tr("The Bluetooth device disconnected.")))
        }
        "read" -> {
            pickedOrRefuse(options.optString("id").takeIf { it.isNotEmpty() })
            val encoding = MiniAppNet.encodingOf(options)
            val session = openSession()
            val characteristic = find(session, options)
            JSONObject().put("data", MiniAppNet.encode(read(session, characteristic), encoding))
        }
        "write" -> {
            pickedOrRefuse(options.optString("id").takeIf { it.isNotEmpty() })
            val encoding = MiniAppNet.encodingOf(options)
            val bytes = MiniAppNet.decode(options.optString("data"), encoding)
            val session = openSession()
            val characteristic = find(session, options)
            write(session, characteristic, bytes, withResponse = options.optBoolean("withResponse", true))
            JSONObject().put("written", bytes.size)
        }
        "disconnect" -> {
            closeSession()
            JSONObject().put("disconnected", true)
        }
        "classic" -> {
            val device = pickedOrRefuse(options.optString("id").takeIf { it.isNotEmpty() })
            classic(device, options)
        }
        else -> throw MiniAppRefusal(tr("Ask to pick, paired, pair, services, read, write, disconnect or classic."))
    }

    /** Lists the devices Android has paired, which need no picker. */
    private fun paired(): JSONObject {
        val adapter = requireAdapter()
        val items = JSONArray()
        runCatching { adapter.bondedDevices }.getOrNull().orEmpty().forEach { device ->
            val address = runCatching { device.address }.getOrNull().orEmpty()
            if (address.isEmpty()) return@forEach
            items.put(
                JSONObject()
                    .put("id", address)
                    .put("name", runCatching { device.name }.getOrNull() ?: JSONObject.NULL)
                    .put("type", deviceType(device.type)),
            )
        }
        return JSONObject().put("items", items)
    }

    /** Lets the user pick the one device this page may use, or confirms the one it names. */
    private suspend fun pick(options: JSONObject): JSONObject {
        val adapter = requireAdapter()
        val names = LinkedHashMap<String, String>()
        seen.forEach { (address, name) -> names[address] = name ?: address }
        runCatching { adapter.bondedDevices }.getOrNull().orEmpty().forEach { device ->
            val address = runCatching { device.address }.getOrNull().orEmpty()
            if (address.isEmpty()) return@forEach
            names.putIfAbsent(address, runCatching { device.name }.getOrNull() ?: address)
        }
        val wanted = options.optString("id").trim().takeIf { it.isNotEmpty() }
        val address: String
        val name: String
        if (wanted != null) {
            if (!ADDRESS.matches(wanted)) throw MiniAppRefusal(tr("Give the address of a Bluetooth device, like aa:bb:cc:dd:ee:ff."))
            address = wanted
            name = names[address] ?: runCatching { adapter.getRemoteDevice(address)?.name }.getOrNull() ?: address
            val allowed = pickDevice(
                trf("Allow “%s” to connect to %s?", appTitle, name),
                tr("The app can only use this device while it is open. You can take it back in Settings."),
                emptyList(),
            )
            if (allowed < 0) throw MiniAppRefusal(tr("Cancelled"))
        } else {
            if (names.isEmpty()) {
                throw MiniAppRefusal(tr("No Bluetooth devices found yet. Look for devices first, or pair one in your phone's Bluetooth settings."))
            }
            val list = names.entries.toList()
            val index = pickDevice(trf("Choose a device for “%s”", appTitle), "", list.map { it.value })
            if (index !in list.indices) throw MiniAppRefusal(tr("Cancelled"))
            address = list[index].key
            name = list[index].value
        }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            ?: throw MiniAppRefusal(tr("Give the address of a Bluetooth device, like aa:bb:cc:dd:ee:ff."))
        if (picked?.address != address) closeSession()
        picked = device
        return JSONObject().put("id", address).put("name", name)
    }

    private fun pickedOrRefuse(id: String?): BluetoothDevice {
        val device = picked ?: throw MiniAppRefusal(tr("Pick a Bluetooth device first."))
        if (id != null && !id.equals(device.address, ignoreCase = true)) throw MiniAppRefusal(tr("Pick that device first."))
        return device
    }

    private suspend fun openSession(): Session {
        val existing = session
        if (existing != null && existing.alive) return awaitSession(existing)
        if (existing != null) dropSession(existing)
        val device = pickedOrRefuse(null)
        if (device.type == BluetoothDevice.DEVICE_TYPE_CLASSIC) throw MiniAppRefusal(tr("That device doesn't use Bluetooth Low Energy."))
        val fresh = Session(device)
        val gatt = try {
            device.connectGatt(activity, false, fresh.callback(), BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(permissionRefused)
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("Couldn't connect to that Bluetooth device."))
        } ?: throw MiniAppRefusal(tr("Couldn't connect to that Bluetooth device."))
        fresh.gatt = gatt
        session = fresh
        return awaitSession(fresh)
    }

    /** Waits for [target] to be ready; callers asking at the same time share the one connection. */
    private suspend fun awaitSession(target: Session): Session {
        val ready = try {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { target.ready.await() }
        } catch (e: MiniAppRefusal) {
            dropSession(target)
            throw e
        }
        if (ready == null) {
            dropSession(target)
            throw MiniAppRefusal(tr("The Bluetooth device didn't answer."))
        }
        if (!target.alive) {
            dropSession(target)
            throw MiniAppRefusal(tr("The Bluetooth device disconnected."))
        }
        return target
    }

    /** Closes [target] and forgets it when it is this page's connection. */
    private fun dropSession(target: Session) {
        if (session === target) session = null
        target.alive = false
        target.notify = null
        target.failed = null
        runCatching { target.gatt?.disconnect() }
        runCatching { target.gatt?.close() }
        target.fail(tr("The Bluetooth device disconnected."))
    }

    private fun closeSession() {
        val current = session ?: return
        session = null
        dropSession(current)
    }

    private fun describe(gatt: BluetoothGatt): JSONObject {
        val services = JSONArray()
        (gatt.services ?: emptyList()).forEach { service ->
            val characteristics = JSONArray()
            (service.characteristics ?: emptyList()).forEach { characteristic ->
                val properties = JSONArray()
                val flags = characteristic.properties
                if (flags and BluetoothGattCharacteristic.PROPERTY_READ != 0) properties.put("read")
                if (flags and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) properties.put("write")
                if (flags and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) properties.put("writeNoResponse")
                if (flags and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) properties.put("notify")
                if (flags and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) properties.put("indicate")
                characteristics.put(JSONObject().put("uuid", characteristic.uuid.toString()).put("properties", properties))
            }
            services.put(JSONObject().put("uuid", service.uuid.toString()).put("characteristics", characteristics))
        }
        return JSONObject().put("services", services)
    }

    private fun find(session: Session, options: JSONObject): BluetoothGattCharacteristic {
        val gatt = session.gatt ?: throw MiniAppRefusal(tr("The Bluetooth device disconnected."))
        val service = options.optString("service").takeIf { it.isNotEmpty() } ?: throw MiniAppRefusal(tr("Give the service UUID."))
        val characteristic = options.optString("characteristic").takeIf { it.isNotEmpty() } ?: throw MiniAppRefusal(tr("Give the characteristic UUID."))
        return gatt.getService(uuid(service))?.getCharacteristic(uuid(characteristic))
            ?: throw MiniAppRefusal(tr("That device doesn't have that characteristic."))
    }

    private suspend fun read(session: Session, characteristic: BluetoothGattCharacteristic): ByteArray = gattOps.withLock {
        val gatt = session.gatt ?: throw MiniAppRefusal(tr("The Bluetooth device disconnected."))
        val answer = CompletableDeferred<ByteArray>()
        session.read = answer
        val ticket = session.nextRead()
        session.readTicket = ticket
        try {
            val started = try {
                @Suppress("DEPRECATION")
                gatt.readCharacteristic(characteristic)
            } catch (_: SecurityException) {
                session.dropRead(ticket)
                throw MiniAppRefusal(permissionRefused)
            }
            if (!started) {
                session.dropRead(ticket)
                throw MiniAppRefusal(tr("The Bluetooth device didn't give that."))
            }
            withTimeoutOrNull(OP_TIMEOUT_MS) { answer.await() } ?: throw MiniAppRefusal(tr("The Bluetooth device didn't answer."))
        } finally {
            if (session.read === answer) session.read = null
        }
    }

    private suspend fun write(session: Session, characteristic: BluetoothGattCharacteristic, bytes: ByteArray, withResponse: Boolean): Unit = gattOps.withLock {
        val gatt = session.gatt ?: throw MiniAppRefusal(tr("The Bluetooth device disconnected."))
        if (bytes.size > MAX_WRITE) throw MiniAppRefusal(tr("That is too much to send at once."))
        val answer = CompletableDeferred<Int>()
        session.write = answer
        val writing = session.nextWrite()
        session.writeTicket = writing
        try {
            val started = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    gatt.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        characteristic.writeType = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        characteristic.value = bytes
                        gatt.writeCharacteristic(characteristic)
                    }
                }
            } catch (_: SecurityException) {
                session.dropWrite(writing)
                throw MiniAppRefusal(permissionRefused)
            }
            if (!started) {
                session.dropWrite(writing)
                throw MiniAppRefusal(tr("The Bluetooth device didn't take that."))
            }
            // Android keeps the connection busy until onCharacteristicWrite, with or without a response.
            withTimeoutOrNull(OP_TIMEOUT_MS) { answer.await() } ?: throw MiniAppRefusal(tr("The Bluetooth device didn't answer."))
        } finally {
            if (session.write === answer) session.write = null
        }
    }

    /** Starts listening for updates from one characteristic; the result stops them. */
    fun notify(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        requireEnabled()
        val service = options.optString("service").takeIf { it.isNotEmpty() } ?: throw MiniAppRefusal(tr("Give the service UUID."))
        val characteristic = options.optString("characteristic").takeIf { it.isNotEmpty() } ?: throw MiniAppRefusal(tr("Give the characteristic UUID."))
        val serviceUuid = uuid(service)
        val characteristicUuid = uuid(characteristic)
        val encoding = MiniAppNet.encodingOf(options)
        val closed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope.launch {
            try {
                pickedOrRefuse(options.optString("id").takeIf { it.isNotEmpty() })
                val opened = openSession()
                val gatt = opened.gatt ?: throw MiniAppRefusal(tr("The Bluetooth device disconnected."))
                val target = gatt.getService(serviceUuid)?.getCharacteristic(characteristicUuid)
                    ?: throw MiniAppRefusal(tr("That device doesn't have that characteristic."))
                opened.notify = { bytes -> if (!closed.get()) emit(send) { it.put("data", MiniAppNet.encode(bytes, encoding)) } }
                opened.failed = { message -> if (!closed.get()) emit(send) { it.put("error", message) } }
                gattOps.withLock {
                    val answer = CompletableDeferred<Int>()
                    opened.subscribed = answer
                    val subscribing = opened.nextDescriptor()
                    opened.subscribedTicket = subscribing
                    try {
                        val started = try {
                            if (!gatt.setCharacteristicNotification(target, true)) false else enableNotifications(gatt, target)
                        } catch (_: SecurityException) {
                            opened.dropDescriptor(subscribing)
                            throw MiniAppRefusal(permissionRefused)
                        }
                        if (!started) {
                            opened.dropDescriptor(subscribing)
                            throw MiniAppRefusal(tr("The Bluetooth device didn't allow that."))
                        }
                        withTimeoutOrNull(OP_TIMEOUT_MS) { answer.await() } ?: throw MiniAppRefusal(tr("The Bluetooth device didn't answer."))
                    } finally {
                        if (opened.subscribed === answer) opened.subscribed = null
                    }
                }
                emit(send) { it.put("listening", true) }
            } catch (e: MiniAppRefusal) {
                if (!closed.get()) emit(send) { it.put("error", e.message.orEmpty()) }
            } catch (_: Exception) {
                if (!closed.get()) emit(send) { it.put("error", tr("The Bluetooth device didn't answer.")) }
            }
        }
        return {
            if (closed.compareAndSet(false, true)) {
                session?.let { current ->
                    current.notify = null
                    runCatching { current.gatt?.let { gatt -> val target = gatt.getService(serviceUuid)?.getCharacteristic(characteristicUuid); if (target != null) gatt.setCharacteristicNotification(target, false) } }
                    closeSession()
                }
                scope.cancel()
            }
        }
    }

    private fun enableNotifications(gatt: BluetoothGatt, target: BluetoothGattCharacteristic): Boolean {
        val descriptor = target.getDescriptor(CCCD) ?: throw MiniAppRefusal(tr("That device can't send updates for that."))
        val flags = target.properties
        // A characteristic that only indicates is not allowed the notify bit.
        val value = if (flags and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 && flags and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
        }
    }

    /** Pairs the picked device with Android's own pairing prompt. */
    private suspend fun pair(): JSONObject {
        val device = pickedOrRefuse(null)
        if (runCatching { device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE) == BluetoothDevice.BOND_BONDED) {
            return JSONObject().put("id", device.address).put("bonded", true)
        }
        val answer = withTimeoutOrNull(PAIR_TIMEOUT_MS) { suspendCancellableCoroutine<Boolean> { result ->
            var ended = false
            lateinit var receiver: BroadcastReceiver
            fun finish(bonded: Boolean) {
                if (ended) return
                ended = true
                runCatching { activity.unregisterReceiver(receiver) }
                if (result.isActive) result.resume(bonded)
            }
            receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                    @Suppress("DEPRECATION")
                    val changed = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    if (!changed.address.equals(device.address, ignoreCase = true)) return
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                        BluetoothDevice.BOND_BONDED -> finish(true)
                        BluetoothDevice.BOND_NONE -> finish(false)
                    }
                }
            }
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            // The Bluetooth stack's broadcast comes from outside this app; the action and address are checked above.
            val registered = runCatching {
                ContextCompat.registerReceiver(activity, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            }.isSuccess
            if (!registered) {
                ended = true
                if (result.isActive) result.resume(false)
                return@suspendCancellableCoroutine
            }
            val started = runCatching { device.createBond() }.getOrElse {
                finish(false)
                return@suspendCancellableCoroutine
            }
            if (!started) {
                finish(false)
                return@suspendCancellableCoroutine
            }
            result.invokeOnCancellation { finish(false) }
        } } ?: false
        if (!answer) throw MiniAppRefusal(tr("The phone didn't pair with that device."))
        return JSONObject().put("id", device.address).put("bonded", true)
    }

    /**
     * Sends data over a classic (RFCOMM) socket to the picked device and reads
     * what comes back until the device closes the connection, or for
     * [timeoutMs] (3 s by default): the socket is closed then.
     */
    private suspend fun classic(target: BluetoothDevice, options: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val device = target
        val service = options.optString("uuid").takeIf { it.isNotEmpty() }?.let { uuid(it) } ?: SPP
        val encoding = MiniAppNet.encodingOf(options)
        val timeout = options.optInt("timeoutMs", 3000).coerceIn(100, 15_000)
        val socket = try {
            device.createRfcommSocketToServiceRecord(service)
        } catch (_: IOException) {
            throw MiniAppRefusal(tr("Couldn't connect to that Bluetooth device."))
        } catch (_: SecurityException) {
            throw MiniAppRefusal(permissionRefused)
        }
        val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "conduit-rfcomm").apply { isDaemon = true }
        }
        synchronized(this) { classicSockets += socket }
        val collected = ByteArrayOutputStream()
        try {
            val exchange = worker.submit<JSONObject> {
                try {
                    socket.use { link ->
                        link.connect()
                        if (options.has("data")) {
                            link.outputStream.write(MiniAppNet.decode(options.optString("data"), encoding))
                            link.outputStream.flush()
                        }
                        val buffer = ByteArray(8192)
                        while (collected.size() < MiniAppNet.MAX_BYTES) {
                            val read = try {
                                link.inputStream.read(buffer, 0, minOf(buffer.size, MiniAppNet.MAX_BYTES - collected.size()))
                            } catch (_: IOException) {
                                break // Closed or reset: keep what already arrived.
                            }
                            if (read < 0) break
                            collected.write(buffer, 0, read)
                        }
                    }
                } catch (_: IOException) {
                    // Before any data, the connection failed; with data, keep what arrived.
                    if (collected.size() == 0) throw MiniAppRefusal(tr("Couldn't connect to that Bluetooth device."))
                } catch (_: SecurityException) {
                    throw MiniAppRefusal(permissionRefused)
                }
                JSONObject().put("data", MiniAppNet.encode(collected.toByteArray(), encoding))
            }
            try {
                runInterruptible { exchange.get(timeout.toLong(), TimeUnit.MILLISECONDS) }
            } catch (_: TimeoutException) {
                // The device kept the connection open: stop waiting, then keep whatever arrived.
                runCatching { socket.close() }
                val arrived = runCatching { exchange.get(1, TimeUnit.SECONDS) }.getOrNull()
                if (arrived != null && collected.size() > 0) return@withContext arrived
                exchange.cancel(true)
                throw MiniAppRefusal(tr("The Bluetooth device didn't answer."))
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is MiniAppRefusal) throw cause
                if (cause is CancellationException) throw cause
                throw MiniAppRefusal(tr("Couldn't connect to that Bluetooth device."))
            } catch (e: CancellationException) {
                runCatching { socket.close() }
                throw e
            }
        } finally {
            synchronized(this) { classicSockets -= socket }
            worker.shutdownNow()
        }
    }

    // ---- Advertising

    /** Advertises this phone over Bluetooth Low Energy until stopped. */
    fun advertise(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val adapter = requireEnabled()
        val advertiser = adapter.bluetoothLeAdvertiser ?: throw MiniAppRefusal(tr("This phone can't advertise over Bluetooth."))
        // Apps can't set the advertised name: Android only lets them include this phone's own Bluetooth name.
        val name = options.opt("name")
        if (name != null && name != JSONObject.NULL && name !is Boolean) {
            throw MiniAppRefusal(tr("Apps can't choose the Bluetooth name they advertise. Leave out name, or make it true to show this phone's Bluetooth name."))
        }
        val services = options.optJSONArray("services")
        val data = AdvertiseData.Builder().setIncludeDeviceName(name == true)
        services?.let { list ->
            for (index in 0 until minOf(list.length(), MAX_SERVICES)) data.addServiceUuid(ParcelUuid(uuid(list.optString(index))))
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val closed = AtomicBoolean(false)
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                if (closed.get()) return
                val message = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> tr("There is too much to advertise. Advertise a shorter name or fewer services.")
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> tr("This phone is already advertising something else.")
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> tr("This phone can't advertise over Bluetooth.")
                    else -> tr("Bluetooth couldn't advertise this phone.")
                }
                emit(send) { it.put("error", message) }
            }

            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                if (!closed.get()) emit(send) { it.put("advertising", true) }
            }
        }
        try {
            advertiser.startAdvertising(settings, data.build(), callback)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(permissionRefused)
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("There is too much to advertise. Advertise a shorter name or fewer services."))
        }
        return {
            if (closed.compareAndSet(false, true)) runCatching { advertiser.stopAdvertising(callback) }
        }
    }

    // ---- Helpers

    /** The app isn't on screen: closes the connection, keeping the picked device for when it is back. */
    fun leave() {
        closeSession()
        closeClassic()
    }

    /** The page is gone: closes the connection and forgets the picked device. */
    fun close() {
        closeSession()
        closeClassic()
        picked = null
        seen.clear()
    }

    private fun closeClassic() {
        val open = synchronized(this) { classicSockets.toList().also { classicSockets.clear() } }
        open.forEach { runCatching { it.close() } }
    }

    private fun emit(send: (JSONObject) -> Unit, build: (JSONObject) -> JSONObject) {
        main.post { runCatching { send(build(JSONObject())) } }
    }

    private fun requireAdapter(): BluetoothAdapter =
        runCatching { activity.applicationContext.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
            ?: throw MiniAppRefusal(tr("This phone has no Bluetooth."))

    private fun requireEnabled(): BluetoothAdapter {
        val adapter = requireAdapter()
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) throw MiniAppRefusal(tr("Turn Bluetooth on, then try again."))
        return adapter
    }

    private val permissionRefused get() = tr("Conduit needs access to Bluetooth devices for this. You can allow it in Settings.")

    companion object {
        const val ADVERTISE_FAILED_DATA_TOO_LARGE = 1
        const val ADVERTISE_FAILED_TOO_MANY_ADVERTISERS = 2
        const val ADVERTISE_FAILED_FEATURE_UNSUPPORTED = 3
        private const val REPORT_EVERY_MS = 1000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val OP_TIMEOUT_MS = 10_000L
        private const val PAIR_TIMEOUT_MS = 30_000L
        private const val MAX_WRITE = 512
        private const val MAX_SERVICES = 8
        private val ADDRESS = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
        private val SHORT_UUID = Regex("^[0-9A-Fa-f]{4}$")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

        /** A UUID written in full, or the four hex digits of a standard one such as `0x2a37`. */
        internal fun uuid(value: String): UUID {
            val text = value.trim().removePrefix("0x").removePrefix("0X")
            if (SHORT_UUID.matches(text)) return UUID.fromString("0000" + text.lowercase() + "-0000-1000-8000-00805f9b34fb")
            return try {
                UUID.fromString(text)
            } catch (_: IllegalArgumentException) {
                throw MiniAppRefusal(tr("Give a UUID, like 0x2a37."))
            }
        }

        internal fun deviceType(type: Int): String = when (type) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "le"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
            else -> "unknown"
        }
    }
}
