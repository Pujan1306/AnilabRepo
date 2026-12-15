package com.anilab.extension

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper

/*
 * The Anilab API is loosely typed: some numeric fields appear as numbers on one
 * endpoint and as strings on another. Parse the JSON tree manually instead of
 * relying on Jackson's Kotlin reflection, which also keeps the plugin working
 * regardless of the Kotlin metadata version the Cloudstream app ships.
 *
 * The Kyoto endpoints are not publicly documented, so field names are read
 * through small aliases. That keeps the plugin working if the backend renames
 * e.g. "list" to "episodes" or "file" to "url" without a client update.
 */

/*
 * Some catalogue endpoints return ids with a "2" prefix (for example
 * 21000004511 for post 1000004511). The website strips that prefix before
 * calling /post, so do the same here.
 */
internal fun Long.toPostId(): Long =
    if (this in 20_000_000_000L until 30_000_000_000L) {
        this - 20_000_000_000L
    } else {
        this
    }

internal fun parseHome(node: JsonNode): HomeDto = HomeDto(
    featured = node.obj("featured")?.toPostDto(),
    sections = node.firstArray("sections").map { it.toSectionDto() },
)

private fun JsonNode.toSectionDto(): SectionDto = SectionDto(
    name = firstText("name", "title").orEmpty(),
    posts = firstArray("posts", "items").map { it.toPostItemDto() },
)

internal fun parsePostList(node: JsonNode): List<PostItemDto> =
    node.firstArray("posts", "list", "items").map { it.toPostItemDto() }

internal fun parsePost(node: JsonNode): PostDto = node.toPostDto()

private fun JsonNode.toPostDto(): PostDto = PostDto(
    id = (firstLong("id", "post_id", "postId") ?: 0L).toPostId(),
    type = firstText("type", "tv_type"),
    title = firstText("title", "name").orEmpty(),
    poster = firstText("poster", "image"),
    overview = firstText("overview", "description", "synopsis"),
    status = firstText("status"),
    runtime = firstText("runtime", "duration"),
    premiered = firstText("premiered", "year", "aired"),
    age = firstText("age", "content_rating"),
    score = firstText("score", "rating"),
    genres = firstText("genres") ?: firstArray("genres", "tags")
        .mapNotNull { it.asText().takeIf { text -> text.isNotBlank() } }
        .joinToString(", "),
    seasons = firstArray("seasons").map { it.toSeasonRefDto() },
    related = firstArray("related").map { it.toPostItemDto() },
    similar = firstArray("similar", "recommendations").map { it.toPostItemDto() },
)

private fun JsonNode.toPostItemDto(): PostItemDto = PostItemDto(
    id = (firstLong("id", "post_id", "postId") ?: 0L).toPostId(),
    poster = firstText("poster", "image"),
    age = firstText("age"),
)

private fun JsonNode.toSeasonRefDto(): SeasonRefDto = SeasonRefDto(
    id = (firstLong("id", "post_id", "postId") ?: 0L).toPostId(),
    title = firstText("title", "name"),
    poster = firstText("poster", "image"),
    number = firstDouble("number", "season", "season_number"),
    type = firstText("type", "tv_type"),
    score = firstText("score", "rating"),
    premiered = firstText("premiered", "year", "air_date", "aired"),
)

internal fun parseEpisodes(node: JsonNode): EpisodesDto = EpisodesDto(
    list = node.firstArray("list", "episodes", "items").map { it.toEpisodeDto() },
)

private fun JsonNode.toEpisodeDto(): EpisodeDto = EpisodeDto(
    id = firstText("id", "episode_id", "episodeId").orEmpty(),
    name = firstText("name", "title", "episode_name"),
    number = firstText("number", "episode", "episode_number") ?: "0",
    filler = firstBoolean("filler", "is_filler", "isFiller") ?: false,
    description = firstText("description", "overview", "synopsis"),
    date = firstText("date", "aired", "air_date", "airDate", "release_date", "released"),
    image = firstText("image", "thumbnail", "poster", "still"),
    runtime = firstText("runtime", "duration"),
    score = firstText("score", "rating"),
    servers = firstArray("servers", "links", "sources").map { it.toServerDto() },
)

internal fun parseSeasons(node: JsonNode): SeasonsDto = SeasonsDto(
    list = node.firstArray("list", "seasons", "items").map { it.toSeasonRefDto() },
)

internal fun parseServers(node: JsonNode): List<ServerDto> =
    node.firstArray("list", "servers", "items").map { it.toServerDto() }

private fun JsonNode.toServerDto(): ServerDto = ServerDto(
    id = firstText("id", "server_id", "serverId", "hash").orEmpty(),
    lang = firstText("lang", "language", "audio"),
    name = firstText("name", "server", "label", "quality"),
)

internal fun parseStream(node: JsonNode): StreamDto = StreamDto(
    link = node.firstText("link", "url", "file", "stream"),
    subtitles = node.firstArray("subtitles", "tracks", "captions").map { it.toSubtitleDto() },
)

private fun JsonNode.toSubtitleDto(): SubtitleDto = SubtitleDto(
    file = firstText("file", "url", "src"),
    label = firstText("label", "name", "title"),
    lang = firstText("lang", "language", "srclang"),
)

/**
 * Extracts a four digit year from values such as "Winter 2019" or
 * "2019-04-06".
 */
internal fun parseYear(value: String?): Int? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    return Regex("""(19|20)\d{2}""").find(text)?.value?.toIntOrNull()
}

/**
 * Turns "24m", "1h 30m", "1:30" or a raw minutes value into minutes.
 * Raw values above 600 are assumed to be seconds and converted.
 */
internal fun parseMinutes(value: String?): Int? {
    val text = value?.trim()?.lowercase().orEmpty()
    if (text.isEmpty()) return null

    val clock = Regex("""^(\d{1,2}):(\d{2})$""").find(text)
    if (clock != null) {
        val hours = clock.groupValues[1].toIntOrNull() ?: return null
        val minutes = clock.groupValues[2].toIntOrNull() ?: return null
        return (hours * 60 + minutes).takeIf { it > 0 }
    }

    val hours = Regex("""(\d+(?:\.\d+)?)\s*h""")
        .find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
    val minutes = Regex("""(\d+)\s*m""")
        .find(text)?.groupValues?.get(1)?.toIntOrNull()
    if (hours > 0.0 || minutes != null) {
        return ((hours * 60).toInt() + (minutes ?: 0)).takeIf { it > 0 }
    }

    val digits = text.toIntOrNull()
        ?: text.filter { it.isDigit() }.toIntOrNull()
        ?: return null
    val normalized = if (digits > 600) digits / 60 else digits
    return normalized.takeIf { it > 0 }
}

/**
 * Cloudstream's addDate() accepts ISO-8601 or "yyyy-MM-dd". Kyoto responses
 * may include a time component or extra text, so extract a valid calendar date
 * first instead of letting addDate() log a parse failure for every episode.
 */
internal fun normalizeDate(value: String?): String? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    val match = Regex("""((?:19|20)\d{2})-(\d{2})-(\d{2})""").find(text)
        ?: return null
    val month = match.groupValues[2].toIntOrNull() ?: return null
    val day = match.groupValues[3].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..31) return null
    return match.value
}

/**
 * Reads "Season 2", "2nd Season", "Part 2" and similar labels. Used only for
 * ordering season recommendations, so returning null is safe.
 */
internal fun parseSeasonNumber(value: String?): Int? {
    val text = value?.lowercase().orEmpty()
    if (text.isBlank()) return null

    Regex("""season\s*(\d+)""").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    Regex("""(\d+)(?:st|nd|rd|th)\s*season""").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    Regex("""\bpart\s*(\d+)""").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

    return when {
        text.contains("second season") -> 2
        text.contains("third season") -> 3
        text.contains("fourth season") -> 4
        else -> null
    }
}

private fun JsonNode.firstText(vararg fields: String): String? {
    for (field in fields) {
        val node = get(field)?.takeIf { !it.isNull } ?: continue
        val value = node.asText().trim()
        if (value.isNotEmpty()) return value
    }
    return null
}

private fun JsonNode.firstLong(vararg fields: String): Long? {
    for (field in fields) {
        val node = get(field)?.takeIf { !it.isNull } ?: continue
        return if (node.isNumber) node.asLong() else node.asText().toLongOrNull()
    }
    return null
}

private fun JsonNode.firstDouble(vararg fields: String): Double? {
    for (field in fields) {
        val node = get(field)?.takeIf { !it.isNull } ?: continue
        return if (node.isNumber) node.asDouble() else node.asText().toDoubleOrNull()
    }
    return null
}

private fun JsonNode.firstBoolean(vararg fields: String): Boolean? {
    for (field in fields) {
        val node = get(field)?.takeIf { !it.isNull } ?: continue
        return node.asBoolean()
    }
    return null
}

private fun JsonNode.firstArray(vararg fields: String): List<JsonNode> {
    for (field in fields) {
        val node = get(field)?.takeIf { it.isArray } ?: continue
        return node.toList()
    }
    return emptyList()
}

private fun JsonNode.obj(field: String): JsonNode? =
    get(field)?.takeIf { it.isObject }

// Kyoto returns plain JSON text; metadata responses are already parsed.
internal fun parseEpisodes(json: String): EpisodesDto =
    parseEpisodes(mapper.readTree(json))

internal fun parseSeasons(json: String): SeasonsDto =
    parseSeasons(mapper.readTree(json))

internal fun parseServers(json: String): List<ServerDto> =
    parseServers(mapper.readTree(json))

internal fun parseStream(json: String): StreamDto =
    parseStream(mapper.readTree(json))
