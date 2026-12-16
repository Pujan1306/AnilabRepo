package com.donghualand.extension

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * Client for the local DubbingV3 companion bridge (`python -m dubbingv3 serve`
 * on a PC, or the DubbingV3 Android/TV app's "Start Cloudstream bridge").
 *
 * Contract with the bridge (default http://127.0.0.1:47653):
 *  - GET  /v1/health                     -> {"ok": true, ...}
 *  - POST /v1/jobs                       -> 202 new job, 200 existing job (ready/queued/running)
 *  - GET  /v1/jobs/<id>                  -> job status + artifact URLs
 *  - GET  /v1/jobs/<id>/audio.m4a        -> AAC/M4A AI dub with ISO 639-2 language tag
 *  - GET  /v1/jobs/<id>/translated.srt   -> translated subtitles
 *
 * The extension never replaces original links or subtitles. When a job is
 * ready within the short wait window, the AI dub is attached as an extra
 * Cloudstream audio track (`ExtractorLink.audioTracks`, resolved by reflection
 * so older Cloudstream builds keep working) and the translated subtitle is
 * emitted alongside the originals. Any failure, timeout or unsupported runtime
 * leaves the original links and subtitles untouched.
 */
internal data class DubSubtitle(
    val lang: String,
    val url: String,
    val headers: Map<String, String>,
)

internal data class DubCandidate(
    val provider: String,
    val profile: String,
    val stableSeriesId: String,
    val series: String,
    val episode: String,
    val episodeId: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val subtitle: DubSubtitle,
    val subtitleText: String,
    val audioUrl: String?,
    val audioHeaders: Map<String, String>,
)

internal data class DubReady(
    val jobId: String,
    val audioUrl: String,
    val subtitleUrl: String,
)

internal object DubBridge {
    const val BASE_URL = "http://127.0.0.1:47653"
    const val PROVIDER_ANILAB = "anilab"
    const val PROVIDER_DONGHUALAND = "donghualand"
    const val DEFAULT_TARGET_LANGUAGE = "en"

    /**
     * Optional shared secret. Set this to the same value passed to
     * `python -m dubbingv3 serve --token <token>`; leave null when the bridge
     * runs without a token (the default on both PC and Android).
     */
    val TOKEN: String? = null

    const val WAIT_MS = 12_000L
    const val POLL_INTERVAL_MS = 700L

    private const val HEALTH_CONNECT_TIMEOUT_MS = 450
    private const val HEALTH_READ_TIMEOUT_MS = 700
    private const val SUBMIT_CONNECT_TIMEOUT_MS = 600
    private const val SUBMIT_READ_TIMEOUT_MS = 4_000
    private const val POLL_CONNECT_TIMEOUT_MS = 600
    private const val POLL_READ_TIMEOUT_MS = 2_500

    private val OK_TRUE = Regex("\"ok\"\\s*:\\s*true")
    private val JOB_ID_RE = Regex("^[A-Za-z0-9_-]{8,96}$")
    private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "txt")

    // ---------------------------------------------------------------------
    // Capability + health
    // ---------------------------------------------------------------------

    /**
     * Cloudstream exposes `ExtractorLink.audioTracks` in the pre-release line.
     * Check by reflection so the extension never crashes on a build without it.
     */
    fun supports_audio_tracks(): Boolean {
        return try {
            Class.forName("com.lagradost.cloudstream3.AudioFile")
                .getConstructor(String::class.java, Map::class.java)
            val methods = ExtractorLink::class.java.methods
            methods.any { it.name == "getAudioTracks" && it.parameterCount == 0 } &&
                methods.any { it.name == "setAudioTracks" && it.parameterCount == 1 }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Short-timeout probe of the bridge. A closed localhost port fails
     * immediately, so this adds no noticeable delay when no bridge is running.
     */
    suspend fun is_available(): Boolean {
        if (!supports_audio_tracks()) return false
        return withContext(Dispatchers.IO) {
            try {
                val (code, body) = http_call(
                    url = "$BASE_URL/v1/health",
                    method = "GET",
                    connect_timeout_ms = HEALTH_CONNECT_TIMEOUT_MS,
                    read_timeout_ms = HEALTH_READ_TIMEOUT_MS,
                )
                code == 200 && OK_TRUE.containsMatchIn(body)
            } catch (_: Throwable) {
                false
            }
        }
    }

    // ---------------------------------------------------------------------
    // Source subtitle selection
    // ---------------------------------------------------------------------

    private data class SelectedSubtitle(val language: String, val subtitle: SubtitleFile)

    /**
     * Prefer the show's original language (ja for anime, zh for donghua); fall
     * back to English when the provider only ships English subtitles (the
     * bridge then reads the official English subtitle as an en->en dub).
     */
    private fun select_source_subtitle(
        subtitles: List<SubtitleFile>,
        preferred_language: String,
    ): SelectedSubtitle? {
        val usable = subtitles.filter {
            it.url.startsWith("http://", ignoreCase = true) ||
                it.url.startsWith("https://", ignoreCase = true)
        }
        if (usable.isEmpty()) return null
        val order = if (preferred_language == DEFAULT_TARGET_LANGUAGE) {
            listOf(DEFAULT_TARGET_LANGUAGE)
        } else {
            listOf(preferred_language, DEFAULT_TARGET_LANGUAGE)
        }
        for (wanted in order) {
            val hit = usable.firstOrNull { classify_subtitle(it) == wanted }
            if (hit != null) return SelectedSubtitle(wanted, hit)
        }
        return null
    }

    internal fun classify_subtitle(lang: String?, tag: String?): String? {
        for (raw in listOf(tag, lang)) {
            val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (value.isEmpty()) continue
            val base = value.substringBefore('-').substringBefore('_').trim()
            if (base in JA_CODES || value.contains("japanese") || value.contains("日本語") || value.contains("日本")) {
                return "ja"
            }
            if (base in ZH_CODES || value.contains("chinese") || value.contains("mandarin") ||
                value.contains("中文") || value.contains("简体") || value.contains("繁體") ||
                value.contains("国语") || value.contains("國語")
            ) {
                return "zh"
            }
            if (base in EN_CODES || value.contains("english")) return "en"
        }
        return null
    }

    private fun classify_subtitle(subtitle: SubtitleFile): String? {
        val tag = try {
            subtitle.langTag
        } catch (_: Throwable) {
            null
        }
        return classify_subtitle(subtitle.lang, tag)
    }

    private fun subtitle_headers(subtitle: SubtitleFile): Map<String, String> {
        return try {
            @Suppress("UNCHECKED_CAST")
            val raw = subtitle.javaClass.methods
                .firstOrNull { it.name == "getHeaders" && it.parameterCount == 0 }
                ?.invoke(subtitle) as? Map<String, String>
            raw?.filterKeys { it.isNotBlank() }?.filterValues { it.isNotBlank() } ?: emptyMap()
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    internal fun subtitle_extension(url: String): String {
        val name = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return if (ext in SUBTITLE_EXTENSIONS) ext else "srt"
    }

    // ---------------------------------------------------------------------
    // Engine-facing entry point
    // ---------------------------------------------------------------------

    /**
     * Submit (or re-attach to) the deterministic dub job for this episode and,
     * when it is ready, attach the AI dub as an extra audio track on every
     * emitted original link plus the translated subtitle. Returns true only if
     * the dub track was attached; otherwise originals stay exactly as emitted.
     */
    suspend fun attach_dub(
        provider: String,
        profile: String,
        stable_series_id: String,
        series: String,
        episode: String,
        episode_id: String,
        preferred_source_language: String,
        links: List<ExtractorLink>,
        subtitles: List<SubtitleFile>,
        subtitle_callback: (SubtitleFile) -> Unit,
    ): Boolean {
        if (links.isEmpty()) return false
        val selected = select_source_subtitle(subtitles, preferred_source_language) ?: return false
        val primary = links.firstOrNull {
            it.url.startsWith("http://", ignoreCase = true) || it.url.startsWith("https://", ignoreCase = true)
        } ?: return false

        val audio_headers = LinkedHashMap<String, String>()
        try {
            primary.headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) audio_headers[name] = value
            }
        } catch (_: Throwable) {
        }
        try {
            val referer = primary.referer
            if (!referer.isNullOrBlank() && audio_headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
                audio_headers["Referer"] = referer
            }
        } catch (_: Throwable) {
        }

        // Fetch the subtitle text here and send it inline. The bridge
        // fingerprints jobs by subtitle content, so signed/rotating subtitle
        // URLs cannot reset a ready job, and a queued job never fails because
        // its subtitle URL expired while waiting.
        val sub_headers = subtitle_headers(selected.subtitle)
        val sub_text = withContext(Dispatchers.IO) {
            fetch_subtitle_text(selected.subtitle.url, sub_headers)
        } ?: return false

        val candidate = DubCandidate(
            provider = provider,
            profile = profile,
            stableSeriesId = stable_series_id,
            series = series.trim().ifBlank { stable_series_id },
            episode = episode.trim().ifBlank { episode_id },
            episodeId = episode_id,
            sourceLanguage = selected.language,
            targetLanguage = DEFAULT_TARGET_LANGUAGE,
            subtitle = DubSubtitle(
                lang = selected.subtitle.lang,
                url = selected.subtitle.url,
                headers = sub_headers,
            ),
            subtitleText = sub_text,
            audioUrl = primary.url,
            audioHeaders = audio_headers,
        )
        val ready = await_ready(candidate) ?: return false
        var attached = false
        for (link in links) {
            if (attach_audio_track(link, ready.audioUrl)) attached = true
        }
        if (!attached) return false
        // ja/zh -> en differs from the source subtitle, so the translated SRT
        // is a real extra subtitle. en -> en reads the official English
        // subtitle as the dub; the original subtitle is already correct.
        if (candidate.sourceLanguage != candidate.targetLanguage) {
            subtitle_callback(
                SubtitleFile(language_display(candidate.targetLanguage), ready.subtitleUrl),
            )
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Job request + status polling
    // ---------------------------------------------------------------------

    internal fun job_key(candidate: DubCandidate): String {
        val prefix = when (candidate.provider) {
            PROVIDER_ANILAB -> "anilab"
            PROVIDER_DONGHUALAND -> "donghua"
            else -> "dub"
        }
        val raw = listOf(
            candidate.provider,
            candidate.stableSeriesId,
            candidate.episodeId,
            candidate.sourceLanguage,
            candidate.targetLanguage,
        ).joinToString("|")
        return prefix + "_" + sha256_hex(raw).take(40)
    }

    internal fun build_job_json(candidate: DubCandidate, key: String): String {
        val fields = ArrayList<String>()
        fun put_string(name: String, value: String) {
            fields += quote(name) + ":" + quote(value)
        }
        fun put_raw(name: String, value: String) {
            fields += quote(name) + ":" + value
        }
        put_string("key", key)
        put_string("provider", candidate.provider)
        put_string("series", candidate.series.take(200))
        put_string("episode", candidate.episode.take(120))
        put_string("title", (candidate.series + " · " + candidate.episode).take(240))
        put_string("source_lang", candidate.sourceLanguage)
        put_string("target_lang", candidate.targetLanguage)
        put_string("profile", candidate.profile)
        put_string("subtitle_text", candidate.subtitleText)
        put_raw("subtitle_url", "null")
        put_raw("subtitle_headers", headers_json(candidate.subtitle.headers))
        put_string("subtitle_ext", subtitle_extension(candidate.subtitle.url))
        val audio_url = candidate.audioUrl
        if (audio_url.isNullOrBlank()) {
            put_raw("audio_url", "null")
        } else {
            put_string("audio_url", audio_url)
        }
        put_raw("audio_headers", headers_json(candidate.audioHeaders))
        put_raw("mix_original", "true")
        put_raw("beam_size", "4")
        put_raw("n_best", "4")
        return fields.joinToString(",", "{", "}")
    }

    /**
     * POST the job, then poll a pre-existing queued/running job for up to
     * [WAIT_MS] ms. A fresh job (HTTP 202) is never waited on: it keeps running
     * in the bridge and will be attached on the next loadLinks call, so the
     * first open of an episode shows original links immediately.
     */
    internal suspend fun await_ready(candidate: DubCandidate): DubReady? {
        val key = job_key(candidate)
        val body = build_job_json(candidate, key).toByteArray(Charsets.UTF_8)
        val submit = try {
            withContext(Dispatchers.IO) {
                http_call(
                    url = "$BASE_URL/v1/jobs",
                    method = "POST",
                    connect_timeout_ms = SUBMIT_CONNECT_TIMEOUT_MS,
                    read_timeout_ms = SUBMIT_READ_TIMEOUT_MS,
                    body = body,
                )
            }
        } catch (_: Throwable) {
            return null
        }
        val (submit_code, submit_body) = submit
        if (submit_code !in 200..299) return null
        var job_id = json_string_field(submit_body, "job_id")
        if (job_id.isNullOrBlank() || !JOB_ID_RE.matches(job_id)) job_id = key
        var status = json_string_field(submit_body, "status").orEmpty()
        if (status == "ready") return ready_for(job_id)
        if (status != "queued" && status != "running") return null
        if (submit_code == 202) return null

        val deadline = System.currentTimeMillis() + WAIT_MS
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            delay(minOf(POLL_INTERVAL_MS, remaining))
            val poll = try {
                withContext(Dispatchers.IO) {
                    http_call(
                        url = "$BASE_URL/v1/jobs/$job_id",
                        method = "GET",
                        connect_timeout_ms = POLL_CONNECT_TIMEOUT_MS,
                        read_timeout_ms = POLL_READ_TIMEOUT_MS,
                    )
                }
            } catch (_: Throwable) {
                break
            }
            val (poll_code, poll_body) = poll
            if (poll_code !in 200..299) break
            status = json_string_field(poll_body, "status").orEmpty()
            if (status == "ready") return ready_for(job_id)
            if (status == "failed" || status.isBlank()) break
        }
        return null
    }

    private fun ready_for(job_id: String): DubReady = DubReady(
        jobId = job_id,
        audioUrl = artifact_url(job_id, "audio.m4a"),
        subtitleUrl = artifact_url(job_id, "translated.srt"),
    )

    private fun artifact_url(job_id: String, name: String): String {
        val base = "$BASE_URL/v1/jobs/$job_id/$name"
        val token = TOKEN
        return if (token.isNullOrBlank()) base else "$base?token=${URLEncoder.encode(token, "UTF-8")}"
    }

    // ---------------------------------------------------------------------
    // Subtitle prefetch (bounded, tiny in-memory cache)
    // ---------------------------------------------------------------------

    private fun fetch_subtitle_text(url: String, headers: Map<String, String>): String? {
        synchronized(subtitle_cache) { subtitle_cache[url] }?.let { return it }
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 6_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.setRequestProperty("Accept", "*/*")
            for ((name, value) in headers) {
                if (name.isNotBlank() && value.isNotBlank()) connection.setRequestProperty(name, value)
            }
            val code = connection.responseCode
            if (code !in 200..299) return null
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16_384)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_SUBTITLE_BYTES) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            if (text.isBlank()) return null
            synchronized(subtitle_cache) { subtitle_cache[url] = text }
            return text
        } catch (_: Throwable) {
            return null
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------------
    // Reflection audio-track attachment
    // ---------------------------------------------------------------------

    /**
     * Append an `AudioFile(url, headers)` to `ExtractorLink.audioTracks` using
     * reflection. Cloudstream's CS3IPlayer merges external audio tracks with
     * the untouched original video stream; the original audio remains
     * selectable. Returns false if the runtime does not support audio tracks.
     */
    internal fun attach_audio_track(
        link: ExtractorLink,
        audio_url: String,
        headers: Map<String, String> = emptyMap(),
    ): Boolean {
        return try {
            val audio_class = Class.forName("com.lagradost.cloudstream3.AudioFile")
            val getter = link.javaClass.methods.firstOrNull {
                it.name == "getAudioTracks" && it.parameterCount == 0
            } ?: return false
            val setter = link.javaClass.methods.firstOrNull {
                it.name == "setAudioTracks" && it.parameterCount == 1
            } ?: return false
            @Suppress("UNCHECKED_CAST")
            val existing = (getter.invoke(link) as? List<Any?>)?.toMutableList() ?: ArrayList()
            val already = existing.any { track ->
                try {
                    track?.javaClass?.methods
                        ?.firstOrNull { it.name == "getUrl" && it.parameterCount == 0 }
                        ?.invoke(track) == audio_url
                } catch (_: Throwable) {
                    false
                }
            }
            if (!already) {
                val constructor = audio_class.getConstructor(String::class.java, Map::class.java)
                val track = constructor.newInstance(audio_url, headers)
                existing.add(track)
                setter.invoke(link, existing)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---------------------------------------------------------------------
    // Small HTTP + JSON helpers (no extra dependencies for .cs3 size)
    // ---------------------------------------------------------------------

    private fun http_call(
        url: String,
        method: String,
        connect_timeout_ms: Int,
        read_timeout_ms: Int,
        body: ByteArray? = null,
    ): Pair<Int, String> {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = connect_timeout_ms
            connection.readTimeout = read_timeout_ms
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            val token = TOKEN
            if (!token.isNullOrBlank()) connection.setRequestProperty("X-Dub-Token", token)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return code to text
        } finally {
            connection.disconnect()
        }
    }

    private fun headers_json(headers: Map<String, String>): String =
        headers.entries.joinToString(",", "{", "}") { (name, value) ->
            quote(name) + ":" + quote(value)
        }

    private fun quote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        builder.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                    } else {
                        builder.append(ch)
                    }
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    private fun json_string_field(body: String, name: String): String? {
        val pattern = Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val match = pattern.find(body) ?: return null
        return unescape_json_string(match.groupValues[1])
    }

    private fun unescape_json_string(value: String): String {
        if (!value.contains('\\')) return value
        val builder = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch != '\\' || index + 1 >= value.length) {
                builder.append(ch)
                index++
                continue
            }
            val next = value[index + 1]
            when (next) {
                '"' -> builder.append('"')
                '\\' -> builder.append('\\')
                '/' -> builder.append('/')
                'b' -> builder.append('\b')
                'f' -> builder.append('\u000C')
                'n' -> builder.append('\n')
                'r' -> builder.append('\r')
                't' -> builder.append('\t')
                'u' -> {
                    val hex = value.substring(index + 2, minOf(index + 6, value.length))
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        builder.append(code.toChar())
                        index += 4
                    }
                }
                else -> builder.append(next)
            }
            index += 2
        }
        return builder.toString()
    }

    private fun sha256_hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            builder.append(String.format(Locale.ROOT, "%02x", byte.toInt() and 0xff))
        }
        return builder.toString()
    }

    private fun language_display(code: String): String = when (code.lowercase(Locale.ROOT)) {
        "en" -> "English"
        "hi" -> "Hindi"
        "ja" -> "Japanese"
        "zh" -> "Chinese"
        else -> code
    }

    private const val MAX_SUBTITLE_BYTES = 2 * 1024 * 1024
    private val subtitle_cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 16
    }
    private val JA_CODES = setOf("ja", "jp", "jpn", "japanese")
    private val ZH_CODES = setOf("zh", "zho", "chi", "cmn", "chinese", "mandarin")
    private val EN_CODES = setOf("en", "eng", "english")
}
