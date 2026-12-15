package com.anilab.extension

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.net.URLEncoder

internal const val API = "https://anilab2.amdapi.click/api"
internal const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
internal val API_HEADERS = mapOf(
    "User-Agent" to USER_AGENT,
    "Accept" to "application/json",
    "Referer" to "https://anilab2.amdapi.click/",
)

internal suspend fun getNode(
    path: String,
    params: Map<String, String> = emptyMap()
): JsonNode {
    val query = params.entries.joinToString("&") {
        "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
    }
    val url = "$API/$path" + if (query.isEmpty()) "" else "?$query"
    val res = app.get(url, headers = API_HEADERS, cacheTime = 0)
    if (!res.isSuccessful) {
        throw ErrorLoadingException("Anilab API $path HTTP ${res.code}")
    }
    return mapper.readTree(res.text)
}

internal val postCache = object : android.util.LruCache<Long, PostDto>(512) {}

@Volatile
internal var homeCache: HomeDto? = null

@Volatile
internal var homeCacheAt = 0L

internal val homeMutex = Mutex()
internal val fetchSemaphore = Semaphore(8)

internal suspend fun getPostItems(
    path: String,
    params: Map<String, String>
): List<PostItemDto> = parsePostList(getNode(path, params))

internal suspend fun getPost(id: Long): PostDto {
    val postId = id.toPostId()
    postCache.get(postId)?.let { return it }
    return fetchSemaphore.withPermit {
        postCache.get(postId) ?: parsePost(
            getNode("post", mapOf("id" to postId.toString()))
        ).also { postCache.put(postId, it) }
    }
}

internal suspend fun getHome(): HomeDto {
    val now = System.currentTimeMillis()
    homeCache?.takeIf { now - homeCacheAt < 10 * 60_000 }?.let { return it }
    return homeMutex.withLock {
        homeCache?.takeIf { System.currentTimeMillis() - homeCacheAt < 10 * 60_000 }
            ?: parseHome(getNode("home")).also {
                homeCache = it
                homeCacheAt = System.currentTimeMillis()
            }
    }
}
