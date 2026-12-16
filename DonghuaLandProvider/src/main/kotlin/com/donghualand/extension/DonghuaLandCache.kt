package com.donghualand.extension

import android.content.Context
import com.lagradost.api.getContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * File-backed cache for the Donghua Land catalogue and episode lists.
 *
 * The catalogue is a single ~100 KB document that powers every home row, every
 * search and every recommendation, so keeping it on disk makes the second and
 * all following app launches effectively instant. Episode lists are cached per
 * show because a long-running series such as Martial Master has 700+ entries.
 *
 * Files are written atomically (tmp + rename) so a killed app cannot leave a
 * half-written cache entry behind.
 */
internal object DonghuaLandCache {
    private const val DIR_NAME = "donghualand_cache_v1"
    private const val MAX_FILES = 2000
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
