package app.conduit.android.launch

import app.conduit.android.data.MiniAppPhotos
import app.conduit.android.data.MiniAppWeb
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A small HTTP/1.1 server on the phone's loopback address only, for mini apps
 * installed through Chrome. One request per connection (`Connection: close`),
 * bounded header and body sizes, a read timeout, and a small worker pool, so
 * nothing a page sends can tie it up. Routing and security checks live in
 * [handler]; this class only speaks HTTP.
 *
 * No Android classes, so tests can run it on the JVM against real sockets.
 */
class MiniAppHttp(
    private val port: Int,
    private val handler: (Request) -> Response,
) {
    /** Why a question with photos is refused, asked on its headers alone, before its large body is read. */
    var refusal: (Request) -> Response? = { null }

    /** A question's photos stay in memory until it is answered, so only so many are taken at once. */
    private val photoRequests = Semaphore(MAX_PHOTO_REQUESTS)

    class Request(
        val method: String,
        val path: String,
        /** Header names in lower case; the last value wins. */
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    }

    class Response(
        val status: Int,
        val type: String,
        val body: ByteArray,
        val headers: Map<String, String> = emptyMap(),
    ) {
        companion object {
            fun text(status: Int, text: String, type: String = "text/plain; charset=utf-8", headers: Map<String, String> = emptyMap()) =
                Response(status, type, text.toByteArray(Charsets.UTF_8), headers)
        }
    }

    private val sockets = mutableListOf<ServerSocket>()
    private var workers: ExecutorService? = null

    /** Closes a connection whose request hasn't fully arrived by [REQUEST_DEADLINE_MS]. */
    private var deadlines: ScheduledExecutorService? = null

    @Volatile var running: Boolean = false
        private set

    /** The port actually bound (useful when [port] is 0 in tests). */
    @Volatile var boundPort: Int = -1
        private set

    /**
     * Binds 127.0.0.1 (required) and ::1 (if the phone has it; Chrome may try
     * either for `localhost`). False if the port is taken.
     */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val v4 = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), BACKLOG)
            }
        } catch (_: IOException) {
            return false
        }
        boundPort = v4.localPort
        sockets += v4
        // Chrome may try ::1 first for *.localhost. If the phone has IPv6 loopback, Conduit must own
        // that port too, or another app could answer there; only a phone without ::1 runs IPv4-only.
        val v6 = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::1"), boundPort), BACKLOG)
            }
        } catch (e: IOException) {
            if (ipv6Loopback()) {
                runCatching { v4.close() }
                sockets.clear()
                return false
            }
            null
        }
        v6?.let { sockets += it }
        deadlines = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "mini-app-http-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        workers = ThreadPoolExecutor(0, MAX_WORKERS, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue()) { r ->
            Thread(r, "mini-app-http").apply { isDaemon = true }
        }
        running = true
        for (server in sockets) {
            Thread({ acceptLoop(server) }, "mini-app-http-accept").apply { isDaemon = true }.start()
        }
        return true
    }

    /** Whether the phone has an IPv6 loopback address (replaceable in tests). */
    internal var ipv6Loopback: () -> Boolean = {
        runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null }.getOrDefault(false)
    }

    @Synchronized
    fun stop() {
        running = false
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        workers?.shutdownNow()
        workers = null
        deadlines?.shutdownNow()
        deadlines = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            // Loopback only: refuse anything that somehow arrives from elsewhere.
            if (!socket.inetAddress.isLoopbackAddress) {
                runCatching { socket.close() }
                continue
            }
            try {
                workers?.execute { serve(socket) } ?: socket.close()
            } catch (_: RejectedExecutionException) {
                runCatching {
                    socket.soTimeout = READ_TIMEOUT_MS
                    write(socket, Response.text(503, "Busy"))
                }
                runCatching { socket.close() }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.use {
            it.soTimeout = READ_TIMEOUT_MS
            // soTimeout bounds each read; this bounds the whole request, so a client trickling
            // one byte at a time can't hold a worker.
            val deadline = runCatching {
                deadlines?.schedule({ runCatching { socket.close() } }, REQUEST_DEADLINE_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
            var photos = false
            val response = try {
                val request = try {
                    read(BufferedInputStream(it.getInputStream())) { photos = true }
                } finally {
                    deadline?.cancel(false)
                }
                if (request == null) Response.text(400, "Bad request") else handler(request)
            } catch (e: Refused) {
                e.response
            } catch (_: SocketTimeoutException) {
                return
            } catch (_: IOException) {
                return
            } catch (_: RuntimeException) {
                Response.text(500, "Error")
            } catch (_: OutOfMemoryError) {
                Response.text(503, "Busy")
            } finally {
                if (photos) photoRequests.release()
            }
            runCatching { write(it, response) }
        }
    }

    private class Refused(val response: Response) : IOException()

    private fun tooLarge(status: Int) = Refused(Response.text(status, "Too large"))

    /** Parses one request, or null if it's malformed. [onPhotos] is told once it has taken one of [photoRequests]. */
    private fun read(input: InputStream, onPhotos: () -> Unit): Request? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val method = parts[0]
        if (method.isEmpty() || !method.all { c -> c in 'A'..'Z' }) return null
        val path = parts[1].substringBefore('?').substringBefore('#')
        if (!path.startsWith("/")) return null
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            headers[line.substring(0, colon).trim().lowercase(Locale.US)] = line.substring(colon + 1).trim()
        }
        if (headers["transfer-encoding"] != null) return null
        val length = headers["content-length"]?.let { it.toIntOrNull() ?: return null } ?: 0
        if (length < 0) return null
        val photos = path == MiniAppWeb.ASK_PHOTOS_PATH
        if (photos) refusal(Request(method, path, headers, ByteArray(0)))?.let { throw Refused(it) }
        if (length > if (photos) MiniAppPhotos.MAX_REQUEST else MAX_BODY) throw tooLarge(413)
        if (photos) {
            if (!photoRequests.tryAcquire()) throw Refused(Response.text(503, "Busy"))
            onPhotos()
        }
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        return Request(method, path, headers, body)
    }

    /** Reads up to the blank line that ends the headers. */
    private fun readHead(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < 4) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            if (out.size() > MAX_HEAD) throw tooLarge(431)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
        }
        return out.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n")
    }

    private fun write(socket: Socket, response: Response) {
        val head = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(reason(response.status)).append("\r\n")
            append("Content-Type: ").append(response.type).append("\r\n")
            append("Content-Length: ").append(response.body.size).append("\r\n")
            append("Connection: close\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            for ((name, value) in response.headers) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(response.body)
        out.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        410 -> "Gone"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        421 -> "Misdirected Request"
        423 -> "Locked"
        431 -> "Request Header Fields Too Large"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        private const val BACKLOG = 16
        private const val MAX_WORKERS = 6
        private const val READ_TIMEOUT_MS = 5_000
        const val REQUEST_DEADLINE_MS = 10_000L
        const val MAX_HEAD = 16 * 1024
        private const val MAX_PHOTO_REQUESTS = 2

        /** Room for the longest `hermes.ask` prompt with every character escaped as `\uXXXX`. */
        const val MAX_BODY = 256 * 1024
    }
}
