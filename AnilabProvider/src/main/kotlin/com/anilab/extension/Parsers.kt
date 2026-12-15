package com.anilab.extension

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper

/*
 * The Anilab API is loosely typed: some numeric fields appear as numbers on one
 * endpoint and as strings on another. Parse the JSON tree manually instead of
 * relying on Jackson's Kotlin reflection, which also keeps the plugin working
 * regardless of the Kotlin metadata version the Cloudstream app ships.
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
    sections = node.array("sections").map { it.toSectionDto() },
)

private fun JsonNode.toSectionDto(): SectionDto = SectionDto(
    name = text("name").orEmpty(),
    posts = array("posts").map { it.toPostItemDto() },
)

internal fun parsePostList(node: JsonNode): List<PostItemDto> =
    node.array("posts").map { it.toPostItemDto() }

internal fun parsePost(node: JsonNode): PostDto = node.toPostDto()

private fun JsonNode.toPostDto(): PostDto = PostDto(
    id = (long("id") ?: 0).toPostId(),
    type = text("type"),
    title = text("title").orEmpty(),
    poster = text("poster"),
    overview = text("overview"),
    status = text("status"),
    runtime = text("runtime"),
    premiered = text("premiered"),
    age = text("age"),
    score = text("score"),
    genres = text("genres"),
    seasons = array("seasons").map { it.toSeasonRefDto() },
    related = array("related").map { it.toPostItemDto() },
    similar = array("similar").map { it.toPostItemDto() },
)

private fun JsonNode.toPostItemDto(): PostItemDto = PostItemDto(
    id = (long("id") ?: 0).toPostId(),
    poster = text("poster"),
    age = text("age"),
)

private fun JsonNode.toSeasonRefDto(): SeasonRefDto = SeasonRefDto(
    id = (long("id") ?: 0).toPostId(),
    title = text("title"),
    poster = text("poster"),
    number = double("number"),
    type = text("type"),
    score = text("score"),
    premiered = text("premiered"),
)

internal fun parseEpisodes(node: JsonNode): EpisodesDto = EpisodesDto(
    list = node.array("list").map { it.toEpisodeDto() },
)

private fun JsonNode.toEpisodeDto(): EpisodeDto = EpisodeDto(
    id = text("id").orEmpty(),
    name = text("name"),
    number = text("number") ?: "0",
    filler = boolean("filler") ?: false,
    servers = array("servers").map { it.toServerDto() },
)

internal fun parseSeasons(node: JsonNode): SeasonsDto = SeasonsDto(
    list = node.array("list").map { it.toSeasonRefDto() },
)

internal fun parseServers(node: JsonNode): List<ServerDto> =
    node.array("list").map { it.toServerDto() }

private fun JsonNode.toServerDto(): ServerDto = ServerDto(
    id = text("id").orEmpty(),
    lang = text("lang"),
    name = text("name"),
)

internal fun parseStream(node: JsonNode): StreamDto = StreamDto(
    link = node.text("link"),
    subtitles = node.array("subtitles").map { it.toSubtitleDto() },
)

private fun JsonNode.toSubtitleDto(): SubtitleDto = SubtitleDto(
    file = text("file"),
    label = text("label"),
    lang = text("lang"),
)

private fun JsonNode.text(field: String): String? =
    get(field)?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }

private fun JsonNode.long(field: String): Long? {
    val node = get(field)?.takeIf { !it.isNull } ?: return null
    return if (node.isNumber) node.asLong() else node.asText().toLongOrNull()
}

private fun JsonNode.double(field: String): Double? {
    val node = get(field)?.takeIf { !it.isNull } ?: return null
    return if (node.isNumber) node.asDouble() else node.asText().toDoubleOrNull()
}

private fun JsonNode.boolean(field: String): Boolean? =
    get(field)?.takeIf { !it.isNull }?.asBoolean()

private fun JsonNode.array(field: String): List<JsonNode> =
    get(field)?.takeIf { it.isArray }?.toList().orEmpty()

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
