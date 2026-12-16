package com.donghualand.extension

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.TvType

internal data class ShowDto(
    val id: String,
    val title: String,
    val description: String,
    val posterUrl: String?,
    val bannerUrl: String?,
    val genres: List<String>,
    val rating: String?,
    val totalEpisodes: Int,
    val featured: Boolean,
    val visible: Boolean,
    val contentType: String,
    val sortOrder: Int,
    val animationStyle: String?,
    val releasedAt: String?,
    val updatedAt: String?,
    val status: String,
    val viewCount: Long,
    val highestPublishedEpisode: Int?,
    val latestPublishAt: String?,
    val views7d: Long,
)

internal data class EpisodeDto(
    val id: String,
    val number: Int,
    val title: String?,
    val embedUrl: String?,
    val provider: String?,
    val servers: List<ServerDto>,
    val premiumTier: String,
    val updatedAt: String?,
)

internal data class ServerDto(
    val name: String?,
    val embedUrl: String,
    val provider: String?,
)

internal fun parseCatalog(node: JsonNode): List<ShowDto> {
    val shows = node.get("shows")?.takeIf { it.isArray } ?: return emptyList()
    return shows.mapNotNull { it.toShowDto() }
}

private fun JsonNode.toShowDto(): ShowDto? {
    val id = str("id") ?: return null
    val title = str("title") ?: return null
    return ShowDto(
        id = id,
        title = title,
        description = str("description").orEmpty(),
        posterUrl = str("posterUrl"),
        bannerUrl = str("bannerUrl"),
        genres = get("genres")?.takeIf { it.isArray }
            ?.mapNotNull { it.asText().trim().takeIf { text -> text.isNotEmpty() } }
            .orEmpty(),
        rating = str("rating"),
        totalEpisodes = int("totalEpisodes", 0),
        featured = bool("featured", false),
        visible = bool("visible", true),
        contentType = str("contentType").orEmpty(),
        sortOrder = int("sortOrder", 0),
        animationStyle = str("animationStyle"),
        releasedAt = str("releasedAt"),
        updatedAt = str("updatedAt"),
        status = str("status").orEmpty(),
        viewCount = long("viewCount", 0L),
        highestPublishedEpisode = int("highestPublishedEpisode", 0).takeIf { it > 0 },
        latestPublishAt = str("latestPublishAt"),
        views7d = long("views7d", 0L),
    )
}

internal fun parseEpisodes(node: JsonNode): List<EpisodeDto> {
    val array = node.get("episodes")?.takeIf { it.isArray } ?: return emptyList()
    val result = ArrayList<EpisodeDto>(array.size())
    for (ep in array) {
        val servers = ArrayList<ServerDto>()
        val serverArray = ep.get("servers")
        if (serverArray != null && serverArray.isArray) {
            for (server in serverArray) {
                val url = server.str("embedUrl")?.takeIf { it.isNotBlank() } ?: continue
                servers += ServerDto(
                    name = server.str("name"),
                    embedUrl = url,
                    provider = server.str("provider"),
                )
            }
        }
        val embed = ep.str("embedUrl")?.takeIf { it.isNotBlank() }
        if (embed == null && servers.isEmpty()) continue
        result += EpisodeDto(
            id = ep.str("id").orEmpty(),
            number = ep.int("number", 0),
            title = ep.str("title"),
            embedUrl = embed,
            provider = ep.str("provider"),
            servers = servers,
            premiumTier = ep.str("premiumTier").orEmpty(),
            updatedAt = ep.str("updatedAt"),
        )
    }
    return result.sortedBy { it.number }
}

internal fun ShowDto.ratingValue(): Double = rating?.toDoubleOrNull() ?: 0.0

internal fun ShowDto.toTvType(): TvType =
    if (contentType.equals("movie", true)) TvType.AnimeMovie else TvType.Anime

internal fun ShowDto.showStatus(): ShowStatus? = when {
    status.equals("ongoing", true) || status.equals("airing", true) -> ShowStatus.Ongoing
    status.equals("completed", true) || status.equals("finished", true) -> ShowStatus.Completed
    else -> null
}

internal fun parseYear(value: String?): Int? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    return Regex("""(19|20)\d{2}""").find(text)?.value?.toIntOrNull()
}

internal fun normalizeDate(value: String?): String? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    val match = Regex("""((?:19|20)\d{2})-(\d{2})-(\d{2})""").find(text) ?: return null
    val month = match.groupValues[2].toIntOrNull() ?: return null
    val day = match.groupValues[3].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..31) return null
    return match.value
}

private fun JsonNode.str(field: String): String? =
    get(field)?.takeIf { !it.isNull }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonNode.bool(field: String, default: Boolean): Boolean =
    get(field)?.takeIf { it.isBoolean }?.asBoolean() ?: default

private fun JsonNode.int(field: String, default: Int): Int {
    val node = get(field)?.takeIf { !it.isNull } ?: return default
    return if (node.isNumber) node.asInt() else node.asText().toIntOrNull() ?: default
}

private fun JsonNode.long(field: String, default: Long): Long {
    val node = get(field)?.takeIf { !it.isNull } ?: return default
    return if (node.isNumber) node.asLong() else node.asText().toLongOrNull() ?: default
}
