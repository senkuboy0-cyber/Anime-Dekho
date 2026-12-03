package com.haz

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

// ─────────────────────────────────────────────────────────────
// Shared helpers
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
fun getBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/** numeric quality (480 / 720 / 1080 / 2160) from a file name, or Qualities.Unknown */
fun getIndexQuality(str: String?): Int {
    if (str.isNullOrBlank()) return Qualities.Unknown.value
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return when {
        str.lowercase().contains("4k") -> 2160
        str.lowercase().contains("2k") -> 1440
        else -> Qualities.Unknown.value
    }
}

/**
 * Quality read from the hindianimeszone download page URL that led here.
 * download1.php?code=X&q=720p+x265 -> 720
 */
fun qualityFromReferer(referer: String?): Int {
    if (referer.isNullOrBlank()) return Qualities.Unknown.value
    Regex("""[?&]q=(\d{3,4})[pP]""").find(referer)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return getIndexQuality(referer)
}

/**
 * Follows a redirect chain (max 7 hops) to the final url using HEAD requests
 * (HEAD never downloads a body, which matters when the target is a video file).
 */
suspend fun resolveFinalUrl(startUrl: String, referer: String? = null): String? {
    var currentUrl = startUrl
    repeat(7) {
        val res = runCatching {
            app.head(currentUrl, allowRedirects = false, timeout = 10_000L, referer = referer)
        }.getOrNull() ?: return null

        val location = res.headers["Location"] ?: res.headers["location"]
        if (location.isNullOrEmpty()) return currentUrl
        currentUrl = if (location.startsWith("http")) location else getBaseUrl(currentUrl) + location
    }
    return currentUrl
}

// ─────────────────────────────────────────────────────────────
// GDFlix  (new10.gdflix.io, gdflix.vip, gdflix.net, ...)
// Buttons: DIRECT SERVER [MGT], FAST CLOUD / ZIPDISK (+ .zip trim),
// CLOUD DOWNLOAD (R2), PixelDrain, GoFile [Multiup -> goflix.sbs],
// Instant DL (busycdn.instadl.rest -> fastdl-one.pages.dev -> googleusercontent,
//            served by UploadServer which ignores Range -> played through
//            the local GDriveRangeProxy so ExoPlayer can seek).
// Link name format: "Gdflix [source]"
// ─────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "https://*.gdflix.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(url).document
            val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
                .substringAfter("Name :").trim()
            val fromFile = getIndexQuality(fileName)
            val quality = if (fromFile != Qualities.Unknown.value) fromFile else qualityFromReferer(referer)

            val base = getBaseUrl(url)

            // skip exact duplicates (the same anchor can match two selectors below)
            val emitted = mutableSetOf<String>()

            suspend fun emit(link: String, server: String) {
                if (!emitted.add("$server|$link")) return
                callback.invoke(
                    newExtractorLink(name, "Gdflix [$server]", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                        this.headers = mapOf("Referer" to base)
                    }
                )
            }

            for (anchor in doc.select("a[href]")) {
                val text = anchor.text().trim()
                val link = anchor.attr("href").trim()
                if (link.isBlank()) continue
                val abs = if (link.startsWith("http")) link else "$base$link"

                when {
                    // Instant DL: 302 chain ends at fastdl-one.pages.dev/?url=<googleusercontent>
                    text.contains("Instant DL", ignoreCase = true) -> {
                        resolveGdflixInstant(abs)?.let { guc ->
                            emit(GDriveProxy.playable(guc), "instant")
                        }
                    }

                    // login gated mirror, nothing to stream
                    text.contains("Login To DL", ignoreCase = true) -> {}

                    // direct file link (the file name with extension is part of the path)
                    text.contains("DIRECT SERVER", ignoreCase = true) -> emit(abs, "mgt")

                    // signed R2 link (answers HEAD 200 with Accept-Ranges)
                    text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                        emit(resolveFinalUrl(abs) ?: abs, "r2")
                    }

                    // FAST CLOUD / ZIPDISK landing page -> the real link ends in ".zip"
                    // (optionally followed by "?bytes=<size>"); stripping ".zip" yields the stream
                    text.contains("FAST CLOUD", ignoreCase = true) ||
                        text.contains("ZIPDISK", ignoreCase = true) ||
                        abs.contains("/cflare/", ignoreCase = true) -> {
                        runCatching {
                            val page = app.get(abs).document
                            for (a in page.select("a.btn-success, div.card-body a")) {
                                val dlink = a.attr("href").trim()
                                    .replace(Regex("""\.zip(?=\?|$)""", RegexOption.IGNORE_CASE), "")
                                if (dlink.startsWith("http")) emit(dlink.replace(" ", "%20"), "fast cloud")
                            }
                        }
                    }

                    // pixeldrain.com / pixeldrain.dev /u/<id> -> the download API lives on the same host
                    link.contains("pixeldra", ignoreCase = true) -> {
                        val pid = link.trimEnd('/').substringAfterLast('/')
                        val host = getBaseUrl(link)
                        if (pid.isNotBlank() && host.startsWith("http")) {
                            emit("$host/api/file/$pid?download", "pixeldrain")
                        }
                    }

                    // GoFile mirrors (goflix.sbs/en/mirror/... or gofile.io/d/...) -> registered extractors
                    text.contains("GoFile", ignoreCase = true) || link.contains("gofile", ignoreCase = true) -> {
                        runCatching { loadExtractor(abs, url, subtitleCallback, callback) }
                    }
                }
            }

            // legacy CF backup routes (only exist when the server keeps the file there)
            runCatching {
                val wfileUrl = url.replace("/file/", "/wfile/")
                for (t in listOf("1", "2")) {
                    val wdoc = app.get("$wfileUrl?type=$t").document
                    for (a in wdoc.select("a.btn-success")) {
                        val h = a.attr("href").trim()
                        if (h.isNotBlank()) emit(resolveFinalUrl(h) ?: h, "cf backup")
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

class Gdflix : GdflixBase()

class GdflixApex : GdflixBase() {
    override var mainUrl = "https://gdflix.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class GdflixHandle : GdflixBase() {
    override var mainUrl = "gdflix.*"
}

/**
 * busycdn.instadl.rest/<hash>  --302-->  fastdl-one.pages.dev/?url=<googleusercontent>
 * The ?url= parameter of the 302 target is the direct (Range-less) video URL.
 */
private suspend fun resolveGdflixInstant(busyUrl: String): String? {
    // 1) read the Location header without following it
    runCatching {
        val res = app.head(busyUrl, allowRedirects = false, timeout = 15_000L)
        val loc = res.headers["Location"] ?: res.headers["location"]
        if (!loc.isNullOrBlank()) {
            Regex("""[?&]url=([^&]+)""").find(loc)?.groupValues?.get(1)?.let { raw ->
                val decoded = URLDecoder.decode(raw, "UTF-8")
                if (decoded.startsWith("http") && decoded.contains("googleusercontent")) return decoded
            }
        }
    }
    // 2) fallback: resolve the whole chain and read the ?url= param from the final url
    return runCatching {
        val finalUrl = resolveFinalUrl(busyUrl) ?: return null
        Regex("""[?&]url=([^&]+)""").find(finalUrl)?.groupValues?.get(1)?.let { raw ->
            val decoded = URLDecoder.decode(raw, "UTF-8")
            if (decoded.startsWith("http")) decoded else null
        }
    }.getOrNull()
}

// ─────────────────────────────────────────────────────────────
// Filepress  (filebee.live 301-hops to the current deployment,
// e.g. new4.filepress.lat / rt.filepress.lat)
//
// "Watch Online in High Quality" player flow (route now lives under /api):
//   GET /api/file/video/<id>/        -> {status, data:{thirdPartyDetails:[...], name}}
//   GET /api/file/video/<index>/<id> -> {status, data:{url}}     (per-source stream)
//   GET /api/file/video/fastCDN/<id> -> {status, data:{fileCode}} -> https://bhdrive.xyz/<code>
//
// Download buttons - the API gates every method; status:false or a missing
// answer means unavailable and NOTHING is emitted (no url is ever guessed).
//   POST /api/file/downlaod/  {id, method} -> 24-hex job id | progress | share link
//   POST /api/file/downlaod2/ {id}         -> direct link once the copy job finished
//   dotFlixDownlaod -> dotflix.shop/share/<code> (one-shot share link, resolve IMMEDIATELY,
//                      Turnstile verification in a WebView, then POST /api/extract-download)
//   telegramDownload -> tgfiles.space?start=<token> (Cloudflare, WebView captures the media)
// Link name format: "Filepress [Online]" / "Filepress"
// ─────────────────────────────────────────────────────────────

open class FilepressBase : ExtractorApi() {
    override var name = "Filepress"
    override var mainUrl = "https://*.filepress.*"
    override val requiresReferer = false

    companion object {
        // the platform's own SPA refuses anything that is not a 24 char id
        private val FILE_ID_REGEX = Regex("""([0-9a-fA-F]{24})""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            // 0) filebee-style 301 hop to the current deployment
            val deployed = resolveFinalUrl(url, referer = referer) ?: url
            val fileId = FILE_ID_REGEX.find(deployed)?.groupValues?.get(1)
                ?: FILE_ID_REGEX.find(url)?.groupValues?.get(1) ?: return
            val base = getBaseUrl(deployed)
            val apiHeaders = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to base,
                "Referer" to "$base/file/$fileId"
            )

            // file name for the quality tag (public file-details API)
            var fileName: String? = null
            runCatching {
                val details = app.get("$base/api/file/get/$fileId", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                val data = details?.get("data") as? Map<*, *>
                fileName = ((data?.get("name") ?: data?.get("fileName")) as? String)
                    ?.takeIf { it.isNotBlank() }
            }
            val quality = if (getIndexQuality(fileName) != Qualities.Unknown.value) {
                getIndexQuality(fileName)
            } else qualityFromReferer(referer)

            // 1) "Watch Online in High Quality" - strictly server-gated
            //    (FIX: the route moved from /file/video/ to /api/file/video/)
            runCatching {
                val details = app.get("$base/api/file/video/$fileId/", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                if (details?.get("status") == true) {
                    val data = details["data"] as? Map<*, *>
                    val name = (data?.get("name") as? String)?.takeIf { it.isNotBlank() } ?: fileName
                    val sources = data?.get("thirdPartyDetails") as? List<*> ?: emptyList<Any>()
                    val emitted = mutableSetOf<String>()
                    for (i in 0 until minOf(3, sources.size)) {
                        val source = sources[i] as? Map<*, *> ?: continue
                        val link = resolveWatchSource(base, fileId, i, source, apiHeaders) ?: continue
                        if (emitted.add(link)) {
                            callback.invoke(
                                newExtractorLink(name ?: "Filepress", "Filepress [Online]", link, ExtractorLinkType.VIDEO) {
                                    this.quality = getIndexQuality(name ?: link).takeIf { it != Qualities.Unknown.value }
                                        ?: quality
                                }
                            )
                        }
                    }
                }
            }

            // 2) "Fast Download" (gpixelFastDownload) - two-stage, strictly server-gated
            runCatching {
                var jobId: String? = null

                // stage 1: wait until the server accepts the job and hands out its id
                for (attempt in 0 until 5) {
                    val init = app.post(
                        "$base/api/file/downlaod/",
                        headers = apiHeaders,
                        json = mapOf("id" to fileId, "method" to "gpixelFastDownload", "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()

                    val data = init?.takeIf { it["status"] == true }?.get("data")
                    if (data is String) {
                        if (data.startsWith("http")) {
                            emitDownload(data, quality, callback)
                            return
                        }
                        if (data.matches(Regex("^[0-9a-f]{24}$"))) {
                            jobId = data
                            break
                        }
                        // unexpected string -> do not spin on it
                        break
                    }
                    // progress object -> the job is running, ask again shortly
                    delay(4000)
                }

                val job = jobId ?: return

                // stage 2: poll the job to completion (~40s budget)
                for (attempt in 0 until 8) {
                    val result = app.post(
                        "$base/api/file/downlaod2/",
                        headers = apiHeaders,
                        json = mapOf("id" to job, "method" to "gpixelFastDownload", "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()

                    val link = result?.takeIf { it["status"] == true }
                        ?.let { it["data"] as? String }
                        ?.takeIf { it.startsWith("http") }

                    if (link != null) {
                        emitDownload(link, quality, callback)
                        return
                    }
                    delay(5000)
                }
            }

            // 3) remaining download methods - the server answers "Method Not Found" /
            //    status:false when the file does not have them
            val methodsToTry = listOf("dotFlixDownlaod", "telegramDownload")
            for (method in methodsToTry) {
                val response = runCatching {
                    app.post(
                        "$base/api/file/downlaod/",
                        headers = apiHeaders,
                        json = mapOf("id" to fileId, "method" to method, "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()
                }.getOrNull() ?: continue

                if (response["status"] != true) continue
                val link = (response["data"] as? String)?.takeIf { it.startsWith("http") } ?: continue

                when {
                    // dotFlixDownlaod -> https://<host>.dotflix.<tld>/share/<code> (one-shot link)
                    link.contains("dotflix", true) -> {
                        val resolved = resolveDotflix(link, base)
                        if (resolved != null) {
                            emitDownload(resolved, quality, callback)
                            return
                        }
                    }
                    // telegramDownload -> https://tgfiles.space?start=<token> (cloudflare protected)
                    link.contains("tgfiles", true) -> {
                        val resolved = resolveTgfiles(link, base)
                        if (resolved != null) {
                            emitDownload(resolved, quality, callback)
                            return
                        }
                    }
                    // any other method that hands out a direct link
                    else -> {
                        emitDownload(link, quality, callback)
                        return
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private suspend fun emitDownload(
        link: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                this.quality = quality
            }
        )
    }

    /**
     * One watch source. FASTCDN / RCLOUD entries with a file code stream through the
     * telegram-backed CDN; every other type goes through the per-index stream API.
     * Returns null whenever the server does not hand out a real url.
     */
    private suspend fun resolveWatchSource(
        base: String,
        fileId: String,
        index: Int,
        source: Map<*, *>,
        apiHeaders: Map<String, String>
    ): String? {
        val type = source["type"] as? String
        val filecode = (source["filecode"] ?: source["fileCode"]) as? String

        if ((type == "FASTCDN" || type == "RCLOUD") && !filecode.isNullOrBlank() && filecode.length > 5) {
            if (filecode.startsWith("http")) return filecode
        }

        // per-index stream endpoint (server-gated)
        runCatching {
            val res = app.get("$base/api/file/video/$index/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            if (res?.get("status") == true) {
                val link = (res["data"] as? Map<*, *>)?.get("url") as? String
                if (link != null && link.startsWith("http")) return link
            }
        }

        // fastCDN fallback (telegram-backed stream)
        runCatching {
            val res = app.get("$base/api/file/video/fastCDN/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            val code = (res?.get("data") as? Map<*, *>)?.get("fileCode") as? String
            if (!code.isNullOrBlank() && code.length > 5) return "https://bhdrive.xyz/$code"
        }

        return null
    }

    /**
     * dotFlixDownlaod returns https://<host>/share/<code>.
     * The share page needs a Cloudflare Turnstile verification before
     * POST /api/extract-download returns the real downloadUrl, so the verification
     * page is run in a WebView and its session cookie is reused for the API call.
     * Share links are ONE-SHOT: the share page is read once and resolved immediately.
     */
    private suspend fun resolveDotflix(shareUrl: String, apiBase: String): String? {
        return try {
            val sharingCode = shareUrl.trimEnd('/').substringAfterLast('/')

            val shareHtml = app.get(shareUrl, interceptor = CloudflareKiller()).text
            val verifyUrl = Regex("""https://[a-z0-9.-]*dotflix\.[a-z.]+/share/[A-Za-z0-9]{4,16}\b""")
                .findAll(shareHtml).map { it.value }.firstOrNull { it != shareUrl } ?: return null

            WebViewResolver(
                interceptUrl = Regex(".^"), // never match: closing happens via the request callback below
                additionalUrls = listOf(Regex("api/extract-download")),
                useOkhttp = false, // keep the challenge in the real WebView network stack
                timeout = 30_000L
            ).resolveUsingWebView(verifyUrl, referer = shareUrl) { request ->
                request.url.toString().contains("api/extract-download")
            }

            val verifyHost = URI(verifyUrl).host
            var cookie: String? = null
            var attempts = 0
            while (cookie.isNullOrBlank() && attempts < 12) {
                delay(500)
                cookie = runCatching {
                    android.webkit.CookieManager.getInstance().getCookie("https://$verifyHost/")
                }.getOrNull()
                attempts++
            }

            val headers = mutableMapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://$verifyHost",
                "Referer" to shareUrl
            )
            cookie?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
            WebViewResolver.webViewUserAgent?.let { headers["User-Agent"] = it }

            val result = app.post(
                "https://$verifyHost/api/extract-download",
                headers = headers,
                json = mapOf("sharingCode" to sharingCode)
            ).parsedSafe<Map<String, Any?>>()

            if (result?.get("success") == true) {
                (result["downloadUrl"] as? String)?.takeIf { it.startsWith("http") }
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * telegramDownload returns https://tgfiles.space?start=<token> which is cloudflare
     * protected. Best effort: let the WebView pass cloudflare and capture the first
     * video stream request. Returns null when no media request is seen (nothing emitted).
     */
    private suspend fun resolveTgfiles(tgUrl: String, apiBase: String): String? {
        return try {
            val pattern = Regex("""\.(mkv|mp4|avi|webm|ts|m3u8)(\?|$)""")
            val (fixed, extras) = WebViewResolver(
                interceptUrl = pattern,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(tgUrl, referer = "$apiBase/")
            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }
}

class Filepress : FilepressBase()

class FilepressApex : FilepressBase() {
    override var mainUrl = "https://filepress.*"
}

// filebee.live and friends 301-hop to the current filepress deployment
class Filebee : FilepressBase() {
    override var mainUrl = "https://*.filebee.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class FilepressHandle : FilepressBase() {
    override var mainUrl = "filepress.*"
}

// ─────────────────────────────────────────────────────────────
// GDShare  (gdshare.top/download/<hash> -> generate-links fragment on gcloud.cyou)
//
//   GET /download/<hash>/                     -> page, "Generate Download Links" button
//        hx-get="/download/<token>/generate-links/"  (fragment endpoint)
//   GET /download/<token>/generate-links/     -> fragment (301 -> gcloud.cyou) containing:
//        a.btn-instant-download  -> /instant/<sig>/  -> ?ajax=1 -> {download_url: googleusercontent}
//        a.btn-instant-stream    -> /player/<sig>/   -> jwplayer sources (blogger/googlevideo mp4)
//        .dl-vault-btn           -> POST /download/resolve/ {t, s, ts, cf_token, key}
//                                   (s = sha256(sha256(t:ts:dl_gate):t[0:16]:ts), Turnstile gated)
//        #filepress-download-btn -> POST /download/<token>/filepress/ (often disabled server-side)
//
// Instant Download URLs are served by the same Range-less UploadServer family as
// GDFlix instant links -> played through the local GDriveRangeProxy.
// Stream (blogger) URLs answer 206 directly -> emitted as-is.
// Link name format: "GDShare [Instant]" / "GDShare [Stream 720p]" / "GDShare [gofile]"
// ─────────────────────────────────────────────────────────────

open class GDShareBase : ExtractorApi() {
    override var name = "GDShare"
    override var mainUrl = "https://*.gdshare.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val pageHost = getBaseUrl(url)
            val quality = qualityFromReferer(referer)

            val doc = app.get(url, headers = mapOf("Referer" to (referer ?: ""))).document
            val html = doc.html()

            // generate-links endpoint from the htmx button, fallback to DOWNLOAD_CONFIG
            val genPath = Regex("""hx-get="([^"]*generate-links[^"]*)"""")
                .find(html)?.groupValues?.getOrNull(1)
                ?: Regex("""gcloudCreateUrl["']?\s*:\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
                    ?.replace(Regex("/gcloud/?$"), "/generate-links/")
                ?: return
            val genUrl = if (genPath.startsWith("http")) genPath else "$pageHost${genPath.ensureLeadingSlash()}"

            // the fragment request 301s to gcloud.cyou; app.get follows automatically
            val fragment = app.get(
                genUrl,
                headers = mapOf(
                    "HX-Request" to "true",
                    "Referer" to url
                )
            ).text
            val fdoc = Jsoup.parse(fragment)

            val emitted = mutableSetOf<String>()
            suspend fun emit(link: String, label: String, q: Int = quality) {
                if (!emitted.add("$label|$link")) return
                callback.invoke(
                    newExtractorLink(name, "GDShare [$label]", link, ExtractorLinkType.VIDEO) {
                        this.quality = q
                    }
                )
            }

            // 1) Instant Download -> googleusercontent (Range-less) -> local proxy
            runCatching {
                val instantHref = fdoc.selectFirst("a.btn-instant-download")?.attr("href")
                if (!instantHref.isNullOrBlank()) {
                    val instantUrl = if (instantHref.startsWith("http")) instantHref else "$pageHost${instantHref.ensureLeadingSlash()}"
                    resolveGdshareInstant(instantUrl)?.let { guc ->
                        emit(GDriveProxy.playable(guc), "Instant")
                    }
                }
            }

            // 2) Stream Online -> jwplayer sources (blogger -> googlevideo, 206 direct)
            runCatching {
                val playerHref = fdoc.selectFirst("a.btn-instant-stream")?.attr("href")
                if (!playerHref.isNullOrBlank()) {
                    val playerUrl = if (playerHref.startsWith("http")) playerHref else "$pageHost${playerHref.ensureLeadingSlash()}"
                    val phtml = app.get(playerUrl, headers = mapOf("Referer" to url)).text
                    for (m in Regex(
                        """\{\s*"label"\s*:\s*"([^"]+)"[^}]*"file"\s*:\s*"([^"]+)""""
                    ).findAll(phtml)) {
                        val label = m.groupValues[1]
                        val file = m.groupValues[2]
                            .replace("\\/", "/")
                            .replace("\\u0026", "&")
                        if (file.startsWith("http")) {
                            emit(file, "Stream $label", getIndexQuality(label))
                        }
                    }
                }
            }

            // 3) Vault mirrors (gofile / mega / viking / buzzheavier) - best effort:
            //    double-SHA256 signature is portable, but the endpoint wants a Turnstile
            //    token behind Cloudflare WAF. Try without it; skip on failure.
            runCatching {
                val csrf = Regex("""var\s+CSRF\s*=\s*['"]([^'"]+)['"]""").find(fragment)?.groupValues?.get(1)
                if (csrf != null) {
                    val keys = listOf("viking", "buzzheavier", "gofile")
                    for (btn in fdoc.select(".dl-vault-btn")) {
                        val key = btn.attr("data-key").trim()
                        val vault = btn.attr("data-vault").trim()
                        if (key !in keys || vault.isBlank()) continue
                        resolveVault(genUrl, key, vault, csrf)?.let { link ->
                            if (link.startsWith("http") && !link.contains("mega.nz")) emit(link, key)
                        }
                    }
                }
            }

            // 4) FilePress mirror - create URL from the page's DOWNLOAD_CONFIG (often 405/502)
            runCatching {
                val fpPath = Regex("""filepressCreateUrl["']?\s*:\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
                if (!fpPath.isNullOrBlank()) {
                    val fpUrl = if (fpPath.startsWith("http")) fpPath else "$pageHost${fpPath.ensureLeadingSlash()}"
                    val res = app.post(
                        fpUrl,
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "X-Requested-With" to "XMLHttpRequest",
                            "Referer" to url
                        ),
                        json = mapOf<String, String>()
                    ).text
                    // the response is either a direct link or a filepress/file page link
                    val link = Regex("""https://[^\s"'<>]+""").find(res)?.value
                    if (link != null && link.contains("filepress")) {
                        loadExtractor(link, url, subtitleCallback, callback)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * POST /download/resolve/ with the browser signature.
     * sig = sha256( sha256(t:ts:dl_gate) : t[0:16] : ts )
     */
    private suspend fun resolveVault(
        genUrl: String,
        key: String,
        vault: String,
        csrf: String
    ): String? {
        return runCatching {
            val ts = System.currentTimeMillis() / 1000
            val hex1 = sha256Hex("$vault:$ts:dl_gate")
            val sig = sha256Hex("$hex1:${vault.take(16)}:$ts")

            val resolveHost = getBaseUrl(genUrl)
            val res = app.post(
                "$resolveHost/download/resolve/",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "X-CSRFToken" to csrf,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Referer" to genUrl
                ),
                json = mapOf(
                    "t" to vault,
                    "s" to sig,
                    "ts" to ts,
                    "cf_token" to "",
                    "key" to key
                )
            ).parsedSafe<Map<String, Any?>>()

            if (res?.get("ok") == true) {
                val urls = res["urls"] as? Map<*, *>
                urls?.get(key) as? String
            } else null
        }.getOrNull()
    }

    /** /instant/<sig>/ (301 to gcloud.cyou) -> ?ajax=1 -> {success, download_url} */
    private suspend fun resolveGdshareInstant(instantUrl: String): String? {
        return runCatching {
            val final = resolveFinalUrl(instantUrl) ?: return@runCatching null
            val res = app.get(
                "$final?ajax=1",
                headers = mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "Referer" to instantUrl
                )
            ).parsedSafe<InstantResponse>()
            res?.download_url?.takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    data class InstantResponse(
        val success: Boolean? = null,
        val download_url: String? = null
    )
}

class GDShare : GDShareBase()

class GDShareApex : GDShareBase() {
    override var mainUrl = "https://gdshare.*"
}

class GDShareHandle : GDShareBase() {
    override var mainUrl = "gdshare.*"
}

private fun String.ensureLeadingSlash(): String =
    if (startsWith("/")) this else "/$this"

private fun sha256Hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

// ─────────────────────────────────────────────────────────────
// PixelDrain  (pixeldrain.com / pixeldrain.dev /u/<id>)
// /u/<id> is an HTML page; the direct (Range-capable, 206) stream is
// /api/file/<id>?download on the SAME host.
// ─────────────────────────────────────────────────────────────

open class PixelDrainBase : ExtractorApi() {
    override var name = "PixelDrain"
    override var mainUrl = "https://*.pixeldrain.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val id = url.trimEnd('/').substringAfterLast('/')
            if (id.isBlank()) return
            val host = getBaseUrl(url)
            val link = "$host/api/file/$id?download"
            callback.invoke(
                newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                    this.quality = qualityFromReferer(referer)
                }
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

class PixelDrain : PixelDrainBase()

class PixelDrainApex : PixelDrainBase() {
    override var mainUrl = "https://pixeldrain.*"
}

class PixelDrainHandle : PixelDrainBase() {
    override var mainUrl = "pixeldrain.*"
}
