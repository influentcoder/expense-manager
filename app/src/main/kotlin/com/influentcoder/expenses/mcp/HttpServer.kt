package com.influentcoder.expenses.mcp

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Header names are lower-case. */
class HttpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
class HttpResponse(val status: Int, val body: String = "")

/**
 * Just enough HTTP/1.1 to serve small JSON requests from this device: loopback only, bounded
 * memory and threads, keep-alive. Idle, it is one thread blocked in accept() and costs no battery.
 */
class HttpServer(port: Int, private val handle: (HttpRequest) -> HttpResponse) : AutoCloseable {
    private val server = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
    private val open = Collections.synchronizedSet(HashSet<Socket>())
    private val pool = ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "mcp-http").apply { isDaemon = true }
    }

    val port: Int get() = server.localPort

    private val acceptor = Thread({
        while (!server.isClosed) {
            val s = try { server.accept() } catch (_: IOException) { continue }
            open += s
            try { pool.execute { serve(s) } } catch (_: java.util.concurrent.RejectedExecutionException) { drop(s) }
        }
    }, "mcp-accept").apply { isDaemon = true; start() }

    /** Once this returns, nothing can connect and no open connection is served any more. */
    override fun close() {
        server.close()
        // The port stays open until the thread blocked in accept() has let go of it.
        acceptor.join(1_000)
        synchronized(open) { open.toList() }.forEach(::drop)
        pool.shutdown()
    }

    private fun drop(s: Socket) {
        open -= s
        try { s.close() } catch (_: IOException) {}
    }

    private fun serve(s: Socket) {
        try {
            s.soTimeout = 30_000
            s.tcpNoDelay = true
            val input = BufferedInputStream(s.getInputStream())
            while (true) {
                val request = try {
                    read(input) ?: break
                } catch (e: BadRequest) {
                    write(s, HttpResponse(e.status), keepAlive = false)
                    break
                }
                val keepAlive = !request.headers["connection"].equals("close", ignoreCase = true)
                val response = try { handle(request) } catch (_: Exception) { HttpResponse(500) }
                write(s, response, keepAlive)
                if (!keepAlive) break
            }
        } catch (_: IOException) {
            // Client went away or sat idle.
        } finally {
            drop(s)
        }
    }

    private class BadRequest(val status: Int) : Exception()

    private fun read(input: InputStream): HttpRequest? {
        var budget = MAX_HEAD
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1) return null
                if (--budget < 0) throw BadRequest(431)
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                sb.append(c.toChar())
            }
        }
        val start = (line() ?: return null).split(' ')
        if (start.size != 3) throw BadRequest(400)
        val headers = HashMap<String, String>()
        while (true) {
            val l = line() ?: return null
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i <= 0) throw BadRequest(400)
            headers[l.substring(0, i).lowercase()] = l.substring(i + 1).trim()
        }
        if ("transfer-encoding" in headers) throw BadRequest(411)
        val length = headers["content-length"]?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadRequest(400) } ?: 0
        if (length > MAX_BODY) throw BadRequest(413)
        val body = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(body, off, length - off)
            if (n == -1) return null
            off += n
        }
        return HttpRequest(start[0], start[1].substringBefore('?'), headers, body)
    }

    private fun write(s: Socket, r: HttpResponse, keepAlive: Boolean) {
        val body = r.body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ${r.status} ${REASONS[r.status] ?: "Error"}\r\n")
            if (body.isNotEmpty()) append("Content-Type: application/json\r\n")
            append("Content-Length: ${body.size}\r\n")
            append(if (keepAlive) "Connection: keep-alive\r\n\r\n" else "Connection: close\r\n\r\n")
        }
        s.getOutputStream().apply { write(head.toByteArray() + body); flush() }
    }

    private companion object {
        const val MAX_HEAD = 32 * 1024
        const val MAX_BODY = 4 * 1024 * 1024
        val REASONS = mapOf(
            200 to "OK", 202 to "Accepted", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden",
            404 to "Not Found", 405 to "Method Not Allowed", 411 to "Length Required", 413 to "Content Too Large",
            431 to "Request Header Fields Too Large", 500 to "Internal Server Error",
        )
    }
}
