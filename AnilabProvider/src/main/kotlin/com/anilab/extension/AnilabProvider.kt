package com.anilab.extension

import android.util.LruCache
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

class AnilabProvider : MainAPI() {
    override var mainUrl = "https://anilab2.org"
    override var name = "Anilab"
    override var lang = "en"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Movie,
        TvType.OVA,
        TvType.NSFW,
    )

    override val getMainPageTimeoutMs = 120_000L
    override val searchTimeoutMs = 30_000L
    override val loadTimeoutMs = 45_000L
    override val loadLinksTimeoutMs = 180_000L

    override val mainPage = mainPageOf(
        "section:Spotlight" to "Spotlight",
        "section:Trending" to "Trending",
        "section:Most Popular" to "Most Popular",
        "section:Top Airing" to "Top Airing",
        "section:Most Watched" to "Most Watched",
        "section:Most Favorite" to "Most Favorite",
        "section:Top 10 Today" to "Top 10 Today",
        "section:Top 10 Week" to "Top 10 Week",
        "section:Top 10 Month" to "Top 10 Month",
        "latest" to "Latest Episodes",
        "toprated" to "⭐ Top Rated",
        "airing" to "🔥 Airing Now",
        "genre:1" to "Action",
        "genre:14" to "Romance",
        "genre:4" to "Fantasy",
        "genre:5" to "Comedy",
        "genre:6" to "Sci-Fi",
    )

    private val streamCache = object : LruCache<String, CachedStream>(96) {}
    private val serverCache = object : LruCache<String, CachedServers>(48) {}
    private val episodesCache = object : LruCache<String, CachedEpisodes>(64) {}
    private val seasonsCache = object : LruCache<String, CachedSeasons>(64) {}

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val data = request.data
        return when {
            data == "latest" -> {
                val posts = getPostItems("latest", mapOf("page" to page.toString()))
                val items = posts.amap { it.toSearchResponse() }.filterNotNull()
                newHomePageResponse(request, items, posts.size >= 20)
            }

            data == "toprated" || data == "airing" -> {
                if (page > 1) return newHomePageResponse(request, emptyList(), false)
                val pool = getCuratedPool()
                val selected = when (data) {
                    "toprated" -> pool
                        .filter { it.scoreValue() > 0.0 }
                        .sortedWith(
                            compareByDescending<PostDto> { it.scoreValue() }
                                .thenByDescending { parseYear(it.premiered) ?: 0 }
                        )

                    else -> pool
                        .filter { it.showStatus() == ShowStatus.Ongoing }
                        .sortedByDescending { it.scoreValue() }
                }.take(30)

                newHomePageResponse(request, selected.map { it.toSearchResponse() }, false)
            }

            data.startsWith("genre:") -> {
                val id = data.removePrefix("genre:")
                val posts = getPostItems(
                    "category",
                    mapOf("id" to id, "page" to page.toString())
                )
                val items = posts.amap { it.toSearchResponse() }.filterNotNull()
                newHomePageResponse(request, items, posts.size >= 20)
            }

            data.startsWith("section:") -> {
                if (page > 1) return newHomePageResponse(request, emptyList(), false)
                val name = data.removePrefix("section:")
                val home = getHome()
                val section = home.sections.orEmpty()
                    .firstOrNull { it.name.equals(name, true) }
                    ?: return newHomePageResponse(request, emptyList(), false)

                val items = section.posts.orEmpty()
                    .amap { it.toSearchResponse() }
                    .filterNotNull()
                    .toMutableList()

                if (name.equals("Spotlight", true)) {
                    home.featured?.let { featured ->
                        if (items.none { it.url == featured.id.toString() }) {
                            items.add(0, featured.toSearchResponse())
                        }
                    }
                }
                newHomePageResponse(request, items, false)
            }

            else -> null
        }
    }

    /**
     * Builds the pool used by the "Top Rated" and "Airing Now" rows. The API has
     * no /top endpoint, so rank the home catalogue locally. Metadata comes from
     * the same disk/memory cache as the normal rows, so this does not add many
     * extra requests on a cold start.
     */
    private suspend fun getCuratedPool(): List<PostDto> {
        val home = getHome()
        val ids = LinkedHashSet<Long>()
        home.featured?.id?.takeIf { it > 0 }?.let { ids.add(it) }
        home.sections.orEmpty().forEach { section ->
            section.posts.orEmpty().forEach { item ->
                if (item.id > 0) ids.add(item.id)
            }
        }

        try {
            getPostItems("latest", mapOf("page" to "1"))
                .forEach { item -> if (item.id > 0) ids.add(item.id) }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
        }

        if (ids.isEmpty()) return emptyList()

        return coroutineScope {
            ids.take(120).map { id ->
                async { runCatching { getPost(id) }.getOrNull() }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val posts = getPostItems(
            "search",
            mapOf("query" to query, "page" to page.toString())
        )
        val items = posts.amap { it.toSearchResponse() }.filterNotNull()
        return newSearchResponseList(items, posts.size >= 20)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items?.take(8)

    override suspend fun load(url: String): LoadResponse? {
        // Cloudstream prefixes provider-relative URLs with mainUrl, so take the
        // last id in the URL instead of gluing together every digit (which used
        // to turn anilab2.org/1000003124 into 21000003124).
        val postId = Regex("""\d{9,}""")
            .findAll(url)
            .lastOrNull()
            ?.value
            ?.toLongOrNull()
            ?.toPostId()
            ?: return null

        return coroutineScope {
            val postDeferred = async { getPost(postId) }
            val episodesDeferred = async { getEpisodes(postId) }
            // /seasons is optional; the season links embedded in /post are a
            // perfectly good fallback. Timeout is short so a slow season call
            // cannot delay the whole details page.
            val seasonsDeferred = async {
                withTimeoutOrNull(7_000) {
                    try {
                        getSeasons(postId)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        logError(t)
                        emptyList()
                    }
                }.orEmpty()
            }

            val post = try {
                postDeferred.await()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                throw ErrorLoadingException("Anilab metadata failed: ${t.message}")
            }

            val episodes = try {
                episodesDeferred.await().list.orEmpty()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                throw ErrorLoadingException(
                    "Anilab playback API failed: ${t.message}. " +
                        "If this is HTTP 401, the Kyoto client version is out of date."
                )
            }

            val kyotoSeasons = seasonsDeferred.await()

            newAnimeLoadResponse(post.title, postId.toString(), post.toTvType()) {
                posterUrl = post.poster
                year = parseYear(post.premiered)
                plot = post.overview
                tags = post.genres
                    ?.split(",", "/", "|")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinct()
                score = Score.from10(post.score)
                duration = parseMinutes(post.runtime)
                showStatus = post.showStatus()
                contentRating = post.age
                uniqueUrl = postId.toString()
                // Deliberately leave backgroundPosterUrl null: Cloudstream's
                // tracker layer can then fill it with an AniList cover/banner.

                val isMovie = post.type.equals("movie", true)
                val subbed = mutableListOf<Episode>()
                val dubbed = mutableListOf<Episode>()

                episodes
                    .sortedBy { it.number.toFloatOrNull() ?: Float.MAX_VALUE }
                    .forEach { ep ->
                        val servers = ep.servers.orEmpty()
                        val noServerInfo = servers.isEmpty()
                        val hasSub = noServerInfo || servers.any { it.isSubTrack() }
                        val hasDub = noServerInfo || servers.any { it.isDubTrack() }

                        val baseName = ep.name?.takeIf { it.isNotBlank() }
                            ?: if (isMovie) post.title else "Episode ${ep.number}"
                        val epName = if (ep.filler &&
                            !baseName.contains("filler", ignoreCase = true)
                        ) {
                            "$baseName (Filler)"
                        } else {
                            baseName
                        }
                        val epNum = ep.number.toFloatOrNull()?.toInt()

                        if (hasSub) {
                            subbed += newEpisode(
                                url = "$postId|${ep.id}|sub",
                                fix = false,
                                initializer = {
                                    name = epName
                                    episode = epNum
                                    posterUrl = ep.image ?: post.poster
                                    description = ep.description
                                        ?: if (isMovie) post.overview else null
                                    // Cloudstream's episode UI multiplies runTime by 60,
                                    // so Episode.runTime is minutes despite the KDoc.
                                    runTime = parseMinutes(ep.runtime)
                                    score = Score.from10(ep.score)
                                    normalizeDate(ep.date)?.let { dateValue ->
                                        addDate(dateValue)
                                    }
                                }
                            )
                        }
                        if (hasDub) {
                            dubbed += newEpisode(
                                url = "$postId|${ep.id}|dub",
                                fix = false,
                                initializer = {
                                    name = epName
                                    episode = epNum
                                    posterUrl = ep.image ?: post.poster
                                    description = ep.description
                                        ?: if (isMovie) post.overview else null
                                    runTime = parseMinutes(ep.runtime)
                                    score = Score.from10(ep.score)
                                    normalizeDate(ep.date)?.let { dateValue ->
                                        addDate(dateValue)
                                    }
                                }
                            )
                        }
                    }

                addEpisodes(DubStatus.Subbed, subbed)
                addEpisodes(DubStatus.Dubbed, dubbed)

                // Season links from /seasons (real titles when available) and
                // the ones embedded in /post (always available, with explicit
                // Sequel/Prequel relation labels) are merged per id so ranking
                // sees both sources while display keeps the nicer title/poster.
                val seasonCandidates = mergeSeasonRefs(
                    postId = postId,
                    kyotoSeasons = kyotoSeasons,
                    postSeasons = post.seasons.orEmpty(),
                )

                val rankedSeasons = rankSeasons(post, seasonCandidates)
                val seasonRecommendations = rankedSeasons.mapIndexed { index, ranked ->
                    ranked.season.toRecommendation(
                        baseTitle = post.title,
                        nextSeason = index == 0 && ranked.rank >= 40,
                    )
                }

                // Similar/related entries only contain id + poster, so they need
                // one metadata call each. Cap the work and the wait: a slow API
                // must never hold the details page hostage.
                val extraRecommendations = withTimeoutOrNull(6_500) {
                    coroutineScope {
                        val similarDeferred = async {
                            post.similar.orEmpty().take(10).amap { item ->
                                enrichRecommendation(item.id)
                            }.filterNotNull()
                        }
                        val relatedDeferred = async {
                            post.related.orEmpty().take(6).amap { item ->
                                enrichRecommendation(item.id)
                            }.filterNotNull()
                        }
                        similarDeferred.await() + relatedDeferred.await()
                    }
                }.orEmpty()

                recommendations = (seasonRecommendations + extraRecommendations)
                    .distinctBy { it.url }
                    .take(24)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        if (parts.size != 3) return false
        val (postId, episodeId, mode) = parts

        // AI dub is offered on original-audio (SUB) entries only: DUB entries
        // already carry an official English audio track. A closed bridge port
        // fails instantly, so this probe adds no visible delay.
        val dubHealth = mode == "sub" && DubBridge.is_available()

        val servers = getServers(postId, episodeId)
        val filtered = servers
            .filter { it.id.isNotBlank() }
            .filter { if (mode == "dub") it.isDubTrack() else it.isSubTrack() }
            .sortedBy { it.priority(mode) }
        if (filtered.isEmpty()) return false

        var emitted = false
        val emitMutex = Mutex()
        val seenLinks = HashSet<String>()
        val seenSubs = HashSet<String>()
        val emittedLinks = ArrayList<ExtractorLink>()
        val collectedSubtitles = ArrayList<SubtitleFile>()
        var seriesTitle = "Anilab $postId"
        var episodeLabel = "Episode $episodeId"

        coroutineScope {
            // Cached metadata for the bridge job label; never delays links.
            val metadata = if (dubHealth) async {
                val title = try {
                    postId.toLongOrNull()?.let { getPost(it).title }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    null
                }
                val label = try {
                    postId.toLongOrNull()?.let { pid ->
                        getEpisodes(pid).list.orEmpty()
                            .firstOrNull { it.id == episodeId }
                            ?.let { ep ->
                                ep.name?.takeIf { it.isNotBlank() } ?: "Episode ${ep.number}"
                            }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    null
                }
                (title?.takeIf { it.isNotBlank() } ?: "Anilab $postId") to
                    (label?.takeIf { it.isNotBlank() } ?: "Episode $episodeId")
            } else null
            filtered.map { server ->
                async {
                    // Bound each server so one dead host cannot keep the player's
                    // loading state alive after the working links are already shown.
                    val resolved = withTimeoutOrNull(25_000) {
                        resolveServer(postId, episodeId, server, mode)
                    } ?: return@async
                    // Emit as each server finishes instead of waiting for the
                    // slowest one. Users see the first playable link much sooner.
                    emitMutex.withLock {
                        resolved.first.forEach { link ->
                            if (seenLinks.add(link.url)) {
                                emittedLinks += link
                                callback(link)
                                emitted = true
                            }
                        }
                        resolved.second.forEach { subtitle ->
                            if (seenSubs.add(subtitle.url)) {
                                collectedSubtitles += subtitle
                                subtitleCallback(subtitle)
                            }
                        }
                    }
                }
            }.awaitAll()
            if (metadata != null) {
                val resolvedMetadata = withTimeoutOrNull(6_000) { metadata.await() }
                if (resolvedMetadata != null) {
                    seriesTitle = resolvedMetadata.first
                    episodeLabel = resolvedMetadata.second
                }
            }
        }

        if (emitted && dubHealth) {
            try {
                DubBridge.attach_dub(
                    provider = DubBridge.PROVIDER_ANILAB,
                    profile = "anime",
                    stable_series_id = postId,
                    series = seriesTitle,
                    episode = episodeLabel,
                    episode_id = episodeId,
                    preferred_source_language = "ja",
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

    private suspend fun getEpisodes(postId: Long): EpisodesDto {
        val key = postId.toString()
        val now = System.currentTimeMillis()
        episodesCache.get(key)?.takeIf { now - it.at < 2 * 60_000 }?.let { return it.value }

        val parsed = parseEpisodes(kyotoPost("/episodes", mapOf("id" to key)))
        episodesCache.put(key, CachedEpisodes(parsed, now))
        return parsed
    }

    private suspend fun getSeasons(postId: Long): List<SeasonRefDto> {
        val key = postId.toString()
        val now = System.currentTimeMillis()
        seasonsCache.get(key)?.takeIf { now - it.at < 10 * 60_000 }?.let { return it.value }

        val parsed = parseSeasons(kyotoPost("/seasons", mapOf("id" to key))).list.orEmpty()
        seasonsCache.put(key, CachedSeasons(parsed, now))
        return parsed
    }

    private suspend fun getServers(postId: String, episodeId: String): List<ServerDto> {
        val key = "$postId|$episodeId"
        val now = System.currentTimeMillis()
        serverCache.get(key)?.takeIf { now - it.at < 3 * 60_000 }?.let { return it.list }

        val list = parseServers(
            kyotoPost("/servers", mapOf("id" to postId, "episode" to episodeId))
        ).distinctBy { it.id }
        serverCache.put(key, CachedServers(list, now))
        return list
    }

    private suspend fun getStream(
        postId: String,
        episodeId: String,
        serverId: String
    ): StreamDto {
        val key = "$postId|$episodeId|$serverId"
        val now = System.currentTimeMillis()
        streamCache.get(key)?.takeIf { now - it.at < 2 * 60_000 }?.let { return it.stream }

        val stream = parseStream(
            kyotoPost("/stream", mapOf("id" to postId, "server" to serverId))
        )
        streamCache.put(key, CachedStream(stream, now))
        return stream
    }

    private suspend fun resolveServer(
        postId: String,
        episodeId: String,
        server: ServerDto,
        mode: String
    ): Pair<List<ExtractorLink>, List<SubtitleFile>>? {
        val stream = try {
            getStream(postId, episodeId, server.id)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logError(t)
            return null
        }

        val link = stream.link?.takeIf { it.isNotBlank() } ?: return null
        val headers = mapOf(
            "Referer" to "$mainUrl/",
            "User-Agent" to USER_AGENT,
        )
        val label = buildString {
            append(if (mode == "dub") "DUB" else "SUB")
            append(" · ").append(server.languageLabel())
            val serverName = server.name?.trim().orEmpty()
            if (serverName.isNotEmpty() &&
                !serverName.equals(server.languageLabel(), ignoreCase = true)
            ) {
                append(" · ").append(serverName)
            }
        }

        val links = if (link.contains(".m3u8", ignoreCase = true)) {
            runCatching {
                M3u8Helper.generateM3u8(
                    source = name,
                    streamUrl = link,
                    referer = "$mainUrl/",
                    headers = headers,
                    name = label,
                )
            }.getOrElse {
                emptyList()
            }.ifEmpty {
                listOf(
                    newExtractorLink(name, label, link, ExtractorLinkType.M3U8) {
                        referer = "$mainUrl/"
                        this.headers = headers
                        quality = getQualityFromName(server.name)
                    }
                )
            }
        } else {
            listOf(
                newExtractorLink(name, label, link, ExtractorLinkType.VIDEO) {
                    referer = "$mainUrl/"
                    this.headers = headers
                    quality = getQualityFromName(server.name)
                }
            )
        }

        val subs = stream.subtitles.orEmpty().mapNotNull { sub ->
            val raw = sub.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val subLang = sub.lang.orEmpty()
            if (subLang.equals("OFF", true)) return@mapNotNull null

            val file = when {
                raw.startsWith("http", ignoreCase = true) -> raw
                raw.startsWith("//") -> "https:$raw"
                else -> "https://api.kyotoplayer.com/${raw.trimStart('/')}"
            }
            val language = sub.label?.takeIf { it.isNotBlank() }
                ?: langName(subLang).ifBlank { "Unknown" }

            newSubtitleFile(lang = language, url = file) {
                this.headers = headers
            }
        }.distinctBy { it.url }

        return links.distinctBy { it.url } to subs
    }

    private suspend fun PostItemDto.toSearchResponse(): SearchResponse? = try {
        getPost(id).toSearchResponse()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        logError(t)
        null
    }

    private suspend fun enrichRecommendation(id: Long): AnimeSearchResponse? = try {
        getPost(id).toSearchResponse()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        logError(t)
        null
    }

    private fun PostDto.toSearchResponse(): AnimeSearchResponse =
        newAnimeSearchResponse(title, id.toString(), toTvType(), fix = false) {
            addPoster(poster)
            year = parseYear(premiered)
            score = Score.from10(this@toSearchResponse.score)
            // The catalogue is overwhelmingly dual-audio. Mark both so the
            // dub/sub filter does not hide valid results; the detail page proves it.
            addDubStatus(dubExist = true, subExist = true)
        }

    private fun SeasonRefDto.toRecommendation(
        baseTitle: String,
        nextSeason: Boolean
    ): AnimeSearchResponse {
        val rawTitle = title?.trim().orEmpty()
        val displayTitle = when {
            rawTitle.isBlank() -> baseTitle
            rawTitle.lowercase() in GENERIC_SEASON_TITLES ->
                "$baseTitle · ${rawTitle.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase() else it.toString()
                }}"

            else -> rawTitle
        }
        return newAnimeSearchResponse(
            if (nextSeason) "Next Season · $displayTitle" else displayTitle,
            id.toString(),
            toTvType(),
            fix = false,
        ) {
            addPoster(poster)
            year = parseYear(premiered)
            score = Score.from10(this@toRecommendation.score)
            addDubStatus(dubExist = true, subExist = true)
        }
    }

    private fun mergeSeasonRefs(
        postId: Long,
        kyotoSeasons: List<SeasonRefDto>,
        postSeasons: List<SeasonRefDto>,
    ): List<SeasonCandidate> {
        val grouped = LinkedHashMap<Long, MutableList<SeasonRefDto>>()
        (kyotoSeasons + postSeasons).forEach { season ->
            if (season.id > 0 && season.id != postId) {
                grouped.getOrPut(season.id) { mutableListOf() }.add(season)
            }
        }

        return grouped.map { (id, refs) ->
            // Kyoto usually has the real season title/poster; /post has the
            // relation label ("Sequel", "Prequel", ...). Keep the best title
            // for display and every label for ranking.
            val titles = refs.mapNotNull { ref ->
                ref.title?.trim()?.takeIf { it.isNotEmpty() }
            }.distinct()
            val kyotoTitle = kyotoSeasons.firstOrNull { it.id == id }
                ?.title?.trim()?.takeIf { it.isNotEmpty() }
            val postTitle = postSeasons.firstOrNull { it.id == id }
                ?.title?.trim()?.takeIf { it.isNotEmpty() }
            val displayTitle = kyotoTitle?.takeIf { it.lowercase() !in GENERIC_SEASON_TITLES }
                ?: postTitle?.takeIf { it.lowercase() !in GENERIC_SEASON_TITLES }
                ?: kyotoTitle
                ?: postTitle
                ?: titles.firstOrNull()

            val merged = SeasonRefDto(
                id = id,
                title = displayTitle,
                poster = refs.firstNotNullOfOrNull {
                    it.poster?.takeIf { poster -> poster.isNotBlank() }
                },
                number = refs.firstNotNullOfOrNull { it.number },
                type = refs.firstNotNullOfOrNull {
                    it.type?.takeIf { type -> type.isNotBlank() }
                },
                score = refs.firstNotNullOfOrNull {
                    it.score?.takeIf { score -> score.isNotBlank() }
                },
                premiered = refs.firstNotNullOfOrNull {
                    it.premiered?.takeIf { premiered -> premiered.isNotBlank() }
                },
            )
            SeasonCandidate(merged, titles)
        }
    }

    private fun rankSeasons(
        post: PostDto,
        seasons: List<SeasonCandidate>
    ): List<RankedSeason> {
        val currentYear = parseYear(post.premiered)
        val currentNumber = parseSeasonNumber(post.title) ?: 1

        return seasons.asSequence()
            .filter { it.season.id > 0 && it.season.id != post.id }
            .map { candidate ->
                val season = candidate.season
                val labels = candidate.labels.map { it.lowercase() }
                val year = parseYear(season.premiered)
                val number = season.number?.toInt() ?: parseSeasonNumber(season.title)

                var relationRank = 0
                for (label in labels) {
                    when {
                        label.contains("sequel") || label.contains("next season") ->
                            relationRank = maxOf(relationRank, 100)

                        label.contains("prequel") ->
                            relationRank = minOf(relationRank, -80)

                        label.contains("recap") ||
                            label.contains("summary") ||
                            label.contains("compilation") ||
                            label.contains("full story") ->
                            relationRank = minOf(relationRank, -60)

                        label.contains("spin-off") ||
                            label.contains("side story") ||
                            label.contains("alternative") ->
                            relationRank = minOf(relationRank, -15)
                    }
                }

                var rank = relationRank
                if (number != null) {
                    rank += ((number - currentNumber) * 40).coerceIn(-100, 120)
                }
                if (year != null && currentYear != null) {
                    rank += ((year - currentYear) * 12).coerceIn(-72, 96)
                }
                RankedSeason(rank, season)
            }
            .sortedByDescending { it.rank }
            .toList()
    }
}

private fun PostDto.scoreValue(): Double = score?.toDoubleOrNull() ?: 0.0

private fun PostDto.showStatus(): ShowStatus? {
    val value = status?.trim().orEmpty()
    if (value.isEmpty()) return null
    return when {
        value.contains("finished", true) || value.contains("completed", true) ->
            ShowStatus.Completed

        value.contains("not yet", true) || value.contains("upcoming", true) ->
            null

        value.contains("air", true) -> ShowStatus.Ongoing
        else -> null
    }
}

private data class SeasonCandidate(
    val season: SeasonRefDto,
    val labels: List<String>,
)

private data class RankedSeason(
    val rank: Int,
    val season: SeasonRefDto,
)

private data class CachedStream(
    val stream: StreamDto,
    val at: Long,
)

private data class CachedServers(
    val list: List<ServerDto>,
    val at: Long,
)

private data class CachedEpisodes(
    val value: EpisodesDto,
    val at: Long,
)

private data class CachedSeasons(
    val value: List<SeasonRefDto>,
    val at: Long,
)

private val GENERIC_SEASON_TITLES = setOf(
    "sequel",
    "prequel",
    "full story",
    "alternative",
    "spin-off",
    "side story",
    "summary",
    "recap",
    "compilation",
    "special",
    "ova",
    "movie",
    "season",
    "part",
)

private val DUB_LANGS = setOf(
    "eng", "hin", "tam", "tel", "mal", "ben",
    "spa", "por", "fre", "fra", "ger", "deu",
    "ita", "rus", "ara", "tha", "vie",
)

private fun ServerDto.langCode(): String =
    id.substringAfterLast('/').lowercase()

private fun ServerDto.isSubTrack(): Boolean {
    val language = lang?.trim().orEmpty()
    return when {
        language.equals("sub", true) || language.equals("subbed", true) -> true
        language.equals("dub", true) || language.equals("dubbed", true) -> false
        language.contains("japanese", true) || language.contains("jpn", true) -> true
        language.contains("english", true) || language.contains("eng", true) -> false
        else -> langCode() == "jpn" || langCode() == "japanese"
    }
}

private fun ServerDto.isDubTrack(): Boolean = !isSubTrack()

private fun ServerDto.priority(mode: String): Int {
    val code = langCode()
    val preferred = if (mode == "dub") {
        lang.equals("dub", true) || code in DUB_LANGS
    } else {
        lang.equals("sub", true) || code == "jpn" || code == "japanese"
    }
    return if (preferred) 0 else 1
}

private fun ServerDto.languageLabel(): String {
    val direct = lang?.trim().orEmpty()
    if (direct.length > 3 &&
        !direct.equals("sub", true) &&
        !direct.equals("dub", true)
    ) {
        return direct.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase() else it.toString()
        }
    }
    return langName(direct).ifBlank {
        langName(langCode()).ifBlank { "Unknown" }
    }
}

private fun langName(code: String?): String = when (code?.lowercase()) {
    "jpn", "ja", "japanese" -> "Japanese"
    "eng", "en", "english" -> "English"
    "chi", "zh", "chinese" -> "Chinese"
    "kor", "ko", "korean" -> "Korean"
    "hin", "hi", "hindi" -> "Hindi"
    "tam", "ta", "tamil" -> "Tamil"
    "tel", "te", "telugu" -> "Telugu"
    "mal", "ml", "malayalam" -> "Malayalam"
    "ben", "bn", "bengali" -> "Bengali"
    "spa", "es", "spanish" -> "Spanish"
    "por", "pt", "portuguese" -> "Portuguese"
    "fre", "fra", "fr", "french" -> "French"
    "ger", "deu", "de", "german" -> "German"
    "ita", "it", "italian" -> "Italian"
    "rus", "ru", "russian" -> "Russian"
    "ara", "ar", "arabic" -> "Arabic"
    "tha", "th", "thai" -> "Thai"
    "vie", "vi", "vietnamese" -> "Vietnamese"
    else -> ""
}
