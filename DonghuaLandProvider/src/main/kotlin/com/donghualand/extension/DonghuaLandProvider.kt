package com.donghualand.extension

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import kotlin.math.ln

class DonghuaLandProvider : MainAPI() {
    override var mainUrl = DONGHUA_MAIN
    override var name = "Donghua Land"
    override var lang = "en"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Movie,
    )

    override val getMainPageTimeoutMs = 90_000L
    override val searchTimeoutMs = 30_000L
    override val loadTimeoutMs = 45_000L
    override val loadLinksTimeoutMs = 180_000L

    override val mainPage = mainPageOf(
        "spotlight" to "🎬 Spotlight",
        "trending" to "🔥 Trending Now",
        "new-episodes" to "🆕 New Episodes",
        "ongoing" to "▶ Ongoing",
        "top-rated" to "⭐ Top Rated",
        "most-watched" to "👑 Most Watched",
        "new-releases" to "📅 New Releases",
        "coming-soon" to "⏳ Coming Soon",
        "movies" to "🎞️ Movies",
        "3d" to "🧊 3D Donghua",
        "2d" to "🎨 2D Donghua",
        "genre:Action & Adventure" to "Action & Adventure",
        "genre:Sci-Fi & Fantasy" to "Sci-Fi & Fantasy",
        "genre:Martial Arts" to "Martial Arts",
        "genre:Drama" to "Drama",
        "genre:Historical" to "Historical",
        "genre:Comedy" to "Comedy",
        "genre:Fantasy" to "Fantasy",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val shows = DonghuaApi.catalog().filter { it.visible && it.id.isNotBlank() }
        val data = request.data

        val selected = when {
            data == "spotlight" -> shows
                .filter { it.featured }
                .sortedWith(
                    compareByDescending<ShowDto> { it.ratingValue() }
                        .thenByDescending { it.views7d }
                        .thenByDescending { it.viewCount }
                )

            data == "trending" -> shows
                .sortedWith(
                    compareByDescending<ShowDto> { it.views7d }
                        .thenByDescending { it.viewCount }
                        .thenByDescending { it.ratingValue() }
                )

            data == "new-episodes" -> shows
                .filter { !it.latestPublishAt.isNullOrBlank() }
                .sortedByDescending { it.latestPublishAt.orEmpty() }

            data == "ongoing" -> shows
                .filter { it.status.equals("ongoing", true) }
                .sortedWith(
                    compareByDescending<ShowDto> { it.latestPublishAt.orEmpty() }
                        .thenByDescending { it.ratingValue() }
                )

            data == "top-rated" -> shows
                .sortedWith(
                    compareByDescending<ShowDto> { it.ratingValue() }
                        .thenByDescending { it.viewCount }
                )

            data == "most-watched" -> shows
                .sortedWith(
                    compareByDescending<ShowDto> { it.viewCount }
                        .thenByDescending { it.views7d }
                )

            data == "new-releases" -> shows
                .sortedByDescending { it.releasedAt ?: it.updatedAt.orEmpty() }

            data == "coming-soon" -> shows
                .filter { it.status.equals("upcoming", true) }
                .sortedByDescending { it.releasedAt ?: it.updatedAt.orEmpty() }

            data == "movies" -> shows
                .filter { it.contentType.equals("movie", true) }
                .sortedByDescending { it.releasedAt ?: it.updatedAt.orEmpty() }

            data == "3d" -> shows
                .filter { it.animationStyle.equals("3d", true) }
                .sortedWith(
                    compareByDescending<ShowDto> { it.views7d }
                        .thenByDescending { it.ratingValue() }
                )

            data == "2d" -> shows
                .filter { it.animationStyle.equals("2d", true) }
                .sortedWith(
                    compareByDescending<ShowDto> { it.views7d }
                        .thenByDescending { it.ratingValue() }
                )

            data.startsWith("genre:") -> {
                val genre = data.removePrefix("genre:")
                shows
                    .filter { show -> show.genres.any { it.equals(genre, true) } }
                    .sortedWith(
                        compareByDescending<ShowDto> { it.views7d }
                            .thenByDescending { it.ratingValue() }
                    )
            }

            else -> emptyList()
        }

        val pageSize = 30
        val start = (page - 1).coerceAtLeast(0) * pageSize
        if (start >= selected.size) return newHomePageResponse(request, emptyList(), false)

        val slice = selected.drop(start).take(pageSize)
        val hasNext = selected.size > start + pageSize
        return newHomePageResponse(request, slice.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val text = query.trim()
        if (text.isEmpty()) return newSearchResponseList(emptyList(), false)

        val ranked = rankSearch(
            DonghuaApi.catalog().filter { it.visible },
            text,
        )

        val pageSize = 30
        val start = (page - 1).coerceAtLeast(0) * pageSize
        if (start >= ranked.size) return newSearchResponseList(emptyList(), false)

        val slice = ranked.drop(start).take(pageSize)
        val hasNext = ranked.size > start + pageSize
        return newSearchResponseList(slice.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items?.take(10)

    override suspend fun load(url: String): LoadResponse? {
        val slug = extractSlug(url)
        if (slug.isBlank()) return null

        var catalog = DonghuaApi.catalog()
        var resolved = catalog.firstOrNull { it.id.equals(slug, ignoreCase = true) }
        if (resolved == null) {
            catalog = DonghuaApi.catalog(force = true)
            resolved = catalog.firstOrNull { it.id.equals(slug, ignoreCase = true) }
        }
        val show = resolved ?: return null

        val episodes = try {
            DonghuaApi.episodes(show.id)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            emptyList()
        }

        return newAnimeLoadResponse(show.title, show.id, show.toTvType()) {
            posterUrl = show.posterUrl
            backgroundPosterUrl = show.bannerUrl
            year = parseYear(show.releasedAt) ?: parseYear(show.updatedAt)
            plot = show.description
            tags = show.genres
            score = Score.from10(show.rating)
            showStatus = show.showStatus()
            uniqueUrl = show.id

            val episodeItems = episodes
                .sortedBy { it.number }
                .map { ep ->
                    this@DonghuaLandProvider.newEpisode(
                        url = "${show.id}|${ep.number}",
                        fix = false,
                        initializer = {
                            name = ep.title?.takeIf { it.isNotBlank() }
                                ?: "Episode ${ep.number}"
                            episode = ep.number
                            posterUrl = show.posterUrl
                            normalizeDate(ep.updatedAt)?.let { dateValue ->
                                addDate(dateValue)
                            }
                        },
                    )
                }
            addEpisodes(DubStatus.Subbed, episodeItems)

            recommendations = buildRecommendations(show, catalog)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = data.substringAfterLast('/')
        val slug = payload.substringBefore('|').trim()
        val number = payload.substringAfter('|', "")
            .substringBefore('?')
            .substringBefore('#')
            .toIntOrNull()
            ?: return false
        if (slug.isBlank()) return false

        // A closed bridge port fails instantly, so probing it never delays the
        // original link resolution.
        val dubHealth = DubBridge.is_available()

        val episode = try {
            DonghuaApi.episodes(slug).firstOrNull { it.number == number }
                ?: DonghuaApi.episodes(slug, force = true).firstOrNull { it.number == number }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            null
        } ?: return false

        val servers = episode.servers
            .filter { it.embedUrl.isNotBlank() }
            .ifEmpty {
                listOfNotNull(
                    episode.embedUrl
                        ?.takeIf { it.isNotBlank() }
                        ?.let {
                            ServerDto(
                                name = episode.provider,
                                embedUrl = it,
                                provider = episode.provider,
                            )
                        }
                )
            }
            .distinctBy { it.embedUrl }
        if (servers.isEmpty()) return false

        var emitted = false
        val emitMutex = Mutex()
        val seenLinks = HashSet<String>()
        val seenSubtitles = HashSet<String>()
        val emittedLinks = ArrayList<ExtractorLink>()
        val collectedSubtitles = ArrayList<SubtitleFile>()
        var seriesTitle = slug
        var episodeLabel = episode.title?.takeIf { it.isNotBlank() } ?: "Episode $number"

        coroutineScope {
            // Cached catalogue title for the bridge job label; never delays links.
            val metadata = if (dubHealth) async {
                try {
                    DonghuaApi.catalog().firstOrNull { it.id.equals(slug, ignoreCase = true) }
                        ?.title
                        ?.takeIf { it.isNotBlank() }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    null
                }
            } else null
            servers.map { server ->
                async {
                    val resolved = withTimeoutOrNull(35_000) {
                        try {
                            resolveDonghuaServer(
                                name = server.name,
                                embedUrl = server.embedUrl,
                                provider = server.provider,
                            )
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            logError(t)
                            null
                        }
                    } ?: return@async

                    // Emit as soon as each host answers so the player shows the
                    // first working link instead of waiting for the slowest one.
                    emitMutex.withLock {
                        resolved.links.forEach { link ->
                            if (seenLinks.add(link.url)) {
                                emittedLinks += link
                                callback(link)
                                emitted = true
                            }
                        }
                        resolved.subtitles.forEach { subtitle ->
                            if (seenSubtitles.add(subtitle.url)) {
                                collectedSubtitles += subtitle
                                subtitleCallback(subtitle)
                            }
                        }
                    }
                }
            }.awaitAll()
            if (metadata != null) {
                val resolvedTitle = withTimeoutOrNull(6_000) { metadata.await() }
                if (!resolvedTitle.isNullOrBlank()) seriesTitle = resolvedTitle
            }
        }

        if (emitted && dubHealth) {
            try {
                DubBridge.attach_dub(
                    provider = DubBridge.PROVIDER_DONGHUALAND,
                    profile = "donghua",
                    stable_series_id = slug,
                    series = seriesTitle,
                    episode = episodeLabel,
                    episode_id = number.toString(),
                    preferred_source_language = "zh",
                    links = emittedLinks,
                    subtitles = collectedSubtitles,
                    subtitle_callback = subtitleCallback,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Any bridge failure leaves the original links/subtitles only.
            }
        }

        return emitted
    }

    // -----------------------------------------------------------------------
    // Search ranking
    // -----------------------------------------------------------------------

    private fun rankSearch(shows: List<ShowDto>, query: String): List<ShowDto> {
        val normalized = query.lowercase()
        val tokens = normalized
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        return shows
            .mapNotNull { show ->
                val score = searchScore(show, normalized, tokens)
                if (score <= 0.0) null else show to score
            }
            .sortedWith(
                compareByDescending<Pair<ShowDto, Double>> { it.second }
                    .thenByDescending { it.first.ratingValue() }
                    .thenByDescending { it.first.viewCount }
            )
            .map { it.first }
    }

    private fun searchScore(show: ShowDto, query: String, tokens: List<String>): Double {
        val title = show.title.lowercase()
        val genres = show.genres.joinToString(" ").lowercase()
        val description = show.description.lowercase()

        var relevance = 0.0
        var matchedTokens = 0

        when {
            title == query -> relevance += 1_200.0
            title.startsWith(query) -> relevance += 420.0
            title.contains(query) -> relevance += 220.0
        }

        for (token in tokens) {
            var matched = false
            if (title.contains(token)) {
                relevance += 70.0
                matched = true
            }
            val words = title.split(' ', '-', ':', '[', ']', '(', ')', '/', ',')
            if (words.any { it.startsWith(token) }) {
                relevance += 45.0
                matched = true
            }
            if (genres.contains(token)) {
                relevance += 24.0
                matched = true
            }
            if (description.contains(token)) {
                relevance += 6.0
                matched = true
            }
            if (show.animationStyle.equals(token, true)) {
                relevance += 18.0
                matched = true
            }
            if (matched) matchedTokens++
        }

        if (matchedTokens == 0) return 0.0
        if (matchedTokens == tokens.size) relevance += 100.0

        relevance += show.ratingValue() * 4.0
        relevance += ln(show.viewCount + 1.0) * 3.0
        if (show.featured) relevance += 12.0
        if (show.status.equals("ongoing", true)) relevance += 3.0
        return relevance
    }

    // -----------------------------------------------------------------------
    // Cards, seasons and recommendations
    // -----------------------------------------------------------------------

    private fun ShowDto.toSearchResponse(prefix: String? = null): AnimeSearchResponse =
        newAnimeSearchResponse(
            (prefix ?: "") + title,
            id,
            toTvType(),
            fix = false,
        ) {
            addPoster(this@toSearchResponse.posterUrl)
            year = parseYear(this@toSearchResponse.releasedAt)
                ?: parseYear(this@toSearchResponse.updatedAt)
            score = Score.from10(rating)
            addDubStatus(dubExist = false, subExist = true)
        }

    /**
     * Builds the detail-page recommendation rail:
     *   1. the true next season of this franchise, pinned first,
     *   2. every other season of the franchise,
     *   3. genre/style-similar shows ranked locally.
     *
     * The catalogue uses titles such as "Jade Dynasty S1", "Ling Cage S3" and
     * "The Great Ruler S1 - S2", so the season number is read from the title.
     */
    private fun buildRecommendations(
        show: ShowDto,
        catalog: List<ShowDto>,
    ): List<AnimeSearchResponse> {
        val current = titleSeason(show.title)
        val visible = catalog.filter { it.visible && it.id != show.id }
        val franchise = visible.filter { titleSeason(it.title).base == current.base }

        val nextSeason = franchise
            .filter { titleSeason(it.title).first > current.last }
            .minByOrNull { titleSeason(it.title).first }

        val result = mutableListOf<AnimeSearchResponse>()

        nextSeason?.let {
            result += it.toSearchResponse(prefix = "Next Season · ")
        }

        franchise
            .filter { it.id != nextSeason?.id }
            .sortedBy { titleSeason(it.title).first }
            .forEach { result += it.toSearchResponse() }

        val similar = visible
            .filter { titleSeason(it.title).base != current.base }
            .map { candidate -> candidate to similarityScore(show, candidate) }
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(18)
            .map { it.first.toSearchResponse() }

        result += similar
        return result.distinctBy { it.url }.take(28)
    }

    private fun similarityScore(show: ShowDto, candidate: ShowDto): Double {
        val showGenres = show.genres.map { it.lowercase() }.toSet()
        val candidateGenres = candidate.genres.map { it.lowercase() }.toSet()
        val shared = showGenres.intersect(candidateGenres).size
        if (shared == 0) return 0.0

        var score = shared * 9.0
        if (show.animationStyle.equals(candidate.animationStyle, true)) score += 6.0
        if (show.contentType.equals(candidate.contentType, true)) score += 3.0
        score += candidate.ratingValue().coerceAtLeast(5.0) * 2.0
        score += ln(candidate.viewCount + 1.0) * 1.2
        if (candidate.status.equals("ongoing", true)) score += 2.0
        return score
    }

    private fun extractSlug(url: String): String {
        val raw = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = raw.substringAfterLast('/')
        return runCatching { URLDecoder.decode(last, "UTF-8") }
            .getOrDefault(last)
            .trim()
    }
}

private data class TitleSeason(
    val base: String,
    val first: Int,
    val last: Int,
)

private val SEASON_RANGE = Regex("""(?i)\bS(\d+)\s*[-\u2013\u2014]\s*S(\d+)\b""")
private val SEASON_SINGLE = Regex("""(?i)\bS(\d+)\b""")
private val SEASON_WORD = Regex("""(?i)\bSeason\s*(\d+)\b""")
private val PART_NUMBER = Regex("""(?i)\bPart\s*(\d+)\b""")
private val YEAR_IN_TITLE = Regex("""\s*\((?:19|20)\d{2}\)\s*""")
private val TRAILING_NUMBER = Regex("""\s+(\d{1,2})$""")

private fun titleSeason(rawTitle: String): TitleSeason {
    var text = rawTitle
    var first = 1
    var last = 1
    var explicit = false

    SEASON_RANGE.find(text)?.let { match ->
        first = match.groupValues[1].toIntOrNull() ?: 1
        last = match.groupValues[2].toIntOrNull() ?: first
        text = text.removeRange(match.range)
        explicit = true
    }

    if (!explicit) {
        SEASON_SINGLE.find(text)?.let { match ->
            first = match.groupValues[1].toIntOrNull() ?: 1
            last = first
            text = text.removeRange(match.range)
            explicit = true
        }
    }

    if (!explicit) {
        SEASON_WORD.find(text)?.let { match ->
            first = match.groupValues[1].toIntOrNull() ?: 1
            last = first
            text = text.removeRange(match.range)
            explicit = true
        }
    }

    if (!explicit) {
        PART_NUMBER.find(text)?.let { match ->
            first = match.groupValues[1].toIntOrNull() ?: 1
            last = first
            text = text.removeRange(match.range)
            explicit = true
        }
    }

    var base = normalizeSeasonBase(YEAR_IN_TITLE.replace(text, " "))

    // "Soul Land 2" and "Rakshasa Street 5" have no S marker, but are seasons
    // of the same franchise. Only strip a trailing number when it is followed
    // by a real title, so names such as "100.000 Years..." stay untouched.
    if (!explicit) {
        TRAILING_NUMBER.find(base)?.let { match ->
            val number = match.groupValues[1].toIntOrNull()
            val prefix = base.substring(0, match.range.first)
            if (number != null && number in 2..99 && prefix.length >= 4 &&
                prefix.any { it.isLetter() }
            ) {
                first = number
                last = number
                base = prefix
            }
        }
    }

    return TitleSeason(
        base = base.ifBlank { normalizeSeasonBase(rawTitle) },
        first = first,
        last = last,
    )
}

private fun normalizeSeasonBase(value: String): String =
    value.lowercase()
        .replace("&", " and ")
        .replace(Regex("""[^a-z0-9]+"""), " ")
        .trim()
        .replace(Regex("""\s+"""), " ")
