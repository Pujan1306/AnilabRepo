package com.donghualand.extension

import android.util.LruCache
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URLEncoder

internal const val DONGHUA_API = "https://api.animevio.com"
internal const val DONGHUA_MAIN = "https://donghualand.com"
internal const val DONGHUA_APP_UA = "DonghuaLand/1.0.21 (Android; okhttp)"
internal val DONGHUA_API_HEADERS = mapOf(
    "User-Agent" to DONGHUA_APP_UA,
    "Accept" to "application/json",
    "Referer" to "$DONGHUA_MAIN/",
)

/**
 * Public Donghua Land catalogue API.
 *
 * catalog.php returns every visible show in one document (id, artwork, genres,
 * rating, popularity, release info). episodes.php returns the published
 * episode list for one show, including every official embed from Dailymotion,
 * Linkshorty and Odysee.
 *
 * Both endpoints are public and do not require the app's client key; the disk
 * cache below keeps the first page, search and details pages fast on later
 * launches and gives a usable offline fallback.
 */
internal object DonghuaApi {
    private const val CATALOG_FILE = "catalog_v1.json"
    private const val CATALOG_TTL_MS = 30L * 60_000
    private const val EPISODES_MEMORY_TTL_MS = 10L * 60_000
    private const val EPISODES_DISK_TTL_MS = 3L * 60 * 60_000

    private val catalogMutex = Mutex()

    @Volatile
    private var catalogCache: List<ShowDto>? = null

    @Volatile
    private var catalogCacheAt = 0L

    suspend fun catalog(force: Boolean = false): List<ShowDto> {
        val now = System.currentTimeMillis()
        if (!force) {
            catalogCache?.takeIf { now - catalogCacheAt < CATALOG_TTL_MS }?.let { return it }
        }

        return catalogMutex.withLock {
            if (!force) {
                catalogCache
                    ?.takeIf { System.currentTimeMillis() - catalogCacheAt < CATALOG_TTL_MS }
                    ?.let { return@withLock it }
            }

            val diskAge = withContext(Dispatchers.IO) { DonghuaLandCache.ageMs(CATALOG_FILE) }
            val disk = withContext(Dispatchers.IO) {
                DonghuaLandCache.read(CATALOG_FILE)
                    ?.let { runCatching { parseCatalog(mapper.readTree(it)) }.getOrNull() }
                    ?.takeIf { it.isNotEmpty() }
            }

            if (!force && disk != null && diskAge != null && diskAge < CATALOG_TTL_MS) {
                catalogCache = disk
                catalogCacheAt = System.currentTimeMillis()
                return@withLock disk
            }

            try {
                val res = app.get(
                    "$DONGHUA_API/catalog.php",
                    headers = DONGHUA_API_HEADERS,
                    cacheTime = 0,
                )
                if (!res.isSuccessful) {
                    throw ErrorLoadingException("Donghua Land catalogue HTTP ${res.code}")
                }
                val shows = parseCatalog(mapper.readTree(res.text))
                if (shows.isEmpty()) {
                    throw ErrorLoadingException("Donghua Land catalogue is empty")
                }
                catalogCache = shows
                catalogCacheAt = System.currentTimeMillis()
                withContext(Dispatchers.IO) { DonghuaLandCache.write(CATALOG_FILE, res.text) }
                shows
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                disk ?: throw t
            }
        }
    }

    private val episodeLocks = object : LruCache<String, Mutex>(256) {}
    private val episodeCache = object : LruCache<String, CachedEpisodes>(256) {}

    private fun lockFor(showId: String): Mutex = synchronized(episodeLocks) {
        episodeLocks.get(showId) ?: Mutex().also { episodeLocks.put(showId, it) }
    }

    suspend fun episodes(showId: String, force: Boolean = false): List<EpisodeDto> {
        val key = showId.trim()
        if (key.isBlank()) return emptyList()

        val now = System.currentTimeMillis()
        if (!force) {
            episodeCache.get(key)
                ?.takeIf { now - it.at < EPISODES_MEMORY_TTL_MS }
                ?.let { return it.value }
        }

        return lockFor(key).withLock {
            if (!force) {
                episodeCache.get(key)
                    ?.takeIf { System.currentTimeMillis() - it.at < EPISODES_MEMORY_TTL_MS }
                    ?.let { return@withLock it.value }
            }

            val file = episodeFile(key)
            val diskAge = withContext(Dispatchers.IO) { DonghuaLandCache.ageMs(file) }
            val disk = withContext(Dispatchers.IO) {
                DonghuaLandCache.read(file)
                    ?.let { runCatching { parseEpisodes(mapper.readTree(it)) }.getOrNull() }
            }

            if (!force && disk != null && diskAge != null && diskAge < EPISODES_DISK_TTL_MS) {
                episodeCache.put(key, CachedEpisodes(disk, System.currentTimeMillis()))
                return@withLock disk
            }

            try {
                val url = "$DONGHUA_API/episodes.php?showId=${URLEncoder.encode(key, "UTF-8")}"
                val res = app.get(url, headers = DONGHUA_API_HEADERS, cacheTime = 0)
                if (!res.isSuccessful) {
                    throw ErrorLoadingException("Donghua Land episodes HTTP ${res.code}")
                }
                val node = mapper.readTree(res.text)
                if (node.get("ok")?.asBoolean(false) == false) {
                    throw ErrorLoadingException("Donghua Land did not return an episode list")
                }
                val episodes = parseEpisodes(node)
                episodeCache.put(key, CachedEpisodes(episodes, System.currentTimeMillis()))
                withContext(Dispatchers.IO) { DonghuaLandCache.write(file, res.text) }
                episodes
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                disk ?: throw t
            }
        }
    }

    private fun episodeFile(showId: String): String {
        val safe = showId.lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        return "episodes_$safe.json"
    }
}

private data class CachedEpisodes(
    val value: List<EpisodeDto>,
    val at: Long,
)
