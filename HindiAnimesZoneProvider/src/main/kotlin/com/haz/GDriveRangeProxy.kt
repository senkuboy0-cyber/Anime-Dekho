package com.haz

import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder

/**
 * GDriveRangeProxy - a tiny local HTTP proxy that makes Range-less upstream
 * servers playable in ExoPlayer.
 *
 * WHY: the "Instant Download" buttons (GDFlix instant DL, GDShare instant)
 * resolve to a video-downloads.googleusercontent.com URL served by
 * "UploadServer", which IGNORES Range requests: every request returns
 * 200 + the whole body and no Content-Range / Accept-Ranges headers.
 * ExoPlayer needs 206 + Content-Range to open/seek the stream, so playback
 * fails on the raw URL.
 *
 * The proxy:
 *  1. Accepts  GET /?url=<encoded>
 *  2. Probes the upstream once, caches {size, mime, disposition} per URL (2 min TTL).
 *  3. Answers HEAD/GET with correct 206 + Content-Range + Accept-Ranges
 *     for any single-range request (start / middle / suffix).
 *  4. Streams the requested byte window by opening ONE upstream connection
 *     and discarding bytes until the requested offset (the upstream cannot
 *     skip server-side), so seeking works at any position.
 *  5. Handles client aborts silently (ExoPlayer closes connections when it
 *     seeks - that is normal and must not log as errors).
 *
 * Notes:
 *  - Upstream URLs from these providers are short-lived (~minutes). Resolve a
 *    fresh one, then immediately hand the proxy URL to the player. The proxy
 *    re-probes if the cached meta is older than META_TTL_MS.
 *  - Deliberately stays on HttpURLConnection so the file can be dropped into
 *    any extension without extra dependencies (besides NanoHTTPD itself).
 */
class GDriveRangeProxy(private val port: Int) : NanoHTTPD("127.0.0.1", port) {

    companion object {
        private const val UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
        private const val UPSTREAM_TIMEOUT_MS = 30_000
        private const val COPY_BUF = 64 * 1024
        private const val META_TTL_MS = 120_000L
    }

    private data class Meta(val size: Long, val mime: String, val disposition: String)

    private class CachedMeta(val meta: Meta, val at: Long)

    private val metaCache = HashMap<String, CachedMeta>()

    // ------------------------------------------------------------- helpers

    private fun parseRange(header: String?, total: Long): LongArray? {
        if (header == null) return null
        val h = header.trim().lowercase()
        if (!h.startsWith("bytes=")) return null
        val spec = h.removePrefix("bytes=").split(",")[0].trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash)
        val b = spec.substring(dash + 1)
        return try {
            val (start, end) = if (a.isEmpty()) {           // suffix: last N bytes
                val n = b.toLong()
                if (n <= 0) return null
                maxOf(0L, total - n) to total - 1
            } else {
                a.toLong() to (if (b.isEmpty()) total - 1 else b.toLong())
            }
            if (start < 0 || (total > 0 && start >= total)) return null
            longArrayOf(start, minOf(end, if (total > 0) total - 1 else end))
        } catch (e: NumberFormatException) {
            null
        }
    }

    /** GET upstream once, read {size, mime, disposition} from the headers. */
    private fun probe(url: String): Meta {
        val hit = metaCache[url]
        if (hit != null && System.currentTimeMillis() - hit.at < META_TTL_MS) return hit.meta
        val conn = openUpstream(url)
        var size = -1L
        try {
            size = conn.contentLengthLong.let { if (it <= 0) -1L else it }
            val cl = conn.getHeaderField("Content-Length")
            if (size < 0 && cl != null) size = cl.toLongOrNull() ?: -1L
            if (size <= 0) throw IllegalStateException("upstream reports no size")
            val meta = Meta(
                size,
                conn.contentType ?: "application/octet-stream",
                conn.getHeaderField("Content-Disposition") ?: ""
            )
            metaCache[url] = CachedMeta(meta, System.currentTimeMillis())
            return meta
        } finally {
            conn.disconnect()
        }
    }

    private fun openUpstream(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = UPSTREAM_TIMEOUT_MS.toInt()
        conn.readTimeout = UPSTREAM_TIMEOUT_MS.toInt()
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        return conn
    }

    private fun targetUrl(session: IHTTPSession): String? {
        val path = session.uri ?: return null
        if (path == "/" || path.isEmpty()) {
            return session.parameters["url"]?.firstOrNull()
        }
        return null
    }

    // ------------------------------------------------------------- serving

    override fun serve(session: IHTTPSession): Response {
        val url = try {
            targetUrl(session)
        } catch (e: Exception) {
            null
        } ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "missing ?url=")

        val meta = try {
            probe(url)
        } catch (e: Exception) {
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR, "text/plain",
                "upstream probe failed: ${e.message}"
            )
        }

        val rng = parseRange(session.headers["range"], meta.size)
        val (start, end) = if (rng == null) 0L to (meta.size - 1) else rng[0] to rng[1]
        val status = if (rng == null) Response.Status.OK else Response.Status.PARTIAL_CONTENT
        val length = end - start + 1

        val method = session.method
        if (method == Method.HEAD) {
            val r = newFixedLengthResponse(status, meta.mime, null as InputStream?, 0)
            r.addHeader("Content-Length", length.toString())
            if (rng != null) r.addHeader("Content-Range", "bytes $start-$end/${meta.size}")
            r.addHeader("Accept-Ranges", "bytes")
            if (meta.disposition.isNotEmpty()) r.addHeader("Content-Disposition", meta.disposition)
            return r
        }
        if (method != Method.GET) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "GET/HEAD only")
        }

        // Stream: one upstream fetch; skip bytes until 'start', copy until 'end'.
        val conn: HttpURLConnection
        try {
            conn = openUpstream(url)
            conn.inputStream
        } catch (e: Exception) {
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR, "text/plain",
                "upstream open failed: ${e.message}"
            )
        }

        val pipe: InputStream = object : InputStream() {
            private val upstream = conn.inputStream
            private val buf = ByteArray(COPY_BUF)
            private var pos = 0L
            private var remaining = length

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                var n = upstream.read(buf, 0, minOf(buf.size, remaining.toInt().coerceAtLeast(1)))
                if (n <= 0) return -1
                if (pos < start) {                       // inside the skip region
                    val takeFrom = (start - pos).toInt()
                    if (takeFrom >= n) {
                        pos += n
                        return read(b, off, len)         // whole chunk skipped
                    }
                    // partial skip then copy the rest
                    val rest = n - takeFrom
                    val out = minOf(rest.toLong(), remaining.toLong()).toInt().coerceAtMost(len)
                    System.arraycopy(buf, takeFrom, b, off, out)
                    pos += takeFrom + out
                    remaining -= out
                    return out
                }
                val out = minOf(n.toLong(), remaining.toLong()).toInt().coerceAtMost(len)
                System.arraycopy(buf, 0, b, off, out)
                pos += out
                remaining -= out
                return out
            }

            override fun close() {
                try { upstream.close() } catch (e: Exception) { /* client seeked away */ }
                conn.disconnect()
            }
        }

        val r = newChunkedResponse(status, meta.mime, pipe)
        r.addHeader("Accept-Ranges", "bytes")
        if (rng != null) r.addHeader("Content-Range", "bytes $start-$end/${meta.size}")
        r.addHeader("Content-Length", length.toString())
        if (meta.disposition.isNotEmpty()) r.addHeader("Content-Disposition", meta.disposition)
        return r
    }
}

/** Lazy singleton wrapper: starts the proxy on a free localhost port on first use. */
object GDriveProxy {
    @Volatile private var proxy: GDriveRangeProxy? = null
    @Volatile private var port: Int = 0

    @Synchronized
    private fun ensureStarted() {
        if (proxy?.isAlive == true) return
        port = findFreePort()
        proxy = GDriveRangeProxy(port).apply {
            // SOCKET_READ_TIMEOUT, daemon threads - dies with the process
            start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        }
    }

    private fun findFreePort(): Int = try {
        ServerSocket(0).use { it.localPort }
    } catch (e: Exception) {
        18080
    }

    /** Wrap a range-less direct URL into a seekable local proxy URL. */
    fun playable(directUrl: String): String {
        runCatching { ensureStarted() }
        return "http://127.0.0.1:$port/?url=" + URLEncoder.encode(directUrl, "UTF-8")
    }
}
