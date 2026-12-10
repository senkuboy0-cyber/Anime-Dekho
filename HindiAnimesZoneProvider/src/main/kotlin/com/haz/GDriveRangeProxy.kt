package com.haz

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * GDriveRangeProxy - a tiny local HTTP proxy that makes Range-less upstream
 * video URLs playable and seekable in ExoPlayer.
 *
 * WHY: the "Instant Download" buttons (GDFlix instant DL, GDShare instant)
 * resolve to video-downloads.googleusercontent.com URLs served by
 * "UploadServer", which IGNORES Range requests: every request answers
 * 200 + the whole body without Accept-Ranges / Content-Range headers.
 * ExoPlayer needs 206 + Content-Range to open and seek a stream, so the
 * raw URL cannot be played directly.
 *
 * IMPLEMENTATION NOTES (why there is no NanoHTTPD any more):
 *  - NanoHTTPD was previously pulled in with
 *      implementation("org.nanohttpd:nanohttpd:2.3.1")
 *    but the CloudStream gradle plugin only dexes the project's own
 *    classes into the .cs3 (compileDex input = compileDebugKotlin output),
 *    and the app itself does not ship fi.iki.elonen classes. At runtime the
 *    plugin therefore died with NoClassDefFoundError: fi/iki/elonen/NanoHTTPD
 *    the moment the proxy was touched, which killed every extractor of this
 *    plugin at once. The server is now a self-contained raw-socket HTTP/1.1
 *    implementation using only java.net/java.io, so everything it needs is
 *    dexed into the plugin itself.
 *
 * HOW:
 *  1. A ServerSocket listens on a localhost port; every accepted socket is
 *     handled by a small worker pool. Only the request line + headers are
 *     parsed (GET/HEAD carry no body).
 *  2. The upstream is probed with a HEAD request (no body download) and its
 *     {size, mime, disposition} are cached briefly.
 *  3. Every response carries EXACTLY ONE framing header (Content-Length),
 *     never Transfer-Encoding, so no strict HTTP stack can reject it.
 *  4. One sequential upstream connection is shared per URL. Forward reads
 *     (offset >= current position) continue on the same connection, so
 *     sequential playback and forward seeks cost no extra upstream request.
 *     A backward seek closes the connection, reopens it once and skips to
 *     the requested offset (the upstream cannot skip server-side).
 *  5. A new client request may "steal" the shared stream from an abandoned
 *     one: opening at a different offset disconnects the previous
 *     connection, which immediately unblocks the displaced worker thread
 *     (no deadlocks, no stuck locks).
 *  6. Client aborts (ExoPlayer drops the socket whenever it seeks) are
 *     normal and handled silently.
 *  7. Every response is sent with "Connection: close" and the socket is
 *     closed afterwards, so a truncated response can never desync the
 *     framing of a following request on the same socket.
 */
class GDriveRangeProxy(port: Int) : Runnable {

    companion object {
        private const val UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val META_TTL_MS = 60_000L
        private const val IDLE_STREAM_TTL_MS = 180_000L
        private const val UPSTREAM_BUFFER = 64 * 1024
        private const val CLIENT_HEAD_TIMEOUT_MS = 20_000
        private val EMPTY_RANGE = LongArray(0)
    }

    private data class Meta(val size: Long, val mime: String, val disposition: String)

    private val metaLock = Any()
    private val metaCache = HashMap<String, Meta>()
    private val metaAt = HashMap<String, Long>()

    private val streamsLock = Any()
    private val streams = HashMap<String, UpstreamStream>()

    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "gdrive-proxy-worker").apply { isDaemon = true }
    }

    private val server = ServerSocket(port, 50, InetSocketAddress("127.0.0.1", port).address)

    override fun run() {
        while (!server.isClosed) {
            try {
                val client = server.accept()
                pool.execute { serveConnection(client) }
            } catch (e: Exception) {
                if (server.isClosed) return
            }
        }
    }

    fun stop() {
        runCatching { server.close() }
        synchronized(streamsLock) {
            streams.values.forEach { it.close() }
            streams.clear()
        }
        synchronized(metaLock) {
            metaCache.clear()
            metaAt.clear()
        }
    }

    // ------------------------------------------------------------- upstream

    private fun openUpstream(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept", "*/*")
        return conn
    }

    private fun readMeta(conn: HttpURLConnection): Meta {
        var size = conn.contentLengthLong
        if (size <= 0) {
            conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { size = it }
        }
        if (size <= 0) throw IOException("upstream reports no size")
        return Meta(
            size,
            conn.contentType ?: "application/octet-stream",
            conn.getHeaderField("Content-Disposition") ?: ""
        )
    }

    private fun probeWithMethod(url: String, method: String): Meta {
        val conn = openUpstream(url)
        try {
            conn.requestMethod = method
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return readMeta(conn)
        } finally {
            conn.disconnect()
        }
    }

    /** HEAD first (never downloads a body); GET fallback for odd servers. */
    private fun probe(url: String): Meta {
        synchronized(metaLock) {
            val cached = metaCache[url]
            val at = metaAt[url]
            if (cached != null && at != null && System.currentTimeMillis() - at < META_TTL_MS) {
                return cached
            }
        }

        var headError: Exception? = null
        try {
            val meta = probeWithMethod(url, "HEAD")
            synchronized(metaLock) {
                metaCache[url] = meta
                metaAt[url] = System.currentTimeMillis()
            }
            return meta
        } catch (e: Exception) {
            headError = e
        }

        // GET fallback: reads only the response headers, then disconnects.
        val conn = openUpstream(url)
        try {
            val meta = readMeta(conn)
            synchronized(metaLock) {
                metaCache[url] = meta
                metaAt[url] = System.currentTimeMillis()
            }
            return meta
        } catch (e: Exception) {
            throw headError ?: e
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------- shared streams

    /**
     * One sequential upstream connection per URL, shared by consecutive
     * client requests. [open] claims the stream for a request; while claimed
     * the worker reads through [Session.read], which advances [pos]. A new
     * [open] may displace (disconnect) the current connection when it cannot
     * be reused, which instantly unblocks the displaced reader.
     */
    private inner class UpstreamStream(val url: String) {
        private val monitor = Any()
        private var connection: HttpURLConnection? = null
        private var stream: BufferedInputStream? = null
        private var pos: Long = -1          // offset of the next byte the stream delivers
        private var owner = 0L              // session id allowed to read; 0 = idle
        private var counter = 0L

        @Volatile
        var lastUsed: Long = System.currentTimeMillis()
            private set

        fun isIdleAndStale(now: Long): Boolean = synchronized(monitor) {
            owner == 0L && now - lastUsed > IDLE_STREAM_TTL_MS
        }

        fun close() {
            synchronized(monitor) {
                killLocked()
                owner = 0L
            }
        }

        /** Close and forget the current connection. Caller holds [monitor]. */
        private fun killLocked() {
            val inStream = stream
            val conn = connection
            stream = null
            connection = null
            pos = -1
            runCatching { inStream?.close() }
            runCatching { conn?.disconnect() }
        }

        private fun skipFully(input: InputStream, bytes: Long): Boolean {
            var remaining = bytes
            val buf = ByteArray(32 * 1024)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) return false
                remaining -= n
            }
            return true
        }

        inner class Session internal constructor(val id: Long, source: InputStream) {
            var input: InputStream? = source

            fun read(buf: ByteArray, off: Int, len: Int): Int {
                val inStream = input ?: return -1
                val n = try {
                    inStream.read(buf, off, len)
                } catch (e: Exception) {
                    abandon()
                    return -1
                }
                synchronized(monitor) {
                    if (owner != id) {
                        // the stream was stolen while we were blocked reading
                        runCatching { inStream.close() }
                        input = null
                        return -1
                    }
                    if (n > 0) {
                        pos += n
                    } else {
                        // upstream EOF or error
                        killLocked()
                        owner = 0L
                        input = null
                    }
                }
                return n
            }

            /** Give the stream back idle + positioned (reusable by the next request). */
            fun release() {
                synchronized(monitor) {
                    if (owner == id) {
                        owner = 0L
                        lastUsed = System.currentTimeMillis()
                    }
                }
            }

            fun abandon() {
                synchronized(monitor) {
                    if (owner == id) {
                        killLocked()
                        owner = 0L
                        lastUsed = System.currentTimeMillis()
                    }
                }
                input = null
            }
        }

        /**
         * Claim the stream for a new client request at [offset]. Reuses the
         * idle positioned stream (forward skip on the same connection);
         * otherwise disconnects the current one and opens + skips a fresh
         * connection. Returns null when the upstream cannot serve the offset.
         */
        fun open(offset: Long): Session? {
            var capturedReuse: InputStream? = null
            var capturedSkipFrom = 0L
            val id = synchronized(monitor) {
                val newId = ++counter
                val current = stream
                if (current != null && owner == 0L && pos in 0..offset) {
                    owner = newId
                    capturedReuse = current
                    capturedSkipFrom = pos
                } else {
                    killLocked()          // displaces the current owner, if any
                    owner = newId
                }
                lastUsed = System.currentTimeMillis()
                newId
            }

            val reuse: InputStream? = capturedReuse
            if (reuse != null) {
                try {
                    if (!skipFully(reuse, offset - capturedSkipFrom)) {
                        synchronized(monitor) {
                            if (owner == id) {
                                killLocked()
                                owner = 0L
                            }
                        }
                        return null
                    }
                } catch (e: Exception) {
                    synchronized(monitor) {
                        if (owner == id) {
                            killLocked()
                            owner = 0L
                        }
                    }
                    return null
                }
                synchronized(monitor) {
                    if (owner == id) pos = offset
                }
                return Session(id, reuse)
            }

            // fresh connection, opened and positioned outside the monitor
            var conn: HttpURLConnection? = null
            var inStream: BufferedInputStream? = null
            try {
                val c = openUpstream(url)
                conn = c
                val i = BufferedInputStream(c.inputStream, UPSTREAM_BUFFER)
                inStream = i
                if (offset > 0 && !skipFully(i, offset)) {
                    throw IOException("upstream ended before the requested offset")
                }
            } catch (e: Exception) {
                runCatching { inStream?.close() }
                runCatching { conn?.disconnect() }
                synchronized(monitor) {
                    if (owner == id) owner = 0L
                }
                return null
            }

            val finalConn = conn
            val finalIn = inStream
            if (finalConn == null || finalIn == null) return null
            synchronized(monitor) {
                if (owner != id) {
                    // another request stole the stream while we were connecting
                    runCatching { finalIn.close() }
                    runCatching { finalConn.disconnect() }
                    return null
                }
                connection = finalConn
                stream = finalIn
                pos = offset
            }
            return Session(id, finalIn)
        }
    }

    private fun streamFor(url: String): UpstreamStream {
        synchronized(streamsLock) {
            val now = System.currentTimeMillis()
            val iter = streams.entries.iterator()
            while (iter.hasNext()) {
                val old = iter.next().value
                if (old.isIdleAndStale(now)) {
                    old.close()
                    iter.remove()
                }
            }
            return streams.getOrPut(url) { UpstreamStream(url) }
        }
    }

    // ------------------------------------------------------------ ranges

    /**
     * Parses a single-range "bytes=" header.
     * null        = no / ignorable range header (serve 200)
     * EMPTY_RANGE = unsatisfiable (serve 416)
     * else        = longArrayOf(start, end)
     */
    private fun parseRangeHeader(header: String?, total: Long): LongArray? {
        if (header.isNullOrBlank()) return null
        val h = header.trim().lowercase()
        if (!h.startsWith("bytes=")) return null
        var spec = h.removePrefix("bytes=")
        val comma = spec.indexOf(',')
        if (comma >= 0) spec = spec.substring(0, comma)
        spec = spec.trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash)
        val b = spec.substring(dash + 1)
        return try {
            val start: Long
            val end: Long
            if (a.isEmpty()) {
                val n = b.toLong()
                if (n <= 0) return null
                start = maxOf(0L, total - n)          // suffix: last N bytes
                end = total - 1
            } else {
                start = a.toLong()
                end = if (b.isEmpty()) total - 1 else b.toLong()
            }
            when {
                start < 0 -> null
                start >= total -> EMPTY_RANGE
                end < start -> EMPTY_RANGE
                else -> longArrayOf(start, minOf(end, total - 1))
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    // ------------------------------------------------------------ serving

    private class RequestHead(val method: String, val target: String, val headers: Map<String, String>)

    /** Reads and parses the request line + headers; null on immediate EOF. */
    private fun readRequestHead(input: InputStream): RequestHead? {
        val head = ByteArray(8192)
        var len = 0
        while (true) {
            if (len >= head.size) return null            // header too large
            val n = input.read(head, len, head.size - len)
            if (n < 0) {
                if (len == 0) return null                 // clean EOF before anything
                throw IOException("eof inside request head")
            }
            len += n
            // look for \r\n\r\n inside the first (len) bytes
            val text = String(head, 0, len, StandardCharsets.ISO_8859_1)
            val end = text.indexOf("\r\n\r\n")
            if (end >= 0) {
                val lines = text.substring(0, end).split("\r\n")
                val requestLine = lines.firstOrNull() ?: return null
                val parts = requestLine.split(" ")
                if (parts.size < 3) return null
                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val c = line.indexOf(':')
                    if (c <= 0) continue
                    headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
                }
                return RequestHead(parts[0].uppercase(), parts[1], headers)
            }
        }
    }

    /** ?url= extractor: url-encoded absolute http(s) url. */
    private fun targetUrl(target: String): String? {
        val q = target.indexOf('?')
        if (q < 0) return null
        for (pair in target.substring(q + 1).split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq) != "url") continue
            val value = try {
                URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            } catch (e: Exception) {
                continue
            }
            if (value.startsWith("http://") || value.startsWith("https://")) return value
        }
        return null
    }

    private fun serveConnection(client: Socket) {
        try {
            client.soTimeout = CLIENT_HEAD_TIMEOUT_MS
            client.tcpNoDelay = true
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val head = readRequestHead(input) ?: return
            handle(client, head, out)
        } catch (e: Exception) {
            // client aborted mid-head or sent garbage; nothing to answer
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handle(client: Socket, head: RequestHead, out: OutputStream) {
        val url = targetUrl(head.target)
        if (url == null) {
            writeSimple(out, 400, "Bad Request", "missing ?url=")
            return
        }

        val meta = try {
            probe(url)
        } catch (e: Exception) {
            writeSimple(out, 502, "Bad Gateway", "upstream unavailable: ${e.message}")
            return
        }

        val range = parseRangeHeader(head.headers["range"], meta.size)
        if (range != null && range.isEmpty()) {
            val h = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Type: text/plain\r\n")
                append("Content-Length: 0\r\n")
                append("Content-Range: bytes */${meta.size}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            writeAll(out, h.toByteArray(StandardCharsets.ISO_8859_1))
            return
        }

        val start: Long
        val end: Long
        val code: Int
        val reason: String
        if (range == null) {
            start = 0
            end = meta.size - 1
            code = 200
            reason = "OK"
        } else {
            start = range[0]
            end = range[1]
            code = 206
            reason = "Partial Content"
        }
        val length = end - start + 1

        val baseHeaders = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: ${meta.mime}\r\n")
            append("Content-Length: $length\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (range != null) append("Content-Range: bytes $start-$end/${meta.size}\r\n")
            if (meta.disposition.isNotEmpty()) append("Content-Disposition: ${meta.disposition}\r\n")
            append("Connection: close\r\n\r\n")
        }

        if (head.method == "HEAD") {
            // headers only, exactly one Content-Length, no body
            writeAll(out, baseHeaders.toByteArray(StandardCharsets.ISO_8859_1))
            return
        }
        if (head.method != "GET") {
            writeSimple(out, 405, "Method Not Allowed", "GET/HEAD only")
            return
        }

        writeAll(out, baseHeaders.toByteArray(StandardCharsets.ISO_8859_1))

        // stream the body with client-abort detection
        val shared = streamFor(url)
        var session: UpstreamStream.Session? = null
        val buf = ByteArray(UPSTREAM_BUFFER)
        var remaining = length
        try {
            val s = shared.open(start) ?: return   // upstream unusable; the socket closes
            session = s
            while (remaining > 0) {
                val want = minOf(buf.size.toLong(), remaining).toInt()
                val n = s.read(buf, 0, want)
                if (n <= 0) break
                try {
                    writeAll(out, buf, n)
                } catch (e: IOException) {
                    // client aborted (ExoPlayer dropped the socket) - normal on seeks
                    s.abandon()
                    return
                }
                remaining -= n
            }
            if (remaining == 0L) s.release() else s.abandon()
        } catch (e: Exception) {
            session?.abandon()
        }
        // Connection: close was promised, so the finally in serveConnection closes the socket
    }

    private fun writeSimple(out: OutputStream, code: Int, reason: String, message: String) {
        try {
            val body = message.toByteArray(StandardCharsets.UTF_8)
            val h = buildString {
                append("HTTP/1.1 $code $reason\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(h.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(body)
            out.flush()
        } catch (e: Exception) {
            // client went away; nothing to do
        }
    }

    private fun writeAll(out: OutputStream, data: ByteArray) {
        out.write(data)
        out.flush()
    }

    private fun writeAll(out: OutputStream, data: ByteArray, len: Int) {
        out.write(data, 0, len)
        out.flush()
    }
}

/**
 * Lazy singleton wrapper: starts the proxy on a free localhost port on first
 * use and rebuilds it if it ever dies.
 */
object GDriveProxy {
    @Volatile private var thread: Thread? = null
    @Volatile private var proxy: GDriveRangeProxy? = null
    @Volatile private var port: Int = 0

    /**
     * When true, localhost urls are unusable (the stream is fetched by another
     * device, e.g. while casting) and direct urls are emitted instead.
     */
    @Volatile var forceDirect: Boolean = false

    @Synchronized
    private fun ensureStarted(): Boolean {
        proxy?.let { return true }
        val freePort = try {
            ServerSocket(0).use { it.localPort }
        } catch (e: Exception) {
            return false
        }
        return try {
            val p = GDriveRangeProxy(freePort)
            val t = Thread(p, "gdrive-proxy-acceptor").apply {
                isDaemon = true
                start()
            }
            proxy = p
            thread = t
            port = freePort
            true
        } catch (e: Exception) {
            proxy = null
            thread = null
            false
        }
    }

    /**
     * Wraps a Range-less direct url into a seekable local proxy url. Falls
     * back to the direct url when the proxy cannot start or when localhost
     * urls cannot work (casting): an unseekable stream is still better than
     * a link that can never load.
     */
    fun playable(directUrl: String): String {
        if (forceDirect) return directUrl
        val started = try {
            ensureStarted()
        } catch (e: Exception) {
            false
        }
        return if (started) {
            "http://127.0.0.1:$port/?url=" + java.net.URLEncoder.encode(directUrl, "UTF-8")
        } else {
            directUrl
        }
    }
}
