package com.donghualand.extension

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal const val APP_NAME = "Donghua Land"
internal const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

internal data class ResolvedStreams(
    val links: List<ExtractorLink>,
    val subtitles: List<SubtitleFile>,
)

private val EMPTY_STREAMS = ResolvedStreams(emptyList(), emptyList())

internal suspend fun resolveDonghuaServer(
    name: String?,
    embedUrl: String,
    provider: String?,
): ResolvedStreams {
    val url = embedUrl.trim()
    if (url.isBlank()) return EMPTY_STREAMS

    return when {
        isDailymotion(url) -> resolveDailymotion(name, url)
        url.contains("websiteku.site", true) -> resolveWebsiteku(name, url)
        isLinkshorty(url) -> resolveLinkshorty(name, url)
        isOdysee(url) -> resolveOdysee(name, url)
        provider.equals("dailymotion", true) -> resolveDailymotion(name, url)
        provider.equals("linkshorty", true) -> resolveLinkshorty(name, url)
        provider.equals("odysee", true) -> resolveOdysee(name, url)
        url.contains(".m3u8", true) -> resolveHls(name, url, "$DONGHUA_MAIN/")
        else -> resolveDirect(name, url, "$DONGHUA_MAIN/")
    }
}

private fun isDailymotion(url: String): Boolean =
    url.contains("dailymotion.com", true) || url.contains("dai.ly", true)

private fun isLinkshorty(url: String): Boolean =
    url.contains("linkshorty", true) || url.contains("9animez", true)

private fun isOdysee(url: String): Boolean =
    url.contains("odysee.com", true) || url.contains("odycdn.com", true)

private fun labelFor(serverName: String?, fallback: String): String =
    serverName?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

// ---------------------------------------------------------------------------
// Dailymotion
// ---------------------------------------------------------------------------

private val DAILYMOTION_ID_PATTERNS = listOf(
    Regex("""[?&]video=([A-Za-z0-9]+)"""),
    Regex("""(?i)/embed/video/([A-Za-z0-9]+)"""),
    Regex("""(?i)dailymotion\.com/video/([A-Za-z0-9]+)"""),
    Regex("""(?i)dai\.ly/([A-Za-z0-9]+)"""),
)

internal fun dailymotionVideoId(url: String): String? =
    DAILYMOTION_ID_PATTERNS.firstNotNullOfOrNull {
        it.find(url)?.groupValues?.getOrNull(1)
    }

private suspend fun resolveDailymotion(serverName: String?, embedUrl: String): ResolvedStreams {
    val id = dailymotionVideoId(embedUrl) ?: return EMPTY_STREAMS
    val label = dailymotionLabel(serverName)

    val metadataHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "application/json",
        "Referer" to "https://geo.dailymotion.com/",
    )
    val streamHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to "https://geo.dailymotion.com/",
    )

    val metadataUrl =
        "https://www.dailymotion.com/player/metadata/video/$id" +
            "?embedder=https%3A%2F%2Fgeo.dailymotion.com&locale=en"

    val body = try {
        val res = app.get(metadataUrl, headers = metadataHeaders, cacheTime = 0)
        if (!res.isSuccessful) return EMPTY_STREAMS
        res.text
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return EMPTY_STREAMS
    }

    val node = runCatching { mapper.readTree(body) }.getOrNull() ?: return EMPTY_STREAMS

    val links = mutableListOf<ExtractorLink>()
    val qualities = node.get("qualities")
    if (qualities != null && qualities.isObject) {
        for (entry in qualities.fields()) {
            val variants = entry.value
            if (!variants.isArray) continue
            for (variant in variants) {
                val type = variant.get("type")?.asText().orEmpty()
                val streamUrl = variant.get("url")?.asText()
                    ?.takeIf { it.startsWith("http") }
                    ?: continue

                if (type.contains("mpegurl", true) || streamUrl.contains(".m3u8", true)) {
                    val generated = runCatching {
                        M3u8Helper.generateM3u8(
                            source = APP_NAME,
                            streamUrl = streamUrl,
                            referer = "https://geo.dailymotion.com/",
                            headers = streamHeaders,
                            name = label,
                        )
                    }.getOrDefault(emptyList())

                    if (generated.isNotEmpty()) {
                        links += generated
                    } else {
                        links += newExtractorLink(
                            APP_NAME,
                            label,
                            streamUrl,
                            ExtractorLinkType.M3U8,
                        ) {
                            referer = "https://geo.dailymotion.com/"
                            headers = streamHeaders
                            quality = Qualities.Unknown.value
                        }
                    }
                } else {
                    links += newExtractorLink(
                        APP_NAME,
                        label,
                        streamUrl,
                        ExtractorLinkType.VIDEO,
                    ) {
                        referer = "https://geo.dailymotion.com/"
                        headers = streamHeaders
                        quality = Qualities.Unknown.value
                    }
                }
            }
        }
    }

    val subtitles = mutableListOf<SubtitleFile>()
    val subtitleData = node.get("subtitles")?.get("data")
    if (subtitleData != null && subtitleData.isObject) {
        val subHeaders = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "https://www.dailymotion.com/",
        )
        for (entry in subtitleData.fields()) {
            val subNode = entry.value
            val language = subNode.get("label")?.asText()
                ?.takeIf { it.isNotBlank() }
                ?: entry.key
            val subUrl = subNode.get("urls")
                ?.takeIf { it.isArray }
                ?.firstOrNull()
                ?.asText()
                ?.replace("\\/", "/")
                ?.takeIf { it.startsWith("http") }
                ?: continue
            subtitles += newSubtitleFile(lang = language, url = subUrl) {
                headers = subHeaders
            }
        }
    }

    return ResolvedStreams(
        links.distinctBy { it.url },
        subtitles.distinctBy { it.url },
    )
}

private fun dailymotionLabel(serverName: String?): String {
    val name = serverName?.trim().orEmpty()
    return when {
        name.isEmpty() -> "Dailymotion HD"
        name.contains("dailymotion", true) -> name
        else -> "Dailymotion · $name"
    }
}

// ---------------------------------------------------------------------------
// Linkshorty / 9Animez
// ---------------------------------------------------------------------------

private val QUALITIES_REGEX = Regex("""var\s+qualities\s*=\s*(\[[\s\S]*?\])\s*;""")

private suspend fun resolveLinkshorty(serverName: String?, embedUrl: String): ResolvedStreams {
    var html = ""
    for (attempt in 0 until 3) {
        html = try {
            val res = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "text/html,application/xhtml+xml",
                    "Referer" to "$DONGHUA_MAIN/",
                ),
                cacheTime = 0,
            )
            if (res.isSuccessful) res.text else ""
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            ""
        }

        if (QUALITIES_REGEX.containsMatchIn(html)) break
        if (attempt < 2) delay(1_500)
    }

    val match = QUALITIES_REGEX.find(html) ?: return EMPTY_STREAMS
    val array = runCatching { mapper.readTree(match.groupValues[1]) }.getOrNull()
        ?: return EMPTY_STREAMS

    val headers = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to "https://cdn.9animez.to/",
        "Origin" to "https://cdn.9animez.to",
    )

    val links = mutableListOf<ExtractorLink>()
    for (item in array) {
        val streamUrl = item.get("url")?.asText()
            ?.takeIf { it.startsWith("http") }
            ?: continue
        val qualityName = item.get("name")?.asText().orEmpty()
        val quality = if (qualityName.isBlank()) {
            Qualities.Unknown.value
        } else {
            getQualityFromName(qualityName)
        }
        val label = buildString {
            append(labelFor(serverName, "2nd Player"))
            if (qualityName.isNotBlank()) append(" · ").append(qualityName)
        }

        links += newExtractorLink(APP_NAME, label, streamUrl, ExtractorLinkType.VIDEO) {
            referer = "https://cdn.9animez.to/"
            this.headers = headers
            this.quality = quality
        }
    }

    return ResolvedStreams(links.distinctBy { it.url }, emptyList())
}

// ---------------------------------------------------------------------------
// Odysee
// ---------------------------------------------------------------------------

private val ODYSEE_CONTENT_URL = Regex(""""contentUrl"\s*:\s*"([^"]+)"""")

private suspend fun resolveOdysee(serverName: String?, embedUrl: String): ResolvedStreams {
    val html = try {
        val res = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to BROWSER_UA,
                "Referer" to "$DONGHUA_MAIN/",
            ),
            cacheTime = 0,
        )
        if (!res.isSuccessful) return EMPTY_STREAMS
        res.text
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        return EMPTY_STREAMS
    }

    val contentUrl = ODYSEE_CONTENT_URL.find(html)
        ?.groupValues?.get(1)
        ?.replace("\\/", "/")
        ?.takeIf { it.startsWith("http") }
        ?: return EMPTY_STREAMS

    val headers = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to "https://odysee.com/",
        "Origin" to "https://odysee.com",
    )

    val link = newExtractorLink(
        APP_NAME,
        labelFor(serverName, "Odysee"),
        contentUrl,
        ExtractorLinkType.VIDEO,
    ) {
        referer = "https://odysee.com/"
        this.headers = headers
        quality = Qualities.Unknown.value
    }

    return ResolvedStreams(listOf(link), emptyList())
}

// ---------------------------------------------------------------------------
// Websiteku / StreamVault embeds (best effort)
// ---------------------------------------------------------------------------

private suspend fun resolveWebsiteku(serverName: String?, embedUrl: String): ResolvedStreams {
    val id = Regex("""/embed/([0-9a-fA-F-]{20,})""")
        .find(embedUrl)
        ?.groupValues?.get(1)
        ?: return EMPTY_STREAMS

    val api = "https://player2.websiteku.site/api/public/videos/$id/playback"
    val embedReferers = listOf("https://player2.websiteku.site", DONGHUA_MAIN)

    for (embedReferer in embedReferers) {
        val res = try {
            app.get(
                api,
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "application/json",
                    "X-Embed-Referer" to embedReferer,
                ),
                cacheTime = 0,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            continue
        }
        if (!res.isSuccessful) continue

        val node = runCatching { mapper.readTree(res.text) }.getOrNull() ?: continue
        val urls = mutableListOf<Pair<String, String?>>()
        collectMediaUrls(node, null, urls)
        if (urls.isEmpty()) continue

        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "https://player2.websiteku.site/",
        )
        val links = mutableListOf<ExtractorLink>()
        for ((url, qualityName) in urls.distinctBy { it.first }) {
            val quality = qualityName?.let { runCatching { getQualityFromName(it) }.getOrNull() }
                ?: Qualities.Unknown.value
            val label = buildString {
                append(labelFor(serverName, "StreamVault"))
                qualityName?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
            }
            if (url.contains(".m3u8", true)) {
                val generated = runCatching {
                    M3u8Helper.generateM3u8(
                        source = APP_NAME,
                        streamUrl = url,
                        referer = "https://player2.websiteku.site/",
                        headers = headers,
                        name = label,
                    )
                }.getOrDefault(emptyList())
                if (generated.isNotEmpty()) {
                    links += generated
                } else {
                    links += newExtractorLink(APP_NAME, label, url, ExtractorLinkType.M3U8) {
                        this.referer = "https://player2.websiteku.site/"
                        this.headers = headers
                        this.quality = quality
                    }
                }
            } else {
                links += newExtractorLink(APP_NAME, label, url, ExtractorLinkType.VIDEO) {
                    this.referer = "https://player2.websiteku.site/"
                    this.headers = headers
                    this.quality = quality
                }
            }
        }
        if (links.isNotEmpty()) return ResolvedStreams(links.distinctBy { it.url }, emptyList())
    }

    return EMPTY_STREAMS
}

private fun collectMediaUrls(
    node: JsonNode,
    quality: String?,
    out: MutableList<Pair<String, String?>>,
) {
    when {
        node.isTextual -> {
            val text = node.asText()
            if (text.startsWith("http") &&
                (text.contains(".m3u8", true) || text.contains(".mp4", true))
            ) {
                out += text.replace("\\/", "/") to quality
            }
        }

        node.isArray -> node.forEach { collectMediaUrls(it, quality, out) }

        node.isObject -> {
            for (entry in node.fields()) {
                val entryQuality = if (entry.key.matches(Regex(""".*\d{3,4}.*"""))) {
                    entry.key
                } else {
                    quality
                }
                collectMediaUrls(entry.value, entryQuality, out)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Generic HLS / MP4
// ---------------------------------------------------------------------------

private suspend fun resolveHls(
    serverName: String?,
    streamUrl: String,
    refererUrl: String,
): ResolvedStreams {
    val headers = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to refererUrl,
    )
    val label = labelFor(serverName, "HLS")

    val generated = runCatching {
        M3u8Helper.generateM3u8(
            source = APP_NAME,
            streamUrl = streamUrl,
            referer = refererUrl,
            headers = headers,
            name = label,
        )
    }.getOrDefault(emptyList())

    val links = if (generated.isNotEmpty()) {
        generated
    } else {
        listOf(
            newExtractorLink(APP_NAME, label, streamUrl, ExtractorLinkType.M3U8) {
                this.referer = refererUrl
                this.headers = headers
                quality = Qualities.Unknown.value
            }
        )
    }
    return ResolvedStreams(links.distinctBy { it.url }, emptyList())
}

private suspend fun resolveDirect(
    serverName: String?,
    streamUrl: String,
    refererUrl: String,
): ResolvedStreams {
    if (!streamUrl.startsWith("http")) return EMPTY_STREAMS
    val headers = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to refererUrl,
    )
    val link = newExtractorLink(
        APP_NAME,
        labelFor(serverName, "Direct"),
        streamUrl,
        ExtractorLinkType.VIDEO,
    ) {
        referer = refererUrl
        this.headers = headers
        quality = Qualities.Unknown.value
    }
    return ResolvedStreams(listOf(link), emptyList())
}
