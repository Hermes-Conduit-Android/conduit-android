package app.conduit.android.launch

import android.app.Activity
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.conduit.android.data.tr
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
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
import org.json.JSONArray
import org.json.JSONObject

/**
 * The local network for one open mini app, from `hermes.device.localNetwork`
 * and `localNetworkWatch`: the phone's own addresses, a TCP exchange, a UDP
 * datagram or one with its replies, devices that advertise themselves on the
 * network (DNS-SD, as Android's media printers and casting receivers do), and
 * channels that stay open for the page to listen on. The user allows it once
 * for the app; the question says it can reach devices at home.
 *
 * Binary data goes as base64 (`encoding: 'base64'`); without that it is text.
 * A one-off call returns what came back; a watch sends events, and a
 * connection the page opened from a watch is answered with the `reply` op.
 */
internal class MiniAppNet(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())

    /** Open connections from a listening server, by the id the page was given. */
    private val connections = mutableMapOf<String, Socket>()
    private var nextConnection = 1

    /** Sockets of one-off calls still running, and lookups still waiting: closed when the app leaves or loses the yes. */
    private val pendingSockets = mutableSetOf<AutoCloseable>()
    private val lookups = mutableSetOf<(String) -> Unit>()

    /** False from leaving or losing the yes until the app is back: no new socket opens meanwhile. */
    private var open = true

    /** Why open sockets were closed, told to the waiting call, or null. */
    private var closedFor: String? = null

    /** Calls still inside [localNetwork]; at most [MAX_IN_FLIGHT] at once. */
    private var inFlight = 0

    suspend fun localNetwork(options: JSONObject): JSONObject {
        synchronized(this) {
            if (inFlight >= MAX_IN_FLIGHT) throw MiniAppRefusal(tr("Too many network calls at once. Wait for one to finish."))
            inFlight++
        }
        try {
            return when (options.optString("op")) {
                "addresses" -> withContext(Dispatchers.IO) { addresses() }
                "tcp" -> withContext(Dispatchers.IO) { tcp(options) }
                "udp" -> withContext(Dispatchers.IO) { udp(options) }
                "devices" -> devices(options)
                "reply" -> withContext(Dispatchers.IO) { reply(options) }
                else -> throw MiniAppRefusal(tr("Ask for addresses, tcp, udp, devices or reply."))
            }
        } finally {
            synchronized(this) { inFlight-- }
        }
    }

    /** Starts listening, sending events to the page. The result closes the listener and its connections. */
    fun watch(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit = when (options.optString("op")) {
        "udp" -> watchUdp(options, send)
        "tcp" -> watchTcp(options, send)
        else -> throw MiniAppRefusal(tr("Ask to listen on tcp or udp."))
    }

    /** Closes every connection one of this app's listeners opened. */
    fun close() {
        synchronized(this) {
            connections.values.forEach { runCatching { it.close() } }
            connections.clear()
        }
        cancelPending(tr("Open the app, then try again"))
    }

    /** The app is on screen again: calls may open sockets and look up devices once more. */
    fun resume() {
        synchronized(this) {
            open = true
            closedFor = null
        }
    }

    /**
     * Ends the calls and lookups still waiting: leaving the app or losing the
     * yes stops them at once. With [blockNew], sockets stay closed until
     * [resume] (the app left, not only the permission taken back).
     */
    fun cancelPending(reason: String, blockNew: Boolean = false) {
        val sockets: List<AutoCloseable>
        val waiting: List<(String) -> Unit>
        synchronized(this) {
            if (blockNew) open = false
            closedFor = reason
            sockets = pendingSockets.toList()
            waiting = lookups.toList()
        }
        sockets.forEach { runCatching { it.close() } }
        waiting.forEach { cancel -> main.post { cancel(reason) } }
    }

    /** Adds [socket] to the ones [cancelPending] closes, or says no when the app has left. */
    private fun register(socket: AutoCloseable): Boolean = synchronized(this) {
        if (!open) return false
        pendingSockets += socket
        closedFor = null
        true
    }

    private fun addresses(): JSONObject {
        val items = JSONArray()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        for (iface in interfaces) {
            if (!runCatching { iface.isUp }.getOrDefault(false) || runCatching { iface.isLoopback }.getOrDefault(false)) continue
            for (address in runCatching { iface.inetAddresses.toList() }.getOrDefault(emptyList())) {
                if (address.isLoopbackAddress) continue
                if (address is Inet6Address && address.isLinkLocalAddress) continue
                val host = address.hostAddress?.substringBefore('%').orEmpty()
                if (host.isEmpty()) continue
                items.put(JSONObject().put("address", host).put("family", if (address is Inet4Address) "ipv4" else "ipv6").put("interface", iface.name))
            }
        }
        return JSONObject().put("items", items)
    }

    /** Connects, sends what the page gave, and reads the answer until it closes or goes quiet. */
    private fun tcp(options: JSONObject): JSONObject {
        val host = host(options)
        val port = port(options, "port", allowAny = false)
        val encoding = encoding(options)
        val timeout = options.optInt("timeoutMs", 3000).coerceIn(100, 15_000)
        val limit = options.optInt("maxBytes", MAX_BYTES).coerceIn(1, MAX_BYTES)
        // Decoded before anything opens, so bad data never reaches the network.
        val payload = if (options.has("data")) decode(options.optString("data"), encoding) else null
        val received = ByteArrayOutputStream()
        val socket = Socket()
        if (!register(socket)) {
            runCatching { socket.close() }
            throw MiniAppRefusal(closedFor ?: tr("Open the app, then try again"))
        }
        try {
            socket.use { open ->
                open.connect(InetSocketAddress(host, port), timeout)
                socket.soTimeout = timeout
                if (payload != null) {
                    open.getOutputStream().write(payload)
                    open.getOutputStream().flush()
                }
                val input = open.getInputStream()
                val buffer = ByteArray(16 * 1024)
                while (received.size() < limit) {
                    val read = try {
                        input.read(buffer, 0, minOf(buffer.size, limit - received.size()))
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (read < 0) break
                    received.write(buffer, 0, read)
                }
            }
        } catch (_: UnknownHostException) {
            throw MiniAppRefusal(tr("That address isn't on this network."))
        } catch (_: ConnectException) {
            throw MiniAppRefusal(tr("Nothing answered on that address. Check the device is switched on and on the same Wi-Fi."))
        } catch (_: SocketTimeoutException) {
            throw MiniAppRefusal(tr("Nothing answered on that address. Check the device is switched on and on the same Wi-Fi."))
        } catch (_: IOException) {
            throw MiniAppRefusal(closedFor ?: tr("That connection failed. Check the address and the device."))
        } finally {
            synchronized(this) { pendingSockets -= socket }
        }
        return JSONObject().put("data", encode(received.toByteArray(), encoding))
    }

    /** Sends one datagram and collects whatever answers for a moment. */
    private fun udp(options: JSONObject): JSONObject {
        val host = host(options)
        val port = port(options, "port", allowAny = false)
        val encoding = encoding(options)
        val timeout = options.optInt("timeoutMs", 1000).coerceIn(100, 5000)
        val data = decode(options.optString("data"), encoding)
        if (data.isEmpty()) throw MiniAppRefusal(tr("Give something to send."))
        if (data.size > MAX_DATAGRAM) throw MiniAppRefusal(tr("That is too big to send in one go."))
        val items = JSONArray()
        var total = 0
        val socket = DatagramSocket()
        if (!register(socket)) {
            runCatching { socket.close() }
            throw MiniAppRefusal(closedFor ?: tr("Open the app, then try again"))
        }
        try {
            socket.use { send ->
                send.broadcast = true
                val address = InetAddress.getByName(host)
                send.send(DatagramPacket(data, data.size, address, port))
                val deadline = System.currentTimeMillis() + timeout
                val buffer = ByteArray(MAX_DATAGRAM)
                while (items.length() < MAX_REPLIES && total < MAX_BYTES) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) break
                    send.soTimeout = left.toInt().coerceAtLeast(1)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        send.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val payload = packet.data.copyOf(packet.length)
                    if (items.length() > 0 && total + payload.size > MAX_BYTES) break
                    total += payload.size
                    items.put(
                        JSONObject()
                            .put("from", packet.address.hostAddress.orEmpty())
                            .put("port", packet.port)
                            .put("data", encode(payload, encoding)),
                    )
                }
            }
        } catch (_: UnknownHostException) {
            throw MiniAppRefusal(tr("That address isn't on this network."))
        } catch (_: IOException) {
            throw MiniAppRefusal(closedFor ?: tr("Couldn't send that. Check the device is switched on and on the same Wi-Fi."))
        } finally {
            synchronized(this) { pendingSockets -= socket }
        }
        return JSONObject().put("items", items)
    }

    /** Looks for devices that advertise a service on the network (DNS-SD) for a moment. */
    private suspend fun devices(options: JSONObject): JSONObject {
        val type = options.optString("type").ifEmpty { "_http._tcp." }
        if (!SERVICE_TYPE.matches(type)) throw MiniAppRefusal(tr("Give a service type like _http._tcp or _airplay._tcp."))
        val timeout = options.optInt("timeoutMs", 3000).coerceIn(500, 8000)
        val nsd = activity.applicationContext.getSystemService(NsdManager::class.java)
            ?: throw MiniAppRefusal(tr("This phone can't look for devices on your network."))
        return discover(nsd, type, timeout)
    }

    /**
     * One DNS-SD lookup. NsdManager calls back on its own thread and the
     * timeout runs on the main one, so every read and write of the lookup's
     * state happens on the main thread. Cancelling finishes the call with
     * [reason] and stops discovery.
     */
    private suspend fun discover(nsd: NsdManager, type: String, timeout: Int): JSONObject = suspendCancellableCoroutine { answer ->
        val items = LinkedHashMap<String, JSONObject>()
        val waiting = ArrayDeque<NsdServiceInfo>()
        var resolving: NsdServiceInfo? = null
        var started = false
        var ended = false
        lateinit var listener: NsdManager.DiscoveryListener
        lateinit var timeoutRunnable: Runnable
        var cancelLookup: ((String) -> Unit)? = null

        fun key(service: NsdServiceInfo) = service.serviceType.orEmpty() + "/" + service.serviceName.orEmpty()

        fun onMain(block: () -> Unit) {
            main.post { if (!ended) block() }
        }

        fun finish(problem: String?) {
            if (ended) return
            ended = true
            if (started) runCatching { nsd.stopServiceDiscovery(listener) }
            cancelLookup?.let { cancel -> synchronized(this@MiniAppNet) { lookups -= cancel } }
            main.removeCallbacks(timeoutRunnable)
            if (!answer.isActive) return
            if (problem != null) answer.resumeWithException(MiniAppRefusal(problem))
            else answer.resume(JSONObject().put("items", JSONArray(items.values.toList())))
        }

        fun resolveNext() {
            if (ended || resolving != null) return
            val service = waiting.removeFirstOrNull() ?: return
            resolving = service
            val resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = onMain {
                    resolving = null
                    resolveNext()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) = onMain {
                    val addresses = JSONArray()
                    @Suppress("DEPRECATION")
                    val all = if (Build.VERSION.SDK_INT >= 34) serviceInfo.hostAddresses else listOfNotNull(serviceInfo.host)
                    all.forEach { addresses.put(it.hostAddress.orEmpty()) }
                    items[key(serviceInfo)] = JSONObject()
                        .put("name", serviceInfo.serviceName.orEmpty())
                        .put("type", serviceInfo.serviceType.orEmpty())
                        .put("host", serviceInfo.host?.hostAddress ?: JSONObject.NULL)
                        .put("addresses", addresses)
                        .put("port", serviceInfo.port)
                    resolving = null
                    resolveNext()
                }
            }
            val sent = runCatching { nsd.resolveService(service, resolveListener) }.isSuccess
            if (!sent) {
                resolving = null
                resolveNext()
            }
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) = onMain {
                if (items.containsKey(key(service)) || waiting.any { key(it) == key(service) }) return@onMain
                if (waiting.size + items.size >= MAX_SERVICES) return@onMain
                waiting.add(service)
                resolveNext()
            }

            override fun onServiceLost(service: NsdServiceInfo) = onMain { items.remove(key(service)) }

            override fun onDiscoveryStopped(serviceType: String) = onMain { finish(null) }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = onMain { finish(null) }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        timeoutRunnable = Runnable { finish(null) }
        val cancel: (String) -> Unit = { reason -> finish(reason) }
        cancelLookup = cancel
        synchronized(this) { lookups += cancel }
        answer.invokeOnCancellation { main.post { finish(null) } }
        started = runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }.isSuccess
        if (!started) {
            finish(null)
            return@suspendCancellableCoroutine
        }
        main.postDelayed(timeoutRunnable, timeout.toLong())
    }

    /** Writes to a connection a listener opened, by the id the page was given. */
    private fun reply(options: JSONObject): JSONObject {
        val id = options.optString("connection")
        val socket = synchronized(this) { connections[id] } ?: throw MiniAppRefusal(tr("That connection has closed."))
        val bytes = decode(options.optString("data"), encoding(options))
        try {
            socket.getOutputStream().write(bytes)
            socket.getOutputStream().flush()
        } catch (_: IOException) {
            throw MiniAppRefusal(tr("That connection has closed."))
        }
        return JSONObject().put("sent", bytes.size)
    }

    /** Listens for datagrams, optionally on a multicast group, reporting each to the page. */
    private fun watchUdp(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val port = port(options, "port", allowAny = true)
        val slot = options.optString("group").takeIf { it.isNotEmpty() }?.let { text ->
            val address = runCatching { InetAddress.getByName(text) }.getOrNull()
            if (address == null || !address.isMulticastAddress) throw MiniAppRefusal(tr("That isn't a multicast group address."))
            address
        }
        val encoding = encoding(options)
        val closed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var socket: DatagramSocket? = null
        var multicast: WifiManager.MulticastLock? = null
        scope.launch {
            try {
                val listening: DatagramSocket = if (slot != null) MulticastSocket(null) else DatagramSocket(null)
                listening.reuseAddress = true
                listening.broadcast = true
                listening.bind(InetSocketAddress(port))
                socket = listening
                if (closed.get()) return@launch
                if (slot != null) {
                    // Wi-Fi drops multicast packets unless the app holds this lock.
                    multicast = activity.applicationContext.getSystemService(WifiManager::class.java)
                        ?.createMulticastLock("conduit-mini-app")
                        ?.apply { setReferenceCounted(false); runCatching { acquire() } }
                    (listening as MulticastSocket).joinGroup(InetSocketAddress(slot, port), null)
                }
                emit(send) { it.put("listening", listening.localPort) }
                val buffer = ByteArray(MAX_DATAGRAM)
                while (!closed.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        listening.receive(packet)
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        break
                    }
                    val data = encode(packet.data.copyOf(packet.length), encoding)
                    emit(send) {
                        it.put("from", packet.address.hostAddress.orEmpty())
                            .put("port", packet.port)
                            .put("data", data)
                    }
                }
            } catch (_: IOException) {
                if (!closed.get()) emit(send) { it.put("error", tr("Couldn't listen on that port. Another app may be using it.")) }
            } finally {
                runCatching { multicast?.release() }
                // Also closes a socket bound after the stop call ran.
                runCatching { socket?.close() }
            }
        }
        return {
            if (closed.compareAndSet(false, true)) {
                runCatching { socket?.close() }
                scope.cancel()
            }
        }
    }

    /** Opens a TCP server, reporting each connection and what arrives on it. */
    private fun watchTcp(options: JSONObject, send: (JSONObject) -> Unit): () -> Unit {
        val port = port(options, "port", allowAny = true)
        val encoding = encoding(options)
        val closed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var server: ServerSocket? = null
        val opened = mutableSetOf<String>()
        scope.launch {
            try {
                val listening = ServerSocket()
                listening.reuseAddress = true
                listening.bind(InetSocketAddress(port))
                server = listening
                if (closed.get()) return@launch
                emit(send) { it.put("listening", listening.localPort) }
                while (!closed.get()) {
                    val client = try {
                        listening.accept()
                    } catch (_: IOException) {
                        break
                    }
                    val id = synchronized(this@MiniAppNet) {
                        if (connections.size >= MAX_CONNECTIONS) null else {
                            val made = "c" + Integer.toString(nextConnection++, 36)
                            connections[made] = client
                            opened += made
                            made
                        }
                    }
                    if (id == null) {
                        runCatching { client.close() }
                        continue
                    }
                    emit(send) {
                        it.put("connection", id).put("from", client.inetAddress.hostAddress.orEmpty()).put("port", client.port)
                    }
                    scope.launch { readConnection(id, client, encoding, send) }
                }
            } catch (_: IOException) {
                if (!closed.get()) emit(send) { it.put("error", tr("Couldn't listen on that port. Another app may be using it.")) }
            } finally {
                // Also closes a server bound after the stop call ran.
                runCatching { server?.close() }
            }
        }
        return {
            if (closed.compareAndSet(false, true)) {
                runCatching { server?.close() }
                synchronized(this@MiniAppNet) {
                    opened.toList().forEach { id -> connections.remove(id)?.let { runCatching { it.close() } } }
                    opened.clear()
                }
                scope.cancel()
            }
        }
    }

    private fun readConnection(id: String, socket: Socket, encoding: String, send: (JSONObject) -> Unit) {
        try {
            val input = socket.getInputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                val data = encode(buffer.copyOf(read), encoding)
                emit(send) { it.put("connection", id).put("data", data) }
            }
        } catch (_: IOException) {
            // Closed or reset: reported below.
        } finally {
            synchronized(this) { connections.remove(id) }
            runCatching { socket.close() }
            emit(send) { it.put("connection", id).put("closed", true) }
        }
    }

    /** Sends an event from a background thread, on the main thread, only while the page is still there. */
    private fun emit(send: (JSONObject) -> Unit, build: (JSONObject) -> JSONObject) {
        main.post { runCatching { send(build(JSONObject())) } }
    }

    private fun host(options: JSONObject): String {
        val host = options.optString("host").trim()
        if (host.isEmpty() || host.length > 253 || host.any { it.isWhitespace() || it == '/' || it == '\\' }) {
            throw MiniAppRefusal(tr("Give an address on your network."))
        }
        return host
    }

    private fun port(options: JSONObject, name: String, allowAny: Boolean): Int {
        val port = options.optInt(name, if (allowAny) 0 else -1)
        if (port < 0 || port > 65535 || (!allowAny && port == 0)) throw MiniAppRefusal(tr("Give a port number from 1 to 65535."))
        return port
    }

    private fun encoding(options: JSONObject): String = encodingOf(options)

    companion object {
        const val TEXT = "text"
        const val BASE64 = "base64"
        const val MAX_BYTES = 1_000_000
        private const val MAX_DATAGRAM = 65_000
        private const val MAX_CONNECTIONS = 8
        private const val MAX_SERVICES = 20
        private const val MAX_REPLIES = 64
        private const val MAX_IN_FLIGHT = 20
        private val SERVICE_TYPE = Regex("""^_[A-Za-z0-9-]{1,32}\._(tcp|udp)\.?$""")

        /** The encoding a call asked for: text unless it says base64. */
        internal fun encodingOf(options: JSONObject): String = when (val value = options.optString("encoding").ifEmpty { TEXT }) {
            TEXT, BASE64 -> value
            else -> throw MiniAppRefusal(tr("Say text or base64 for the data."))
        }

        /** Bytes as the page asked: text as UTF-8, or base64 for anything binary. */
        internal fun encode(bytes: ByteArray, encoding: String): String =
            if (encoding == BASE64) Base64.getEncoder().encodeToString(bytes) else String(bytes, Charsets.UTF_8)

        internal fun decode(text: String, encoding: String): ByteArray =
            if (encoding == BASE64) {
                try {
                    Base64.getDecoder().decode(text)
                } catch (_: IllegalArgumentException) {
                    throw MiniAppRefusal(tr("That isn't base64 data."))
                }
            } else {
                text.toByteArray(Charsets.UTF_8)
            }
    }
}
