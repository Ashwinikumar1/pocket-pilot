package dev.mobilecontrol.agent.mcp

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * DEV-MODE transport: MCP "Streamable HTTP" (stateless, JSON responses) at
 * http://127.0.0.1:8080/mcp on the phone.
 *
 * Security model:
 *  - Binds to loopback only. Your laptop reaches it through `adb forward tcp:8080 tcp:8080`
 *    (USB or wireless debugging), so nothing is exposed on Wi-Fi.
 *  - Every request needs `Authorization: Bearer <token>` (random 256-bit token shown in the app),
 *    so other apps on the phone can't drive it either.
 *  - Requests carrying a non-localhost Origin are rejected (blocks web pages / DNS rebinding).
 *  - Strict size limits, timeouts, a small thread pool and a rate limit.
 *
 * TODO(security): this is a deliberately tiny HTTP/1.1 parser (no chunked bodies, no keep-alive)
 * used only for local development; it is replaced by the authenticated outbound WebSocket
 * to Cloud Run in production, so no general-purpose HTTP server library is bundled.
 */
class LocalMcpServer(
    private val protocol: McpProtocol,
    private val tokenProvider: () -> String,
    private val port: Int = DEFAULT_PORT,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers = ThreadPoolExecutor(
        2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
    )
    private val limiter = RateLimiter(capacity = 30, refillPerSecond = 15.0)

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    @Throws(IOException::class)
    fun start() {
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16)
        }
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "mcp-accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "MCP server listening on 127.0.0.1:$port/mcp")
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (ignored: IOException) {
        }
        serverSocket = null
        workers.shutdownNow()
        Log.i(TAG, "MCP server stopped")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                break // closed by stop()
            } catch (e: IOException) {
                Log.w(TAG, "accept failed", e)
                continue
            }
            try {
                workers.execute { serve(client) }
            } catch (e: RejectedExecutionException) {
                respondQuietly(client, 503, "Busy")
            }
        }
    }

    private fun serve(client: Socket) {
        client.use { s ->
            try {
                s.soTimeout = READ_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                handle(input, out)
            } catch (e: HttpError) {
                respondQuietly(s, e.status, e.message ?: "Error")
            } catch (e: IOException) {
                Log.d(TAG, "Connection error: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun handle(input: InputStream, out: OutputStream) {
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpError(400, "Bad request")
        val method = parts[0]
        val path = parts[1].substringBefore('?')

        val headers = HashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(input) ?: throw HttpError(400, "Bad request")
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES || headers.size > 64) throw HttpError(431, "Headers too large")
            val colon = line.indexOf(':')
            if (colon <= 0) throw HttpError(400, "Bad header")
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        if (!limiter.tryAcquire()) throw HttpError(429, "Too many requests")
        if (path != "/mcp") throw HttpError(404, "Not found")

        headers["origin"]?.let { origin ->
            if (!isLocalOrigin(origin)) throw HttpError(403, "Forbidden origin")
        }

        // GET (server→client SSE stream) and DELETE (session end) are optional in the spec;
        // this stateless server only supports POST.
        if (method != "POST") {
            write(out, 405, "Method not allowed".toByteArray(), "text/plain", mapOf("Allow" to "POST"))
            return
        }

        if (!isAuthorized(headers["authorization"])) {
            write(out, 401, "Unauthorized".toByteArray(), "text/plain", mapOf("WWW-Authenticate" to "Bearer"))
            return
        }

        if (headers.containsKey("transfer-encoding")) throw HttpError(501, "Chunked bodies not supported")
        val contentType = headers["content-type"].orEmpty().lowercase()
        if (!contentType.startsWith("application/json")) throw HttpError(415, "Content-Type must be application/json")
        val length = headers["content-length"]?.toIntOrNull() ?: throw HttpError(411, "Content-Length required")
        if (length < 0 || length > MAX_BODY_BYTES) throw HttpError(413, "Body too large")

        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw HttpError(400, "Truncated body")
            read += n
        }

        val response = protocol.handle(String(body, Charsets.UTF_8))
        if (response == null) {
            write(out, 202, ByteArray(0), null, emptyMap())
        } else {
            write(out, 200, response.toByteArray(Charsets.UTF_8), "application/json", emptyMap())
        }
    }

    private fun isAuthorized(header: String?): Boolean {
        if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) return false
        val presented = header.substring(7).trim().toByteArray(Charsets.UTF_8)
        val expected = tokenProvider().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(presented, expected) // constant-time
    }

    private fun isLocalOrigin(origin: String): Boolean =
        LOCAL_ORIGIN.matches(origin.lowercase())

    /** Reads one CRLF-terminated header line (ISO-8859-1), bounded in length. */
    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else throw HttpError(400, "Bad request")
            if (b == '\n'.code) break
            if (buf.size() >= MAX_LINE_BYTES) throw HttpError(431, "Line too long")
            buf.write(b)
        }
        return buf.toString("ISO-8859-1").trimEnd('\r')
    }

    private fun write(out: OutputStream, status: Int, body: ByteArray, type: String?, extra: Map<String, String>) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        if (type != null) sb.append("Content-Type: ").append(type).append("; charset=utf-8\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Connection: close\r\n")
        extra.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun respondQuietly(s: Socket, status: Int, message: String) {
        try {
            if (!s.isClosed) write(s.getOutputStream(), status, message.toByteArray(), "text/plain", emptyMap())
        } catch (ignored: IOException) {
        } finally {
            try {
                s.close()
            } catch (ignored: IOException) {
            }
        }
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        501 -> "Not Implemented"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private class HttpError(val status: Int, message: String) : IOException(message)

    /** Simple token bucket shared by all connections. */
    private class RateLimiter(private val capacity: Int, private val refillPerSecond: Double) {
        private var tokens = capacity.toDouble()
        private var last = System.nanoTime()

        @Synchronized
        fun tryAcquire(): Boolean {
            val now = System.nanoTime()
            tokens = minOf(capacity.toDouble(), tokens + (now - last) / 1e9 * refillPerSecond)
            last = now
            if (tokens < 1.0) return false
            tokens -= 1.0
            return true
        }
    }

    companion object {
        private const val TAG = "LocalMcpServer"
        const val DEFAULT_PORT = 8080
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_BODY_BYTES = 1024 * 1024
        private val LOCAL_ORIGIN = Regex("^https?://(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d{1,5})?$")
    }
}
