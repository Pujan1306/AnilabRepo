package com.anilab.extension

import android.content.Context
import com.lagradost.api.getContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Small file-backed cache used for catalogue metadata.
 *
 * The Anilab API has no bulk metadata endpoint: every card on the home page,
 * every search result and every recommendation needs its own /post call. Keeping
 * the raw JSON on disk makes the second and all following app launches instant,
 * while still letting us expire data that is likely to change.
 *
 * Files are written atomically (tmp + rename) so a killed app cannot leave a
 * half-written cache entry behind.
 */
internal object DiskCache {
    private const val DIR_NAME = "anilab_cache_v3"
    private const val MAX_FILES = 4000
    private const val MAX_AGE_MS = 21L * 24 * 60 * 60 * 1000
    private val writes = AtomicLong()

    private val root: File? by lazy {
        val context = getContext() as? Context
        val base = context?.filesDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        File(base, DIR_NAME).apply { runCatching { mkdirs() } }
    }

    private fun file(name: String): File? {
        val dir = root ?: return null
        return File(dir, name)
    }

    fun read(name: String): String? = runCatching {
        file(name)?.takeIf { it.isFile }?.readText()
    }.getOrNull()

    fun ageMs(name: String): Long? = runCatching {
        file(name)?.takeIf { it.isFile }?.let {
            System.currentTimeMillis() - it.lastModified()
        }
    }.getOrNull()

    fun write(name: String, text: String) {
        runCatching {
            val dir = root ?: return@runCatching
            val target = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                tmp.delete()
            }
            if (writes.incrementAndGet() % 128L == 0L) prune(dir)
        }
    }

    private fun prune(dir: File) {
        runCatching {
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?: return
            val now = System.currentTimeMillis()
            files.filter { now - it.lastModified() > MAX_AGE_MS }.forEach { it.delete() }
            if (files.size > MAX_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_FILES)
                    .forEach { it.delete() }
            }
        }
    }
}
