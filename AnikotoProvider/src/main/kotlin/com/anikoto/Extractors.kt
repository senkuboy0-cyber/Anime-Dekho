package com.anikoto

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.newSubtitleFile
import org.json.JSONObject
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------------------
// Label helpers
// ---------------------------------------------------------------------------
// The provider tags every embed url with its server name and audio type as a
// fragment, for example:
//   https://megaplay.buzz/stream/s-2/94330/sub?s=bcdn#Vidstream-2|SUB
//   https://vidtube.site/stream/s-2/94330/sub#VidPlay|SUB
// The extractor shows it in the link name: "Vidstream-2 (SUB)". Fragments are
// never sent to the server, so playback is not affected.
internal fun splitLabel(url: String): Pair<String, String?> {
    val idx = url.indexOf('#')
    if (idx < 0) return url to null
    val label = url.substring(idx + 1).ifBlank { null }
    return url.substring(0, idx) to label
}

// ---------------------------------------------------------------------------
// MegaPlay player family
// ---------------------------------------------------------------------------
// Written from scratch and verified against the live site:
//
//   1. Embed page            /stream/s-2/{realId}/{sub|dub}[?s=tcdn|bcdn]
//                            /videojs/stream/s-2/{realId}/{sub|dub}
//                            vidtube.site pages use the same markup.
//      The page carries data-id="{fileId}".
//   2. Sources                {base}stream/getSources?id={fileId}[&s=tcdn|bcdn]
//      base is https://megaplay.buzz/, https://megaplay.buzz/videojs/ or the
//      vidtube.site root, all taken from the embed host.
//      The player page appends the ?s= value of the embed url to this call, so
//      it is forwarded here: tcdn and bcdn return different CDN hosts.
//      Answer: { tracks: [{file,label,kind}], enc, intro, outro, server }
//   3. enc                    base64url, AES-256-CBC, key/iv below (zero padded)
//                            -> {"file": master.m3u8}
//   4. The playlist, segments and every .vtt answer 403 without the embed
//      host as Referer.
//
// The master m3u8 itself lists the qualities (1080p / 720p / 480p), so the
// link is registered with the highest one and the app splits the rest.
internal suspend fun megaPlayUrl(
    api: ExtractorApi,
    url: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val (embedUrl, label) = splitLabel(url)
    val isVideoJs = embedUrl.contains("/videojs/")
    // "Vidstream-2|SUB" -> server name + audio type.
    val parts = label?.split("|")
    val serverName = parts?.firstOrNull()?.ifBlank { null }
        ?: if (isVideoJs) "Vidstream" else "Megaplay"
    val audioTag = parts?.getOrNull(1)?.ifBlank { null }
        ?: if (embedUrl.substringBefore("?").trimEnd('/').endsWith("/dub", true)) "DUB" else "SUB"

    // Embed host and the api base used by its player js.
    val host = Regex("""^https?://[^/]+""").find(embedUrl)?.value
        ?: return
    val apiBase = if (isVideoJs) "$host/videojs/" else "$host/"
    val mediaReferer = "$host/"

    // 1. Embed page -> file id
    val html = app.get(
        embedUrl,
        headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to (referer ?: "https://anikoto.cz/")
        )
    ).text
    val fileId = Regex("""data-id=["'](\d+)["']""").find(html)?.groupValues?.get(1)
        ?: return

    // 2. Sources
    val cdn = Regex("""[?&]s=([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        .find(embedUrl)?.groupValues?.get(1)
    val sourcesUrl = apiBase + "stream/getSources?id=$fileId" + (cdn?.let { "&s=$it" } ?: "")
    val json = runCatching {
        JSONObject(
            app.get(
                sourcesUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to embedUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text
        )
    }.getOrNull() ?: return

    val displayName = "$serverName ($audioTag)"
    val mediaHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to mediaReferer)

    // 3. Video
    val masterUrl = json.optString("enc").ifBlank { null }
        ?.let { decryptEnc(it) }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }
        ?.let { it.optString("file").ifBlank { it.optString("url") } }
        ?.ifBlank { null }
        // Older answers sent plain sources instead of enc.
        ?: json.optJSONArray("sources")?.optJSONObject(0)?.optString("file")?.ifBlank { null }
        ?: return

    callback.invoke(
        newExtractorLink(
            source = api.name,
            name = displayName,
            url = "$masterUrl#${serverName.replace(' ', '-')}-$audioTag",
            type = ExtractorLinkType.M3U8
        ) {
            this.referer = mediaReferer
            this.quality = Qualities.P1080.value
            this.headers = mediaHeaders
        }
    )

    // 4. Subtitles, every captions track (thumbnail tracks skipped).
    val tracks = json.optJSONArray("tracks") ?: return
    for (i in 0 until tracks.length()) {
        val track = tracks.optJSONObject(i) ?: continue
        val kind = track.optString("kind")
        if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) continue
        val file = track.optString("file").ifBlank { null } ?: continue
        if (file.contains("thumbnails", true) || file.endsWith(".jpg", true)) continue
        val subLang = track.optString("label").ifBlank { "Unknown" }
        // The fragment keeps the url unique per server and still ends in the
        // file extension, which the app uses to pick the subtitle mime type.
        val ext = file.substringBefore('?').substringAfterLast('.', "vtt")
        subtitleCallback.invoke(
            newSubtitleFile("$subLang ($displayName)", "$file#${serverName.replace(' ', '-')}-$audioTag.$ext") {
                this.headers = mediaHeaders
            }
        )
    }
}

// AES-256-CBC with a zero padded 32 byte key and 16 byte iv; input is base64url.
private fun decryptEnc(enc: String): String? = runCatching {
    val keyBytes = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8).copyOf(32)
    val ivBytes = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8).copyOf(16)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
    val data = Base64.getUrlDecoder().decode(enc.trim().trimEnd('='))
    String(cipher.doFinal(data), Charsets.UTF_8)
}.getOrNull()

// megaplay.buzz embeds (HD-1 / HD-2 / Vidstream-1 / Vidstream-2 servers).
class MegaPlay : ExtractorApi() {
    override var name = "Megaplay"
    override var mainUrl = "https://megaplay.buzz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = megaPlayUrl(this, url, referer, subtitleCallback, callback)
}

// vidtube.site embeds (VidPlay server). Same player, same api and keys.
class VidTube : ExtractorApi() {
    override var name = "Vidtube"
    override var mainUrl = "https://vidtube.site"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = megaPlayUrl(this, url, referer, subtitleCallback, callback)
}
