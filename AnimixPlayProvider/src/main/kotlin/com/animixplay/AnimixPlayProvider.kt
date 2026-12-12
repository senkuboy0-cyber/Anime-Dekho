package com.animixplay

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

// ---------------------------------------------------------------------------
// AnimixPlay (animixplay.ba)
// ---------------------------------------------------------------------------
// Listing   /anime/?s=%20&status=&type=&order=update          Latest Episodes
//           The archive template renders an empty grid for a plain visit, but
//           the same template happily renders results for search pages. An
//           empty search term (" ") makes the search behave exactly like the
//           archive while keeping every filter parameter, so all categories
//           below are routed through it:
//             latest  ?s=%20&status=&type=&order=update
//             genre   ?s=%20&status=&type=&genre[]={genre}&order=update
// Search    ?s={query}&status=&type=&order=update
// Pages      /anime/page/N/?{same params}
// Detail    /anime/{slug}/                     poster, rating, aired, episodes
// Episode   /{slug}-episode-N-english-subbed[-dubbed]/
//             .server-group (SUB / DUB) with .server-button entries; each
//             button is base64 -> iframe -> local player page that decrypts
//             its url parameter server side and answers with the real embed:
//               HOSHI        -> play.anihoshi.tv/embed/hv/{id}/{ep}/{sub|dub}
//               VIDSTREAM-1  -> megaplay.buzz/videojs/stream/s-2/{id}/{sub|dub}
//               VIDSTREAM-2  -> megaplay.buzz/stream/s-2/{id}/{sub|dub}
//               HD-1 / HD-2  -> megaplay.buzz/stream/s-2/{id}/{sub|dub}?s=cdn
//               VIDPLAY      -> vidtube.site/stream/s-2/{id}/{sub|dub}
//               FAST-PLAYER  -> local player page with direct video files
//               HD           -> megaplay.su/embed.php?sid={token}
//               MEGA         -> megavid.buzz/mal/{malId}/{ep}/{sub|dub}
//               MEGAPLAY     -> megaplay.buzz/stream/ani/{malId}/{ep}/{sub|dub}
//
// Metadata
//   MAL id     read from the MEGA / MEGAPLAY embed urls of the newest
//              episode (the oldest one as a fallback)
//   ani.zip    by MAL id: banner art and per-episode titles / descriptions
//   TMDB       banner fallback, title search with a cleaned title
//   Recommend  newest entries of the anime's own genres
class AnimixPlayProvider : MainAPI() {
    override var mainUrl = "https://animixplay.ba"
    override var name = "AnimixPlay"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val aniZip = "https://api.ani.zip/mappings?mal_id="
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbKey = "1865f43a0549ca50d341dd9ab8b29f49"
    private val tmdbImg = "https://image.tmdb.org/t/p/original"

    private val megaVid = MegaVid()
    private val hoshi = Hoshi()
    private val fastPlayer = FastPlayer()
    private val megaPlaySu = MegaPlaySu()
    private val megaPlay = MegaPlay()

    private fun encode(text: String): String =
        try { URLEncoder.encode(text, "UTF-8") } catch (_: Exception) { text }

    override val mainPage = mainPageOf(
        "latest" to "Latest Episodes",
        "action" to "Action",
        "adventure" to "Adventure",
        "comedy" to "Comedy",
        "drama" to "Drama",
        "romance" to "Romance"
    )

    private fun listUrl(data: String, page: Int): String {
        val path = if (page <= 1) "$mainUrl/anime/" else "$mainUrl/anime/page/$page/"
        val genre = if (data == "latest") "" else "&genre%5B%5D=$data"
        return "${path}?s=%20&status=&type=$genre&order=update"
    }

    // ------------------------------------------------------------------ home
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(listUrl(request.data, page)).document
        return newHomePageResponse(request.name, doc.cards(), doc.hasNextPage())
    }

    // ---------------------------------------------------------------- search
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val path = if (page <= 1) "$mainUrl/anime/" else "$mainUrl/anime/page/$page/"
        val doc = app.get("${path}?s=${encode(query)}&status=&type=&order=update").document
        return newSearchResponseList(doc.cards(), doc.hasNextPage())
    }

    private fun Document.cards(): List<SearchResponse> =
        select(".listupd article.bs").mapNotNull { it.toSearch() }

    private fun Document.hasNextPage(): Boolean =
        selectFirst("a.next.page-numbers") != null

    private fun Element.toSearch(): SearchResponse? {
        val link = selectFirst(".bsx a") ?: return null
        val url = fixUrl(link.attr("href"))
        val title = link.attr("title").ifBlank { link.text() }.ifBlank { return null }
        val poster = selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } }
        return newAnimeSearchResponse(title, url, typeOf(selectFirst(".typez")?.text())) {
            this.posterUrl = poster
        }
    }

    // Site type label -> CloudStream type. MOVIE must be a movie, otherwise
    // the app shows episodes.
    private fun typeOf(format: String?): TvType =
        if (format?.trim().equals("MOVIE", true)) TvType.AnimeMovie else TvType.Anime

    // ------------------------------------------------------------------ load
    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url).document

        val title = doc.selectFirst("h1.entry-title")?.text()?.ifBlank { null } ?: return null
        val poster = doc.selectFirst(".bigcontent .thumb img")?.attr("src")?.ifBlank { null }
        val plot = doc.selectFirst(".infox .desc")?.text()?.ifBlank { null }

        val info = LinkedHashMap<String, String>()
        for (span in doc.select(".info-content .spe span")) {
            val label = span.selectFirst("b")?.text() ?: continue
            val key = label.removeSuffix(":").trim()
            val value = span.text().removePrefix(label).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) info[key] = value
        }

        val type = info["Type"]
        val isMovie = type?.equals("MOVIE", true) == true
        val tvType = typeOf(type)

        // Always the aired year: the "Released" field holds the aired range.
        val year = info["Released"]?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }

        val rating = doc.selectFirst(".bigcontent .rating [itemprop=ratingValue]")
            ?.attr("content")?.replace(",", ".")?.toDoubleOrNull()

        val altNames = doc.selectFirst("span.alter")?.text()
            ?.split("|")?.mapNotNull { it.trim().ifBlank { null } }.orEmpty()

        val liList = doc.select(".eplister ul li")
        if (liList.isEmpty()) return null
        val total = liList.size

        val siteEpisodes = liList.mapIndexedNotNull { index, li ->
            val a = li.selectFirst("a") ?: return@mapIndexedNotNull null
            val epUrl = fixUrl(a.attr("href")).ifBlank { return@mapIndexedNotNull null }
            val numText = li.selectFirst(".epl-num")?.text()?.trim()
            val num = numText?.toIntOrNull()
                ?: numText?.toFloatOrNull()?.toInt()
                ?: (total - index)
            Triple(num, epUrl, li.selectFirst(".epl-title")?.text()?.trim())
        }.sortedBy { it.first }

        // MAL id from the first episode's mega servers, then ani.zip by id.
        val malId = findMalId(siteEpisodes)
        val zip = malId?.let { id -> runCatching { app.get("$aniZip$id").parsedSafe<AniZip>() }.getOrNull() }

        val background = if (zip != null) {
            zip.images?.firstOrNull { it.coverType.equals("Fanart", true) }?.url
                ?: tmdbBackdrop(zip, isMovie, title, altNames)
                ?: zip.images?.firstOrNull { it.coverType.equals("Banner", true) }?.url
        } else {
            tmdbBackdropByTitle(title, altNames, isMovie)
        }

        val episodes = siteEpisodes.map { (num, epUrl, siteTitle) ->
            val meta = zip?.episodes?.get(num.toString())
            newEpisode(epUrl) {
                this.name = meta?.title?.get("en")?.ifBlank { null }
                    ?: siteTitle?.takeUnless { it.equals("Episode $num", true) }
                this.episode = num
                this.description = meta?.overview?.ifBlank { null } ?: meta?.summary
                this.posterUrl = meta?.image ?: poster
                addDate(meta?.airDate ?: meta?.airdate)
            }
        }

        val recommendations = buildRecommendations(url, doc)

        if (isMovie) {
            val movieData = episodes.firstOrNull()?.data ?: return null
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.score = rating?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        }

        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot
            this.year = year
            this.score = rating?.let { Score.from10(it) }
            this.recommendations = recommendations
        }
    }

    // MAL id: the series page has none, but two of the episode servers build
    // their embed urls from it (megavid.buzz/mal/{id}/... and
    // megaplay.buzz/stream/ani/{id}/...), so resolve episode pages and read the
    // id out of the resolved embeds. Older / first episodes do not always carry
    // those servers while the newest ones do, so the newest episode is checked
    // first, then the oldest one as a fallback.
    private suspend fun findMalId(siteEpisodes: List<Triple<Int, String, String?>>): Int? {
        val candidates = listOfNotNull(
            siteEpisodes.lastOrNull()?.second,
            siteEpisodes.firstOrNull()?.second,
        ).distinct()
        for (episodeUrl in candidates) {
            val id = findMalIdInEpisode(episodeUrl)
            if (id != null) return id
        }
        return null
    }

    private suspend fun findMalIdInEpisode(episodeUrl: String): Int? {
        val doc = runCatching { app.get(episodeUrl).document }.getOrNull() ?: return null
        val buttons = doc.serverButtons()
        // Servers named after the MAL id come first, the rest is a fallback.
        val ordered = buttons.sortedByDescending { it.label.contains("mega", true) }
        var resolvesLeft = 8
        for (button in ordered) {
            if (resolvesLeft-- <= 0) break
            val embed = resolveWrapper(button.wrapperUrl, episodeUrl) ?: continue
            val id = Regex("""/(?:mal|ani)/(\d+)/""").find(embed)?.groupValues?.get(1)?.toIntOrNull()
            if (id != null) return id
        }
        return null
    }

    // ------------------------------------------------------------ recommend
    // The site has no related block on its pages, so recommendations are the
    // newest entries of the anime's own genres (the same listing the genre
    // categories use). The current anime itself is filtered out.
    private suspend fun buildRecommendations(
        currentUrl: String,
        doc: Document
    ): List<SearchResponse> {
        val genres = doc.select(".genxed a[href]")
            .mapNotNull { a -> a.attr("href").trim().trimEnd('/').substringAfterLast('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
        for (genre in genres) {
            val page = runCatching { app.get(listUrl(genre, 1)).document }.getOrNull() ?: continue
            val recs = page.cards()
                .filter { it.url != currentUrl }
                .take(10)
            if (recs.isNotEmpty()) return recs
        }
        return emptyList()
    }

    // ------------------------------------------------------------- TMDB
    // ani.zip themoviedb_id -> /find by tvdb id -> /find by imdb id.
    private suspend fun resolveTmdb(zip: AniZip, isMovie: Boolean): Pair<Int, String>? {
        val kind = if (isMovie) "movie" else "tv"
        zip.mappings?.themoviedbId?.toString()?.substringBefore(".")?.toIntOrNull()?.let { return it to kind }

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

        zip.mappings?.thetvdbId?.let { find(it.toString(), "tvdb_id") }?.let { return it }
        zip.mappings?.imdbId?.ifBlank { null }?.let { find(it, "imdb_id") }?.let { return it }
        return null
    }

    // Title search with the cleaned title, then the cleaned alternative names.
    private suspend fun searchTmdb(queries: List<String>, isMovie: Boolean): Pair<Int, String>? {
        val kinds = if (isMovie) listOf("movie", "tv") else listOf("tv", "movie")
        val cleaned = queries.mapNotNull { cleanTitle(it).ifBlank { null } }.distinct()
        for (q in cleaned) {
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

    // Textless backdrop first.
    private fun TmdbImages?.bestBackdrop(): String? = this?.backdrops?.let { b ->
        (b.firstOrNull { it.iso6391 == null } ?: b.firstOrNull())?.filePath?.let { "$tmdbImg$it" }
    }

    private suspend fun tmdbBackdrop(zip: AniZip, isMovie: Boolean, title: String, altNames: List<String>): String? {
        val tmdbId = resolveTmdb(zip, isMovie) ?: searchTmdb(listOf(title) + altNames, isMovie)
        return tmdbId?.let { tmdbImages(it.first, it.second).bestBackdrop() }
    }

    private suspend fun tmdbBackdropByTitle(title: String, altNames: List<String>, isMovie: Boolean): String? {
        val tmdbId = searchTmdb(listOf(title) + altNames, isMovie) ?: return null
        return tmdbImages(tmdbId.first, tmdbId.second).bestBackdrop()
    }

    // Removes (...) / [...], season / part markers, Final, OVA, specials and
    // roman numerals before a TMDB title search.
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

    // --------------------------------------------------------- loadLinks
    private data class ServerButton(val label: String, val audio: String, val wrapperUrl: String)

    // Each group is labelled SUB or DUB and holds the server buttons. Every
    // button stores a base64 encoded iframe pointing at the local player page.
    private fun Document.serverButtons(): List<ServerButton> {
        val out = ArrayList<ServerButton>()
        val seen = HashSet<String>()
        for (group in select(".server-group")) {
            val audio = group.selectFirst("label")?.text()?.substringBefore(":")?.trim()?.uppercase()
                ?.takeIf { it.isNotEmpty() } ?: "SUB"
            for (btn in group.select("button.server-button")) {
                val onclick = btn.attr("onclick")
                // onclick is: loadMi({ value: '<base64>' });
                val packed = Regex("""value:\s*'([^']+)'\s*\}""")
                    .find(onclick)?.groupValues?.get(1)
                    // Fallback in case the loader function ever changes:
                    // take any long base64 blob quoted inside the attribute.
                    ?: Regex("""['\"]([A-Za-z0-9+/=]{80,})['\"]""")
                        .find(onclick)?.groupValues?.get(1)
                    ?: continue
                val iframe = runCatching {
                    decodeBase64(packed).toString(Charsets.UTF_8)
                }.getOrNull() ?: continue
                val src = Jsoup.parse(iframe).selectFirst("iframe")?.attr("src")?.ifBlank { null } ?: continue
                val wrapper = src.replace("&amp;", "&")
                if (seen.add(wrapper)) out.add(ServerButton(btn.text().trim(), audio, wrapper))
            }
        }
        return out
    }

    // The local player page decrypts its url parameter server side and answers
    // with the real embed of the chosen host.
    private suspend fun resolveWrapper(wrapperUrl: String, referer: String): String? {
        val html = runCatching {
            app.get(wrapperUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)).text
        }.getOrNull() ?: return null
        // The player page holds exactly one iframe; accept any class as a
        // fallback in case the class name ever changes.
        return Jsoup.parse(html).selectFirst("iframe.player-iframe")?.attr("src")?.ifBlank { null }
            ?: Jsoup.parse(html).selectFirst("iframe[src]")?.attr("src")?.ifBlank { null }
    }

    // "HOSHI" -> "Hoshi", "VIDSTREAM-1" -> "Vidstream-1", "HD-2" -> "HD-2"
    private fun prettyLabel(raw: String): String {
        val upper = raw.trim().uppercase()
        if (upper.isEmpty()) return "Server"
        if (upper == "MEGAPLAY") return "MegaPlay"
        val joiner = if (upper.contains("-")) "-" else " "
        return upper.split("-", " ").joinToString(joiner) { part ->
            if (part.isEmpty()) part
            else if (part.length <= 2) part
            else part.lowercase().replaceFirstChar { it.uppercase() }
        }
    }

    // Links are named after the server they come from, e.g. "Vidstream-2 (SUB)".
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = data
        val doc = runCatching { app.get(episodeUrl).document }.getOrNull() ?: return false

        val seen = HashSet<String>()
        var found = false
        val unique: (ExtractorLink) -> Unit = { link ->
            if (seen.add(link.name + "|" + link.url)) {
                found = true
                callback(link)
            }
        }

        var buttons = doc.serverButtons()
        if (buttons.isEmpty()) {
            // Fallback when no button was understood: the page also carries the
            // iframe of the currently selected server, use it as a single entry.
            doc.selectFirst("iframe[src]")?.attr("src")?.takeIf { it.startsWith("http") }?.let {
                buttons = listOf(ServerButton("Server", "SUB", it.replace("&amp;", "&")))
            }
        }

        for (button in buttons) {
            val display = "${prettyLabel(button.label)} (${button.audio})"
            runCatching {
                if (button.wrapperUrl.contains("source=blogger")) {
                    fastPlayer.getUrl(button.wrapperUrl, episodeUrl, subtitleCallback, unique, display)
                } else {
                    val embed = resolveWrapper(button.wrapperUrl, episodeUrl) ?: return@runCatching
                    when {
                        embed.contains("megavid.buzz", true) ->
                            megaVid.getUrl(embed, "$mainUrl/", subtitleCallback, unique, display)
                        embed.contains("anihoshi.tv", true) ->
                            hoshi.getUrl(embed, "$mainUrl/", subtitleCallback, unique, display)
                        embed.contains("megaplay.su", true) ->
                            megaPlaySu.getUrl(embed, "$mainUrl/", subtitleCallback, unique, display)
                        // megaplay.buzz and its mirror vidtube.site share the
                        // same embed shape, api and keys.
                        embed.contains("megaplay.buzz", true) || embed.contains("vidtube.site", true) ->
                            megaPlay.getUrl(embed, "$mainUrl/", subtitleCallback, unique, display)
                        else ->
                            loadExtractor(embed, "$mainUrl/", subtitleCallback, unique)
                    }
                }
            }
        }
        return found
    }
}
