package com.anilab.extension

import android.util.LruCache
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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

internal val postCache = object : LruCache<Long, PostDto>(1024) {}

/**
 * One mutex per post id. Without this, the same card showing up in Spotlight,
 * Trending and Top Rated would fetch /post three times at the same time.
 * LruCache gives us a bounded map for free.
 */
private val postLocks = object : LruCache<Long, Mutex>(2048) {}

private fun lockFor(id: Long): Mutex = synchronized(postLocks) {
    postLocks.get(id) ?: Mutex().also { postLocks.put(id, it) }
}

@Volatile
internal var homeCache: HomeDto? = null

@Volatile
internal var homeCacheAt = 0L

internal val homeMutex = Mutex()

/**
 * The home page needs one /post request per unique card (~75 of them). Sixteen
 * concurrent requests keep the cold load short without hammering the API, and
 * the disk cache makes later launches effectively instant.
 */
internal val fetchSemaphore = Semaphore(16)

private const val HOME_FILE = "home.json"

private fun postFile(id: Long): String = "post_$id.json"

private fun postTtlMs(post: PostDto): Long =
    if (post.status?.contains("airing", true) == true && !post.status.contains("finished", true)) {
        12L * 60 * 60 * 1000
    } else {
        7L * 24 * 60 * 60 * 1000
    }

private suspend fun readDiskPost(id: Long, allowExpired: Boolean): PostDto? =
    withContext(Dispatchers.IO) {
        val name = postFile(id)
        val text = DiskCache.read(name) ?: return@withContext null
        val age = DiskCache.ageMs(name) ?: return@withContext null
        val post = runCatching { parsePost(mapper.readTree(text)) }.getOrNull()
            ?: return@withContext null
        if (!allowExpired && age > postTtlMs(post)) return@withContext null
        post
    }

internal suspend fun getPostItems(
    path: String,
    params: Map<String, String>
): List<PostItemDto> = parsePostList(getNode(path, params))

internal suspend fun getPost(id: Long): PostDto {
    val postId = id.toPostId()
    postCache.get(postId)?.let { return it }

    return lockFor(postId).withLock {
        postCache.get(postId)?.let { return@withLock it }

        readDiskPost(postId, allowExpired = false)?.let {
            postCache.put(postId, it)
            return@withLock it
        }

        // Keep a stale copy around as an offline fallback, but still try to
        // refresh so airing status/episodes do not stay outdated forever.
        val stale = readDiskPost(postId, allowExpired = true)

        try {
            fetchSemaphore.withPermit {
                postCache.get(postId)?.let { return@withPermit it }

                val node = getNode("post", mapOf("id" to postId.toString()))
                val post = parsePost(node)
                postCache.put(postId, post)

                withContext(Dispatchers.IO) {
                    DiskCache.write(postFile(postId), node.toString())
                }
                post
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            stale ?: throw t
        }
    }
}

internal suspend fun getHome(): HomeDto {
    val now = System.currentTimeMillis()
    homeCache?.takeIf { now - homeCacheAt < 2 * 60_000 }?.let { return it }

    return homeMutex.withLock {
        homeCache?.takeIf { System.currentTimeMillis() - homeCacheAt < 2 * 60_000 }
            ?.let { return@withLock it }

        // A recent disk copy makes a cold app start immediate. The home payload
        // itself is tiny; the expensive part is the per-card metadata below.
        val disk = withContext(Dispatchers.IO) {
            val age = DiskCache.ageMs(HOME_FILE) ?: Long.MAX_VALUE
            if (age < 20 * 60_000) {
                DiskCache.read(HOME_FILE)?.let {
                    runCatching { parseHome(mapper.readTree(it)) }.getOrNull()
                }
            } else {
                null
            }
        }
        if (disk != null) {
            homeCache = disk
            homeCacheAt = System.currentTimeMillis()
            return@withLock disk
        }

        try {
            val node = getNode("home")
            val home = parseHome(node)
            homeCache = home
            homeCacheAt = System.currentTimeMillis()
            withContext(Dispatchers.IO) { DiskCache.write(HOME_FILE, node.toString()) }
            home
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val stale = withContext(Dispatchers.IO) {
                DiskCache.read(HOME_FILE)?.let {
                    runCatching { parseHome(mapper.readTree(it)) }.getOrNull()
                }
            }
            stale ?: throw t
        }
    }
}
