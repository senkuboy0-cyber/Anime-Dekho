package com.animixplay

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Minimal self contained base64 decoder (standard and url safe alphabets,
// with or without padding). java.util.Base64 only exists from Android 8 on
// and android.util.Base64 does not exist on the JVM, so this keeps the
// plugin working on every device and in every environment.
internal fun decodeBase64(input: String): ByteArray {
    val table = HashMap<Char, Int>(64)
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    for ((index, c) in alphabet.withIndex()) table[c] = index
    var buffer = 0
    var bits = 0
    val out = ArrayList<Byte>(input.length)
    for (c in input) {
        if (c == '=' || c.isWhitespace()) continue
        val mapped = when (c) {
            '-' -> '+'
            '_' -> '/'
            else -> c
        }
        val value = table[mapped] ?: throw IllegalArgumentException("invalid base64 character: $c")
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.add(((buffer shr bits) and 0xFF).toByte())
        }
    }
    return out.toByteArray()
}

// "/sub" or "/dub" at the end of an embed path.
private fun audioOf(embedUrl: String): String {
    val end = embedUrl.substringBefore("?").trimEnd('/').lowercase()
    return if (end.endsWith("/dub")) "Dub" else "Sub"
}

// "/sub" or "/dub" raw path segment (lowercase), used as a json key.
private fun audioKeyOf(embedUrl: String): String {
    val end = embedUrl.substringBefore("?").trimEnd('/').lowercase()
    return if (end.endsWith("/dub")) "dub" else "sub"
}

private fun browserHeaders(referer: String?): Map<String, String> =
    mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to (referer ?: "https://www.google.com/")
    )

private fun ajaxHeaders(referer: String): Map<String, String> =
    mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to referer,
        "X-Requested-With" to "XMLHttpRequest",
        "Accept" to "application/json, text/plain, */*"
    )

private fun qualityFromLabel(label: String?): Int =
    Regex("""(\d{3,4})""").find(label.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        ?: Qualities.Unknown.value

// ---------------------------------------------------------------------------
// MegaVid  (site server "MEGA")
// ---------------------------------------------------------------------------
// Embed:  megavid.buzz/mal/{malId}/{episode}/{sub|dub}
// The embed page carries a json payload with a relative "sourceUrl".
// That endpoint answers:
//   { status, source (hls master / mp4), tracks[] (subtitles), type }
class MegaVid : ExtractorApi() {
    override var name = "MegaVid"
    override var mainUrl = "https://megavid.buzz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = getUrl(url, referer, subtitleCallback, callback, null)

    // The provider passes the on-site server name, so the link is shown with
    // the name the site uses instead of a hard-coded one.
    suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        display: String?
    ) {
        val audio = audioOf(url)
        val linkName = display ?: "$name [$audio]"

        val html = app.get(url, headers = browserHeaders(referer ?: mainUrl)).text
        val packed = Regex("""id="player-payload">\s*(\{.*?})\s*</script>""")
            .find(html)?.groupValues?.get(1) ?: return
        val payload = runCatching { JSONObject(packed) }.getOrNull() ?: return
        val sourcePath = payload.optString("sourceUrl").ifBlank { null } ?: return
        val sourceUrl = if (sourcePath.startsWith("http")) sourcePath else "$mainUrl$sourcePath"

        val json = runCatching {
            JSONObject(app.get(sourceUrl, headers = ajaxHeaders(url)).text)
        }.getOrNull() ?: return

        val src = json.optString("source").ifBlank { null } ?: return
        val isMp4 = json.optString("type").equals("mp4", true)

        callback.invoke(
            newExtractorLink(name, linkName, url = src, type = if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P1080.value
                this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")
            }
        )

        val tracks = json.optJSONArray("tracks") ?: return
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            val kind = track.optString("kind")
            if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) continue
            val file = track.optString("file").ifBlank { null } ?: continue
            if (file.endsWith(".jpg", true)) continue
            val label = track.optString("label").ifBlank { "Unknown" }
            subtitleCallback.invoke(newSubtitleFile("$label ($name $audio)", file))
        }
    }
}

// ---------------------------------------------------------------------------
// Hoshi  (site servers "HOSHI")
// ---------------------------------------------------------------------------
// Embed:  play.anihoshi.tv/embed/hv/{id}/{episode}/{sub|dub}
// Drop the audio suffix and request source.json. Reply:
//   { ok, audios: { sub|dub: { providers: [ {type: r2|blogger|drive,
//        qualities, parts: [ {url, q: {"720p": url, ...}} ] } ],
//        subtitles: [ {label, url} ] } } }
// r2 / drive parts are direct mp4 files, blogger parts carry per-quality urls.
class Hoshi : ExtractorApi() {
    override var name = "Hoshi"
    override var mainUrl = "https://play.anihoshi.tv"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = getUrl(url, referer, subtitleCallback, callback, null)

    suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        display: String?
    ) {
        val audioKey = audioKeyOf(url)
        val audio = if (audioKey == "dub") "Dub" else "Sub"
        val linkName = display ?: "$name [$audio]"

        val base = url.substringBefore("?").trimEnd('/').removeSuffix("/$audioKey")
        val root = runCatching {
            JSONObject(app.get("$base/source.json", headers = ajaxHeaders(url)).text)
        }.getOrNull() ?: return

        val audios = root.optJSONObject("audios") ?: return
        val audioObj = audios.optJSONObject(audioKey)
            ?: audios.keys().asSequence().firstOrNull()?.let { audios.optJSONObject(it) }
            ?: return

        val providers = audioObj.optJSONArray("providers") ?: return
        for (i in 0 until providers.length()) {
            val provider = providers.optJSONObject(i) ?: continue
            val part = provider.optJSONArray("parts")?.optJSONObject(0) ?: continue
            val mediaHeaders = mapOf("User-Agent" to USER_AGENT)

            suspend fun emit(linkUrl: String, quality: Int) {
                callback.invoke(
                    newExtractorLink(name, linkName, url = linkUrl, type = ExtractorLinkType.VIDEO) {
                        this.referer = mainUrl
                        this.quality = quality
                        this.headers = mediaHeaders
                    }
                )
            }

            val qualities = part.optJSONObject("q")
            if (qualities != null && qualities.length() > 0) {
                for (key in qualities.keys()) {
                    val linkUrl = qualities.optString(key).ifBlank { null } ?: continue
                    emit(linkUrl, qualityFromLabel(key))
                }
            } else {
                val linkUrl = part.optString("url").ifBlank { null } ?: continue
                emit(linkUrl, qualityFromLabel(provider.optJSONArray("qualities")?.optString(0)))
            }
        }

        val subtitles = audioObj.optJSONArray("subtitles") ?: return
        for (i in 0 until subtitles.length()) {
            val sub = subtitles.optJSONObject(i) ?: continue
            val file = sub.optString("url").ifBlank { null } ?: continue
            val label = sub.optString("label").ifBlank { "Unknown" }
            subtitleCallback.invoke(newSubtitleFile("$label ($name $audio)", file))
        }
    }
}

// ---------------------------------------------------------------------------
// Fast-Player  (site server "FAST-PLAYER")
// ---------------------------------------------------------------------------
// The site wraps this server in a local player page:
//   animixplay.ba/wp-content/themes/animestream-child/player/?source=blogger&url=...
// The page is rendered server side and embeds jwplayer sources with direct
// video files (and optional quality labels) plus a fileUrl fallback.
class FastPlayer : ExtractorApi() {
    override var name = "Fast-Player"
    override var mainUrl = "https://animixplay.ba"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = getUrl(url, referer, subtitleCallback, callback, null)

    suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        display: String?
    ) {
        val linkName = display ?: name
        val html = app.get(url, headers = browserHeaders(referer ?: "$mainUrl/")).text

        val sources = Regex("""var\s+sources\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
            ?.let { runCatching { JSONArray(it) }.getOrNull() }

        val mediaHeaders = mapOf("User-Agent" to USER_AGENT)

        suspend fun emit(linkUrl: String, quality: Int) {
            callback.invoke(
                newExtractorLink(name, linkName, url = linkUrl, type = ExtractorLinkType.VIDEO) {
                    this.referer = ""
                    this.quality = quality
                    this.headers = mediaHeaders
                }
            )
        }

        if (sources != null && sources.length() > 0) {
            for (i in 0 until sources.length()) {
                val source = sources.optJSONObject(i) ?: continue
                val file = source.optString("file").ifBlank { null } ?: continue
                emit(file, qualityFromLabel(source.optString("label")))
            }
        } else {
            val file = Regex("""var\s+fileUrl\s*=\s*"([^"]+)"\s*;?""")
                .find(html)?.groupValues?.get(1)?.ifBlank { null } ?: return
            emit(file, Qualities.Unknown.value)
        }
    }
}

// ---------------------------------------------------------------------------
// MegaPlaySu  (site server "HD")
// ---------------------------------------------------------------------------
// Embed:  megaplay.su/embed.php?sid={token}
// The page itself contains the jwplayer setup with the hls index url.
class MegaPlaySu : ExtractorApi() {
    override var name = "MegaPlaySu"
    override var mainUrl = "https://megaplay.su"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = getUrl(url, referer, subtitleCallback, callback, null)

    suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        display: String?
    ) {
        val linkName = display ?: name
        val html = app.get(url, headers = browserHeaders(referer ?: "$mainUrl/")).text

        val file = Regex("""file:\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)?.ifBlank { null } ?: return

        callback.invoke(
            newExtractorLink(name, linkName, url = file, type = ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P1080.value
                this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$mainUrl/")
            }
        )
    }
}

// ---------------------------------------------------------------------------
// MegaPlay  (site servers "VIDSTREAM-1", "VIDSTREAM-2", "HD-1", "HD-2", "MEGAPLAY")
// ---------------------------------------------------------------------------
// Embed shapes (megaplay.buzz and its mirror vidtube.site):
//   megaplay.buzz/stream/s-2/{id}/{sub|dub}[?s=tcdn|bcdn]
//   megaplay.buzz/videojs/stream/s-2/{id}/{sub|dub}
//   megaplay.buzz/stream/ani/{malId}/{episode}/{sub|dub}
//   vidtube.site/stream/s-2/{id}/{sub|dub}
// 1. The embed page holds data-id="{fileId}".
// 2. getSources?id={fileId}  (path prefix depends on the embed, the videojs
//    player lives under /videojs/, everything else under /stream/).
// 3. The response "enc" field is base64url AES-256-CBC -> { file: master m3u8 }.
//    Both hosts share the same fixed key / iv.
// 4. "tracks" carries the subtitles (thumbnail tracks are skipped).
class MegaPlay : ExtractorApi() {
    override var name = "MegaPlay"
    override var mainUrl = "https://megaplay.buzz"
    override val requiresReferer = true

    // Fixed key / iv of the player payload, zero padded as in the page script.
    private val aesKey = "i?LMTAx0Q6,:}50U"
    private val aesIv = "W0;27ToaUpl_P%'c"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = getUrl(url, referer, subtitleCallback, callback, null)

    suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        display: String?
    ) {
        val audio = audioOf(url)
        val linkName = display ?: "$name [$audio]"
        val host = Regex("""^https?://[^/]+""").find(url)?.value ?: mainUrl

        val html = app.get(url, headers = browserHeaders(referer ?: "$mainUrl/")).text
        val fileId = Regex("""data-id=["'](\d+)["']""").find(html)?.groupValues?.get(1) ?: return

        val apiBase = if (url.contains("/videojs/")) "$host/videojs/stream/getSources" else "$host/stream/getSources"
        val cdn = Regex("""[?&]s=([a-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        val json = runCatching {
            JSONObject(
                app.get(
                    "$apiBase?id=$fileId" + (cdn?.let { "&s=$it" } ?: ""),
                    headers = ajaxHeaders(url)
                ).text
            )
        }.getOrNull() ?: return

        val mediaHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to "$host/")

        val masterUrl = json.optString("enc").ifBlank { null }
            ?.let { decryptEnc(it) }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.let { it.optString("file").ifBlank { it.optString("url") } }
            ?.ifBlank { null }
            ?: json.optJSONArray("sources")?.optJSONObject(0)?.optString("file")?.ifBlank { null }
            ?: return

        callback.invoke(
            newExtractorLink(name, linkName, url = masterUrl, type = ExtractorLinkType.M3U8) {
                this.referer = "$host/"
                this.quality = Qualities.P1080.value
                this.headers = mediaHeaders
            }
        )

        val tracks = json.optJSONArray("tracks") ?: return
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            val kind = track.optString("kind")
            if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) continue
            val file = track.optString("file").ifBlank { null } ?: continue
            if (file.contains("thumbnails", true) || file.endsWith(".jpg", true)) continue
            val label = track.optString("label").ifBlank { "Unknown" }
            subtitleCallback.invoke(
                newSubtitleFile("$label ($name $audio)", file) {
                    this.headers = mediaHeaders
                }
            )
        }
    }

    private fun decryptEnc(enc: String): String? = runCatching {
        val keyBytes = aesKey.toByteArray(Charsets.UTF_8).copyOf(32)
        val ivBytes = aesIv.toByteArray(Charsets.UTF_8).copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val data = decodeBase64(enc.trim())
        String(cipher.doFinal(data), Charsets.UTF_8)
    }.getOrNull()
}
