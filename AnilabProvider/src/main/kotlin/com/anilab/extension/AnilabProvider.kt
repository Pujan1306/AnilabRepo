package com.anilab.extension

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.*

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
        "section:Most Watched" to "Most Watched",
        "section:Top Airing" to "Top Airing",
        "section:Most Favorite" to "Most Favorite",
        "section:Top 10 Today" to "Top 10 Today",
        "latest" to "Latest Episodes",
        "genre:1" to "Action",
        "genre:14" to "Romance",
        "genre:4" to "Fantasy",
        "genre:5" to "Comedy",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val data = request.data
        return when {
            data == "latest" -> {
                val posts = getPostItems("latest", mapOf("page" to page.toString()))
                val items = posts.amap { it.toSearchResponse() }.filterNotNull()
                newHomePageResponse(request, items, posts.size >= 20)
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
        val post = getPost(postId)

        val episodesDto = try {
            parseEpisodes(kyotoPost("/episodes", mapOf("id" to postId.toString())))
        } catch (t: Throwable) {
            throw ErrorLoadingException(
                "Anilab playback API failed: ${t.message}. " +
                    "If this is HTTP 401, the Kyoto client version is out of date."
            )
        }

        // /seasons is a Kyoto endpoint and returns real titles/types. If it is
        // unreachable, fall back to the season links embedded in /post.
        val seasons = runCatching {
            parseSeasons(kyotoPost("/seasons", mapOf("id" to postId.toString()))).list.orEmpty()
        }.getOrNull().orEmpty()

        return newAnimeLoadResponse(post.title, postId.toString(), post.toTvType()) {
            posterUrl = post.poster
            year = post.premiered?.takeLast(4)?.toIntOrNull()
            plot = post.overview
            tags = post.genres?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            score = Score.from10(post.score)
            duration = post.runtime?.filter { it.isDigit() }?.toIntOrNull()
            showStatus = when (post.status?.lowercase()) {
                "currently airing" -> ShowStatus.Ongoing
                "finished airing" -> ShowStatus.Completed
                else -> null
            }
            contentRating = post.age
            backgroundPosterUrl = post.poster

            val subbed = mutableListOf<Episode>()
            val dubbed = mutableListOf<Episode>()

            episodesDto.list.orEmpty()
                .sortedBy { it.number.toFloatOrNull() ?: 0f }
                .forEach { ep ->
                    val servers = ep.servers.orEmpty()
                    val noServerInfo = servers.isEmpty()
                    val hasSub = noServerInfo || servers.any { it.isSubTrack() }
                    val hasDub = noServerInfo || servers.any { it.isDubTrack() }

                    val epName = buildString {
                        append(
                            ep.name?.takeIf { it.isNotBlank() }
                                ?: "Episode ${ep.number}"
                        )
                        if (ep.filler) append(" (Filler)")
                    }
                    val epNum = ep.number.toFloatOrNull()?.toInt()

                    if (hasSub) {
                        subbed += newEpisode(
                            url = "$postId|${ep.id}|sub",
                            fix = false,
                            initializer = {
                                name = epName
                                episode = epNum
                                posterUrl = post.poster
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
                                posterUrl = post.poster
                            }
                        )
                    }
                }

            addEpisodes(DubStatus.Subbed, subbed)
            addEpisodes(DubStatus.Dubbed, dubbed)

            val recs = mutableListOf<SearchResponse>()
            if (seasons.isNotEmpty()) {
                seasons.filter { it.id != postId }.forEach { recs += it.toSearchResponse() }
            } else {
                post.seasons.orEmpty().take(8).amap { s ->
                    runCatching { getPost(s.id).toSearchResponse() }.getOrNull()
                }.filterNotNull().forEach { recs += it }
            }
            post.similar.orEmpty().take(12).amap { item ->
                runCatching { getPost(item.id).toSearchResponse() }.getOrNull()
            }.filterNotNull().forEach { recs += it }

            recommendations = recs.distinctBy { it.url }.take(20)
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

        val servers = parseServers(
            kyotoPost("/servers", mapOf("id" to postId, "episode" to episodeId))
        ).distinctBy { it.id }

        val filtered = servers.filter {
            if (mode == "dub") it.isDubTrack() else it.isSubTrack()
        }
        if (filtered.isEmpty()) return false

        val results = filtered.amap { server ->
            val stream = try {
                parseStream(
                    kyotoPost("/stream", mapOf("id" to postId, "server" to server.id))
                )
            } catch (t: Throwable) {
                logError(t)
                return@amap null
            }

            val link = stream.link?.takeIf { it.isNotBlank() } ?: return@amap null
            val label = buildString {
                append(if (mode == "dub") "DUB" else "SUB")
                append(" - ").append(langName(server.langCode()))
            }
            val headers = mapOf(
                "Referer" to "$mainUrl/",
                "User-Agent" to USER_AGENT,
            )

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
                    listOf(
                        newExtractorLink(name, label, link, ExtractorLinkType.M3U8) {
                            referer = "$mainUrl/"
                            this.headers = headers
                        }
                    )
                }
            } else {
                listOf(
                    newExtractorLink(name, label, link, ExtractorLinkType.VIDEO) {
                        referer = "$mainUrl/"
                        this.headers = headers
                    }
                )
            }

            val subs = stream.subtitles.orEmpty().mapNotNull { sub ->
                val raw = sub.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (sub.lang.equals("OFF", true)) return@mapNotNull null
                val file = if (raw.startsWith("http", true)) {
                    raw
                } else {
                    "https://api.kyotoplayer.com/${raw.trimStart('/')}"
                }
                newSubtitleFile(
                    lang = sub.label ?: sub.lang ?: "Unknown",
                    url = file,
                ) {
                    this.headers = mapOf(
                        "Referer" to "$mainUrl/",
                        "User-Agent" to USER_AGENT,
                    )
                }
            }

            links to subs
        }.filterNotNull()

        var emitted = false
        results.forEach { (links, subs) ->
            links.forEach { callback(it); emitted = true }
            subs.forEach { subtitleCallback(it) }
        }
        return emitted
    }

    private suspend fun PostItemDto.toSearchResponse(): SearchResponse? = try {
        getPost(id).toSearchResponse()
    } catch (t: Throwable) {
        logError(t)
        null
    }

    private fun PostDto.toSearchResponse(): AnimeSearchResponse =
        newAnimeSearchResponse(title, id.toString(), toTvType(), fix = false) {
            addPoster(poster)
            year = premiered?.takeLast(4)?.toIntOrNull()
            score = Score.from10(this@toSearchResponse.score)
            // The catalogue is overwhelmingly dual-audio. Mark both so the
            // dub/sub filter does not hide valid results; the detail page proves it.
            addDubStatus(dubExist = true, subExist = true)
        }

    private fun SeasonRefDto.toSearchResponse(): AnimeSearchResponse =
        newAnimeSearchResponse(
            title ?: "Season $id",
            id.toString(),
            toTvType(),
            fix = false
        ) {
            addPoster(poster)
            year = premiered?.takeLast(4)?.toIntOrNull()
            score = Score.from10(this@toSearchResponse.score)
        }
}

private fun ServerDto.langCode(): String =
    id.substringAfterLast('/').lowercase()

private fun ServerDto.isSubTrack(): Boolean = when {
    lang.equals("sub", true) -> true
    lang.equals("dub", true) -> false
    else -> langCode() == "jpn"
}

private fun ServerDto.isDubTrack(): Boolean = !isSubTrack()

private fun langName(code: String): String = when (code) {
    "jpn" -> "Japanese"
    "eng" -> "English"
    "chi" -> "Chinese"
    "kor" -> "Korean"
    "hin" -> "Hindi"
    "tam" -> "Tamil"
    "tel" -> "Telugu"
    "mal" -> "Malayalam"
    "ben" -> "Bengali"
    "spa" -> "Spanish"
    "por" -> "Portuguese"
    "fre", "fra" -> "French"
    "ger", "deu" -> "German"
    "ita" -> "Italian"
    "rus" -> "Russian"
    "ara" -> "Arabic"
    "tha" -> "Thai"
    "vie" -> "Vietnamese"
    else -> code.uppercase()
}
