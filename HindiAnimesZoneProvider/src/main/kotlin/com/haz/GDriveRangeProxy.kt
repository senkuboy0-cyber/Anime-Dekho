package com.haz

import fi.iki.elonen.NanoHTTPD
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder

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
 * HOW (and why it was rewritten):
 *  1. GET /?url=<encoded upstream> is served on a localhost port.
 *  2. The upstream is probed with a HEAD request (no body download) and its
 *     {size, mime, disposition} are cached briefly.
 *  3. Every response carries EXACTLY ONE framing header. The old
 *     implementation used newChunkedResponse() plus a manual Content-Length
 *     header, which made NanoHTTPD send BOTH "Transfer-Encoding: chunked"
 *     AND "Content-Length" - an HTTP/1.1 protocol violation (RFC 7230) that
 *     strict HTTP stacks (Cronet/Chromium, strict OkHttp builds) reject,
 *     surfacing in CloudStream as a "remote error". All responses are now
 *     fixed-length: a single Content-Length header and never chunked.
 *  4. One sequential upstream connection is shared per URL. Forward reads
 *     (offset >= current position) continue on the same connection, so
 *     sequential playback and forward seeks cost no extra upstream request.
 *     A backward seek closes the connection, reopens it once and skips to
 *     the requested offset (the upstream cannot skip server-side).
 *  5. A new client request may "steal" the shared stream from an abandoned
 *     one: opening at a different offset disconnects the previous
 *     connection, which immediately unblocks the displaced session thread
 *     (no deadlocks, no stuck locks).
 *  6. Client aborts (ExoPlayer closes connections whenever it seeks) are
 *     normal and are handled silently.
 *  7. Every response is sent with "Connection: close" so a truncated
 *     response (upstream died mid-stream) can never desync the framing of
 *     the next request on the same socket.
 *
 * Notes:
 *  - Upstream URLs from these providers are short-lived (~minutes). Resolve
 *    a fresh one, then immediately hand the proxy url to the player.
 *  - Deliberately stays on HttpURLConnection so the file can be dropped into
 *    any extension without extra dependencies (besides NanoHTTPD itself).
 */
class GDriveRangeProxy(port: Int) : NanoHTTPD("127.0.0.1", port) {

    companion object {
        private const val UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val META_TTL_MS = 60_000L
        private const val IDLE_STREAM_TTL_MS = 180_000L
        private const val UPSTREAM_BUFFER = 64 * 1024
        private val EMPTY_RANGE = LongArray(0)
    }

    private data class Meta(val size: Long, val mime: String, val disposition: String)

    private val metaLock = Any()
    private val metaCache = HashMap<String, Meta>()
    private val metaAt = HashMap<String, Long>()

    private val streamsLock = Any()
    private val streams = HashMap<String, UpstreamStream>()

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
        if (size <= 0) throw IllegalStateException("upstream reports no size")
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
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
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
     * the session reads through [Session.read], which advances [pos]. A new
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
                    throw IllegalStateException("upstream ended before the requested offset")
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
     * else        = long[]{start, end}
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

    private fun targetUrl(session: IHTTPSession): String? {
        val path = session.uri ?: return null
        if (path == "/" || path.isEmpty()) {
            val url = session.parameters["url"]?.firstOrNull() ?: return null
            return url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }
        return null
    }

    private fun errorResponse(status: Response.IStatus, message: String): Response {
        val r = newFixedLengthResponse(status, "text/plain", message)
        r.closeConnection(true)
        return r
    }

    override fun serve(session: IHTTPSession): Response {
        val url = targetUrl(session)
            ?: return errorResponse(Response.Status.BAD_REQUEST, "missing ?url=")

        val meta = try {
            probe(url)
        } catch (e: Exception) {
            return errorResponse(
                Response.Status.INTERNAL_ERROR,
                "upstream unavailable: ${e.message}"
            )
        }

        val range = parseRangeHeader(session.headers["range"], meta.size)
        if (range != null && range.isEmpty()) {
            val r = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "")
            r.addHeader("Content-Range", "bytes */${meta.size}")
            r.closeConnection(true)
            return r
        }

        val start: Long
        val end: Long
        val status: Response.IStatus
        if (range == null) {
            start = 0
            end = meta.size - 1
            status = Response.Status.OK
        } else {
            start = range[0]
            end = range[1]
            status = Response.Status.PARTIAL_CONTENT
        }
        val length = end - start + 1

        if (session.method == Method.HEAD) {
            // contentLength = the range length so exactly ONE Content-Length
            // header is printed; the empty stream guarantees no body for HEAD.
            val r = newFixedLengthResponse(
                status, meta.mime, ByteArrayInputStream(ByteArray(0)), length
            )
            r.addHeader("Accept-Ranges", "bytes")
            if (range != null) r.addHeader("Content-Range", "bytes ${start}-${end}/${meta.size}")
            if (meta.disposition.isNotEmpty()) r.addHeader("Content-Disposition", meta.disposition)
            r.closeConnection(true)
            return r
        }
        if (session.method != Method.GET) {
            return errorResponse(Response.Status.METHOD_NOT_ALLOWED, "GET/HEAD only")
        }

        val shared = streamFor(url)

        val pipe = object : InputStream() {
            private var active: UpstreamStream.Session? = null
            private var remaining = length
            private var done = false

            private fun ensureOpen(): Boolean {
                if (done) return false
                if (active == null) {
                    active = shared.open(start)
                    if (active == null) {
                        done = true
                        return false
                    }
                }
                return true
            }

            private fun finish() {
                if (done) return
                done = true
                active?.release()
                active = null
            }

            override fun read(): Int {
                val one = ByteArray(1)
                val n = try {
                    read(one, 0, 1)
                } catch (e: Exception) {
                    return -1
                }
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) {
                    finish()
                    return -1
                }
                if (!ensureOpen()) return -1
                val want = minOf(len.toLong(), remaining).toInt()
                val n = active?.read(b, off, want) ?: -1
                if (n <= 0) {
                    finish()
                    return -1
                }
                remaining -= n
                if (remaining == 0L) finish()   // release the stream early for reuse
                return n
            }

            override fun close() {
                finish()
            }
        }

        val r = newFixedLengthResponse(status, meta.mime, pipe, length)
        r.addHeader("Accept-Ranges", "bytes")
        if (range != null) r.addHeader("Content-Range", "bytes ${start}-${end}/${meta.size}")
        if (meta.disposition.isNotEmpty()) r.addHeader("Content-Disposition", meta.disposition)
        r.closeConnection(true)
        return r
    }
}

/**
 * Lazy singleton wrapper: starts the proxy on a free localhost port on first
 * use and rebuilds it if it ever dies.
 */
object GDriveProxy {
    @Volatile private var proxy: GDriveRangeProxy? = null
    @Volatile private var port: Int = 0

    /**
     * When true, localhost urls are unusable (the stream is fetched by another
     * device, e.g. while casting) and direct urls are emitted instead.
     */
    @Volatile var forceDirect: Boolean = false

    @Synchronized
    private fun ensureStarted(): Boolean {
        proxy?.takeIf { it.isAlive }?.let { return true }
        val freePort = try {
            ServerSocket(0).use { it.localPort }
        } catch (e: Exception) {
            return false
        }
        return try {
            proxy = GDriveRangeProxy(freePort).apply {
                start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
            }
            port = freePort
            true
        } catch (e: Exception) {
            proxy = null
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
            "http://127.0.0.1:$port/?url=" + URLEncoder.encode(directUrl, "UTF-8")
        } else {
            directUrl
        }
    }
}
