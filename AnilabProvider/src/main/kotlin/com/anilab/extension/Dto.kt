package com.anilab.extension

import com.lagradost.cloudstream3.TvType

data class HomeDto(
    val featured: PostDto? = null,
    val sections: List<SectionDto>? = null,
)

data class SectionDto(
    val name: String = "",
    val posts: List<PostItemDto>? = null,
)

data class PostListDto(
    val posts: List<PostItemDto>? = null,
)

data class PostItemDto(
    val id: Long = 0,
    val poster: String? = null,
    val age: String? = null,
)

data class PostDto(
    val id: Long = 0,
    val type: String? = null,
    val title: String = "",
    val poster: String? = null,
    val overview: String? = null,
    val status: String? = null,
    val runtime: String? = null,
    val premiered: String? = null,
    val age: String? = null,
    val score: String? = null,
    val genres: String? = null,
    val seasons: List<SeasonRefDto>? = null,
    val related: List<PostItemDto>? = null,
    val similar: List<PostItemDto>? = null,
)

data class SeasonRefDto(
    val id: Long = 0,
    val title: String? = null,
    val poster: String? = null,
    val number: Double? = null,
    val type: String? = null,
    val score: String? = null,
    val premiered: String? = null,
)

data class CategoriesDto(
    val categories: List<CategoryDto>? = null,
)

data class CategoryDto(
    val id: Int = 0,
    val name: String = "",
)

data class EpisodesDto(
    val list: List<EpisodeDto>? = null,
)

data class EpisodeDto(
    val id: String = "",
    val name: String? = null,
    val number: String = "0",
    val filler: Boolean = false,
    val description: String? = null,
    val date: String? = null,
    val image: String? = null,
    val runtime: String? = null,
    val score: String? = null,
    val servers: List<ServerDto>? = null,
)

data class ServerListDto(
    val list: List<ServerDto>? = null,
)

data class ServerDto(
    val id: String = "",
    val lang: String? = null,
    val name: String? = null,
)

data class SeasonsDto(
    val list: List<SeasonRefDto>? = null,
)

data class StreamDto(
    val link: String? = null,
    val subtitles: List<SubtitleDto>? = null,
)

data class SubtitleDto(
    val file: String? = null,
    val label: String? = null,
    val lang: String? = null,
)

internal fun String?.toTvType(): TvType = when (this?.trim()?.lowercase()) {
    "movie" -> TvType.AnimeMovie
    "ova", "special" -> TvType.OVA
    else -> TvType.Anime
}

internal fun PostDto.toTvType(): TvType {
    val g = genres.orEmpty().lowercase()
    return if (g.contains("hentai") || g.contains("erotica")) TvType.NSFW else type.toTvType()
}

internal fun SeasonRefDto.toTvType(): TvType = type.toTvType()
