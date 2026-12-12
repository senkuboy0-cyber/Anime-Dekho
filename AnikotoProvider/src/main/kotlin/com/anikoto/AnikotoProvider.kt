package com.anikoto

import com.google.gson.Gson
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Base64

// ---------------------------------------------------------------------------
// Anikoto (anikoto.cz)
// ---------------------------------------------------------------------------
// The listing pages are plain HTML and the rest is a JSON ajax API:
//   /ajax/episode/list/{animeId}?vrf={vrf}   episode list, MAL id of every episode
//   /ajax/server/list?servers={ids}          sub / dub server ids of an episode
//   /ajax/server?get={linkId}                the real embed url of a server
//   /ajax/home/widget/{name}?page=N          Latest Episode tabs (all, dub ...)
//   /filter?keyword=X&page=N                 full search with pagination
// vrf = base64(RC4(key "simple-hash", animeId)) as decoded from the player js.
// Metadata comes from the watch page, episode titles / thumbnails / fanart
// from api.ani.zip by the MAL id the episode list carries, and the title logo
// and textless backdrop from TMDB.
class AnikotoProvider : MainAPI() {
    override var mainUrl = "https://anikoto.cz"
    override var name = "Anikoto"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val aniZip = "https://api.ani.zip/mappings?mal_id="
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbImg = "https://image.tmdb.org/t/p/original"

    private val ajaxHeaders = mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to "$mainUrl/"
    )

    // Same order the categories were requested in.
    override val mainPage = mainPageOf(
        "widget:updated-all" to "Latest Episodes",
        "widget:updated-dub" to "Latest Dub",
        "type/movie" to "Movies",
        "type/ova" to "OVA",
        "genre/ecchi" to "Ecchi"
    )

    private fun encode(text: String): String =
        try { URLEncoder.encode(text, "UTF-8") } catch (_: Exception) { text }

    // ------------------------------------------------------------------ home
    // The two "widget:" entries call the home tab ajax, the other three are
    // normal listing pages; both return the same card markup.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val html = if (data.startsWith("widget:")) {
            fetchWidget(data.removePrefix("widget:"), page)
        } else {
            app.get("$mainUrl/$data?page=$page").text
        }
        val doc = Jsoup.parse(html)
        val items = doc.cards()
        // Listing pages have pagination links; a widget page simply stops
        // returning cards at the end of the list.
        val hasNext = if (data.startsWith("widget:")) items.isNotEmpty() else doc.hasNextPage()
        return newHomePageResponse(request.name, items, hasNext)
    }

    // The ajax answer is a html fragment; the list ends when a page comes back empty.
    private suspend fun fetchWidget(name: String, page: Int): String =
        app.get(
            "$mainUrl/ajax/home/widget/$name?page=$page",
            headers = ajaxHeaders
        ).parsedSafe<AjaxHtml>()?.result.orEmpty()

    // ---------------------------------------------------------------- search
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val doc = app.get("$mainUrl/filter?keyword=${encode(query)}&page=$page").document
        return newSearchResponseList(doc.cards(), doc.hasNextPage())
    }

    // Only the main grid. The sidebar ("Trending", "Recommended", ...) uses
    // the same card markup with a .item > .poster structure.
    private fun Document.cards(): List<SearchResponse> =
        select("#list-items .item, .ani.items .item, .scaff.items .item").mapNotNull { it.toSearch() }

    private fun Document.hasNextPage(): Boolean =
        selectFirst("a.page-link[rel=next]") != null

    private fun Element.toSearch(): SearchResponse? {
        val link = selectFirst("a.name") ?: selectFirst(".info a.name") ?: return null
        val href = link.attr("href").ifBlank { return null }
        val title = link.ownText().ifBlank { link.text() }.ifBlank { return null }
        val poster = selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } }
        // Card badges: sub / dub / total episode counts and the type label.
        val sub = selectFirst(".ep-status.sub")?.text()?.trim()?.toIntOrNull()
        val dub = selectFirst(".ep-status.dub")?.text()?.trim()?.toIntOrNull()
        val typeLabel = selectFirst(".meta .right")?.text()?.trim()
        return newAnimeSearchResponse(title, detailUrl(href), typeOf(typeLabel)) {
            this.posterUrl = poster
            addDubStatus(dub != null, sub != null, dub, sub)
        }
    }

    // Site type label -> CloudStream type. Movies must be movies, otherwise
    // the app shows episodes.
    private fun typeOf(label: String?): TvType =
        if (label?.trim().equals("Movie", true)) TvType.AnimeMovie else TvType.Anime

    // Watch urls come back as "/watch/slug-xxxx/ep-N" or "https://.../watch/...";
    // the detail page is always the slug url without the episode part.
    private fun detailUrl(href: String): String {
        val full = if (href.startsWith("http")) href else "$mainUrl/$href"
        return full.substringBefore("?").substringBefore("#")
            .replace(Regex("""/ep-\d+/?$"""), "")
            .trimEnd('/')
    }

    // ------------------------------------------------------------------ load
    // Only the fields asked for are read: title, description, poster, banner,
    // rating, age rating, year, duration. The year is always the Aired year.
    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = url.substringBefore("?").substringBefore("#").trimEnd('/')
        val doc = app.get(pageUrl).document
        val info = doc.selectFirst("#w-info") ?: return null

        val title = info.selectFirst(".info h1.title")?.ownText()?.ifBlank { null }
            ?: info.selectFirst(".info h1.title")?.text()
            ?: return null
        val jname = info.selectFirst(".info h1.title")?.attr("data-jp")?.ifBlank { null }
        val poster = info.selectFirst(".poster img")?.attr("src")
        val plot = info.selectFirst(".synopsis .content")?.text()?.ifBlank { null }

        // Meta rows: "Type: TV", "Premiered: FALL 2022", "Aired: Oct 5, 2022 to ...",
        // "MAL: 7.48", "Duration: 23m min", "Episodes: 12", the rating badge and the
        // player background as the banner.
        val meta = info.select(".bmeta .meta > div").mapNotNull { row ->
            val text = row.text().trim()
            when {
                text.startsWith("Type:") -> "Type" to text.removePrefix("Type:").trim()
                text.startsWith("Aired:") -> "Aired" to text.removePrefix("Aired:").trim()
                text.startsWith("MAL:") -> "MAL" to text.removePrefix("MAL:").trim()
                text.startsWith("Duration:") -> "Duration" to text.removePrefix("Duration:").trim()
                else -> null
            }
        }.toMap()
        val type = typeOf(meta["Type"])
        val isMovie = type == TvType.AnimeMovie

        // Year always from the Aired row (the first year it aired).
        val year = meta["Aired"]?.let { Regex("""(\d{4})""").find(it)?.value?.toIntOrNull() }
        val duration = meta["Duration"]?.let { Regex("""(\d+)""").find(it)?.value?.toIntOrNull() }
        val score = meta["MAL"]?.toDoubleOrNull()
        val banner = doc.selectFirst("#player")?.attr("style")
            ?.let { Regex("""url\(['"]?([^'"]+)['"]?\)""").find(it)?.groupValues?.get(1) }

        // ------------------------------------------------------------------
        // Episodes from the ajax API (title, MAL id and server ids).
        val animeId = doc.selectFirst("[data-anime-id]")?.attr("data-anime-id") ?: return null
        val epItems = episodeList(animeId).sortedBy { it.number }
        if (epItems.isEmpty()) return null

        // MAL id from the episode list, then ani.zip metadata.
        val malId = epItems.firstOrNull()?.malId
        val zip = malId?.let { runCatching { app.get("$aniZip$it").parsedSafe<AniZip>() }.getOrNull() }

        val background: String?
        val logo: String?
        val tmdb = resolveTmdb(zip, isMovie)
        val images = tmdb?.let { tmdbImages(it.first, it.second) }
        if (zip != null) {
            // ani.zip Fanart first, then the TMDB backdrop.
            background = zip.images?.firstOrNull { it.coverType.equals("Fanart", true) }?.url
                ?: images.bestBackdrop()
                ?: banner
            logo = images.bestLogo()
                ?: zip.images?.firstOrNull { it.coverType.equals("Clearlogo", true) }?.url
        } else {
            // No MAL id: TMDB title search -> backdrop + logo only.
            val found = searchTmdb(title, jname, isMovie)
            val fImages = found?.let { tmdbImages(it.first, it.second) }
            background = fImages.bestBackdrop() ?: banner
            logo = fImages.bestLogo()
        }

        val episodes = epItems.map { entry ->
            val eMeta = zip?.episodes?.get(entry.number.toString())
            newEpisode(Gson().toJson(EpisodeData(entry.episodeId, entry.number, entry.ids))) {
                this.name = eMeta?.title?.get("en")?.ifBlank { null }
                    ?: entry.siteTitle.takeIf { it.isNotBlank() }
                    ?: "Episode ${entry.number}"
                this.episode = entry.number
                this.description = eMeta?.overview?.ifBlank { null } ?: eMeta?.summary
                this.posterUrl = eMeta?.image ?: poster
                addDate(eMeta?.airDate ?: eMeta?.airdate)
            }
        }

        // Trending and Recommended blocks on the watch page.
        val recommendations = doc.select("aside.sidebar a.item, #w-info a.item")
            .mapNotNull { it.toRec() }
            .distinctBy { it.url }
            .take(20)

        if (isMovie) {
            val first = epItems.first()
            val movieData = Gson().toJson(EpisodeData(first.episodeId, first.number, first.ids))
            return newMovieLoadResponse(title, pageUrl, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.logoUrl = logo
                this.plot = plot
                this.year = year
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
                this.actors = emptyList()
            }
        }

        return newTvSeriesLoadResponse(title, pageUrl, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.logoUrl = logo
            this.plot = plot
            this.year = year
            this.duration = duration
            this.score = score?.let { Score.from10(it) }
            this.recommendations = recommendations
        }
    }

    private fun Element.toRec(): SearchResponse? {
        val href = attr("href").ifBlank { return null }
        val title = selectFirst("img")?.attr("alt")?.ifBlank { null }
            ?: selectFirst(".name")?.text()
            ?: return null
        val poster = selectFirst("img")?.attr("src")
        return newAnimeSearchResponse(title, detailUrl(href), TvType.Anime) {
            this.posterUrl = poster
        }
    }

    // Episode list ajax. Every episode carries data-mal, the MAL id of the
    // anime, and data-ids, the encrypted server id set.
    private suspend fun episodeList(animeId: String): List<EpisodeEntry> {
        val html = app.get(
            "$mainUrl/ajax/episode/list/$animeId?vrf=${encode(vrf(animeId))}",
            headers = ajaxHeaders
        ).parsedSafe<AjaxHtml>()?.result.orEmpty()
        val doc = Jsoup.parse(html)
        return doc.select("ul.ep-range a[data-ids]").mapNotNull { a ->
            val epId = a.attr("data-id").ifBlank { return@mapNotNull null }
            val num = a.attr("data-num").toIntOrNull() ?: return@mapNotNull null
            val ids = a.attr("data-ids").ifBlank { return@mapNotNull null }
            EpisodeEntry(
                number = num,
                episodeId = epId,
                malId = a.attr("data-mal").ifBlank { null },
                ids = ids,
                // The anchors carry no inner title span; the site shows the
                // episode name only in the parent li's title attribute
                // ("Episode 2"), kept here for the fallback episode name.
                siteTitle = a.parent()?.attr("title")?.ifBlank { "" } ?: ""
            )
        }
    }

    // vrf token of the episode list request:
    // base64(rc4("simple-hash", animeId)), as the player js builds it.
    private fun vrf(animeId: String): String {
        val key = "simple-hash"
        val box = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + box[i] + key[i % key.length].code) % 256
            val t = box[i]; box[i] = box[j]; box[j] = t
        }
        var i = 0; j = 0
        val out = ByteArray(animeId.length)
        for ((k, c) in animeId.withIndex()) {
            i = (i + 1) % 256
            j = (j + box[i]) % 256
            val t = box[i]; box[i] = box[j]; box[j] = t
            out[k] = (c.code xor box[(box[i] + box[j]) % 256]).toByte()
        }
        return Base64.getEncoder().encodeToString(out)
    }

    // ------------------------------------------------------------- TMDB
    // ani.zip themoviedb_id, then /find by tvdb id, then /find by imdb id.
    private suspend fun resolveTmdb(zip: AniZip?, isMovie: Boolean): Pair<Int, String>? {
        val kind = if (isMovie) "movie" else "tv"
        zip?.mappings?.themoviedbId?.toString()?.substringBefore(".")?.toIntOrNull()?.let { return it to kind }

        suspend fun find(externalId: String, source: String): Pair<Int, String>? {
            val res = runCatching {
                app.get("$tmdbApi/find/$externalId?api_key=$tmdbKey&external_source=$source").parsedSafe<TmdbFind>()
            }.getOrNull() ?: return null
            val movie = res.movieResults?.firstOrNull()?.id
            val tv = res.tvResults?.firstOrNull()?.id
            return when {
                isMovie && movie != null -> movie to "movie"
                tv != null -> tv to "tv"
                movie != null -> movie to "movie"
                else -> null
            }
        }

        zip?.mappings?.thetvdbId?.let { find(it.toString(), "tvdb_id") }?.let { return it }
        zip?.mappings?.imdbId?.ifBlank { null }?.let { find(it, "imdb_id") }?.let { return it }
        return null
    }

    // Title search with the cleaned English title, then the cleaned Japanese name.
    private suspend fun searchTmdb(title: String, jname: String?, isMovie: Boolean): Pair<Int, String>? {
        val kinds = if (isMovie) listOf("movie", "tv") else listOf("tv", "movie")
        val queries = listOfNotNull(cleanTitle(title), jname?.let { cleanTitle(it) })
            .filter { it.isNotBlank() }.distinct()
        for (q in queries) {
            for (kind in kinds) {
                val id = runCatching {
                    app.get("$tmdbApi/search/$kind?api_key=$tmdbKey&query=${encode(q)}")
                        .parsedSafe<TmdbSearch>()?.results?.firstOrNull()?.id
                }.getOrNull()
                if (id != null) return id to kind
            }
        }
        return null
    }

    private suspend fun tmdbImages(id: Int, kind: String): TmdbImages? = runCatching {
        app.get("$tmdbApi/$kind/$id/images?api_key=$tmdbKey&include_image_language=en,ja,null")
            .parsedSafe<TmdbImages>()
    }.getOrNull()

    private fun TmdbImages?.bestLogo(): String? = this?.logos?.let { logos ->
        (logos.firstOrNull { it.iso6391 == "en" } ?: logos.firstOrNull { it.iso6391 == null } ?: logos.firstOrNull())
            ?.filePath?.let { "$tmdbImg$it" }
    }

    // Textless backdrop first.
    private fun TmdbImages?.bestBackdrop(): String? = this?.backdrops?.let { b ->
        (b.firstOrNull { it.iso6391 == null } ?: b.firstOrNull())?.filePath?.let { "$tmdbImg$it" }
    }

    // Removes (...) / [...], season / part markers, Final, OVA, specials and roman numerals.
    private fun cleanTitle(raw: String): String {
        var clean = raw
        clean = clean.replace(Regex("""\s*[\(\[].*?[\)\]]"""), "")
        // 1st Season, 2nd Season, Season 2, Part 1, Part 2 ...
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:\d+(?:st|nd|rd|th)\s+Season|Season\s+\d+|Part\s+\d+)(?:\s+Part\s+\d+)?\s*$"""), "")
        // The Final / Final Season
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:The\s+Final|Final\s+Season)\s*$"""), "")
        // OVA / Omake
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s*)?(?:OVA|Omake)\s*$"""), "")
        // One Special, Specials 2, Special, Two Specials ...
        val numWords = "(?:One|Two|Three|Four|Five|Six|Seven|Eight|Nine|Ten|\\d+)"
        val specials = "(?:Specials?)"
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s+|\s+)?(?:$numWords\s+$specials|$specials\s+$numWords|$specials)\s*$"""), "")
        // I, II, III, IV, V, VI, VII, VIII, IX, X
        clean = clean.replace(Regex("""(?i)(?:[:\-]\s+|\s+)(?:I{1,3}|IV|V|VI{1,3}|IX|X)\s*$"""), "")
        return clean.trim().trimEnd(':', '-').trim()
    }

    // ------------------------------------------------------------- loadLinks
    // Every server of the episode, shown with its server name and audio type:
    //   Vidstream-2 (SUB), Vidstream-1 (SUB), Vidstream-1 (DUB) ...
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ep = runCatching { Gson().fromJson(data, EpisodeData::class.java) }.getOrNull() ?: return false

        // Every server is shown, even when two of them share a playlist.
        // Only the exact same name + url pair is dropped.
        val seen = HashSet<String>()
        var found = false
        val unique: (ExtractorLink) -> Unit = { link ->
            if (seen.add(link.name + "|" + link.url)) {
                found = true
                callback(link)
            }
        }

        for (entry in servers(ep.ids)) {
            runCatching {
                when {
                    entry.url.contains("megaplay", true) ->
                        MegaPlay().getUrl(entry.url, "$mainUrl/", subtitleCallback, unique)
                    entry.url.contains("vidtube", true) ->
                        VidTube().getUrl(entry.url, "$mainUrl/", subtitleCallback, unique)
                    else ->
                        com.lagradost.cloudstream3.utils.loadExtractor(entry.url, "$mainUrl/", subtitleCallback, unique)
                }
            }
        }
        return found
    }

    // Server ids -> every sub and dub server with its resolved embed url.
    // Each embed url is tagged with the server name and the audio type as a
    // fragment, so the extractor can show "Vidstream-2 (SUB)" style names.
    private suspend fun servers(ids: String): List<ServerEntry> {
        val html = app.get(
            "$mainUrl/ajax/server/list?servers=${encode(ids)}",
            headers = ajaxHeaders
        ).parsedSafe<AjaxHtml>()?.result.orEmpty()
        val doc = Jsoup.parse(html)
        val out = mutableListOf<ServerEntry>()
        for (div in doc.select("div.servers div.type")) {
            val type = div.attr("data-type") // sub or dub
            val audioTag = if (type.equals("dub", true)) "DUB" else "SUB"
            for (li in div.select("li[data-link-id]")) {
                val name = li.ownText().trim()
                val linkId = li.attr("data-link-id")
                if (linkId.isBlank() || name.isBlank()) continue
                val url = resolveServer(linkId) ?: continue
                out.add(ServerEntry(name, "$url#${name}|$audioTag", type))
            }
        }
        return out
    }

    // One server link id -> the real embed url.
    private suspend fun resolveServer(linkId: String): String? =
        app.get(
            "$mainUrl/ajax/server?get=${encode(linkId)}",
            headers = ajaxHeaders
        ).parsedSafe<ServerResult>()?.result?.url?.ifBlank { null }
}

// ---------------------------------------------------------------------------
// Internal models used by the provider
// ---------------------------------------------------------------------------

// Episode list entry from the episode list ajax.
private data class EpisodeEntry(
    val number: Int,
    val episodeId: String,
    val malId: String?,
    val ids: String,
    val siteTitle: String,
)

private data class ServerEntry(
    val name: String,
    val url: String,
    val type: String,
)
