package com.donghualand.extension

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * In-Cloudstream installer and setup launcher for the optional DubbingV3
 * Android engine app.
 *
 * Cloudstream cannot synthesize speech itself, so the extension:
 *  1. downloads the pinned DubbingV3 engine APK from the AnilabRepo GitHub
 *     release into Cloudstream's cache and verifies exact size + SHA-256,
 *  2. exposes it through the host app's own FileProvider
 *     (`<packageName>.provider`, cache-path '.') and opens Android's package
 *     installer,
 *  3. deep-links into DubbingV3's exported MainActivity
 *     (`EXTRA_CLOUDSTREAM_SETUP` + `EXTRA_SETUP_PACKS` + `EXTRA_START_BRIDGE`)
 *     so the engine app downloads its own model packs (Android 11+ forbids
 *     another app from writing into its external files dir) and starts the
 *     localhost bridge on 127.0.0.1:47653.
 *
 * Only framework views and reflection are used so the extension still
 * compiles against the Cloudstream stub jar without an AndroidX dependency.
 */
internal object EngineSetup {
    const val ENGINE_PACKAGE = "com.dubbingv3.app"
    const val ENGINE_ACTIVITY = "com.dubbingv3.app.MainActivity"
    const val ENGINE_VERSION_CODE = 2L
    const val ENGINE_VERSION_NAME = "0.2.0"

    // Pinned release asset (Pujan1306/AnilabRepo release dubbingv3-v0.2.0).
    const val ENGINE_RELEASE_TAG = "dubbingv3-v0.2.0"
    const val ENGINE_ASSET_NAME = "dubbingv3-0.2.0.apk"
    const val ENGINE_APK_SIZE = 135_360_249L
    const val ENGINE_APK_SHA256 = "a3b3e139731b57ceac217a0b670cecd2877943688f88691182315004bcffa840"
    const val ENGINE_APK_URL =
        "https://github.com/Pujan1306/AnilabRepo/releases/download/$ENGINE_RELEASE_TAG/$ENGINE_ASSET_NAME"
    const val ENGINE_RELEASE_URL =
        "https://github.com/Pujan1306/AnilabRepo/releases/tag/$ENGINE_RELEASE_TAG"

    // Must match com.dubbingv3.app.CloudstreamSetup in the DubbingV3 app.
    const val EXTRA_CLOUDSTREAM_SETUP = "com.dubbingv3.app.extra.CLOUDSTREAM_SETUP"
    const val EXTRA_SETUP_PACKS = "com.dubbingv3.app.extra.SETUP_PACKS"
    const val EXTRA_OPEN_MODELS = "com.dubbingv3.app.extra.OPEN_MODELS"
    const val EXTRA_START_BRIDGE = "com.dubbingv3.app.extra.START_BRIDGE"

    private data class PackInfo(val id: String, val label: String, val bytes: Long)

    // Byte totals from the app's bundled manifests (assets/models/*.json).
    private val PACK_INFO = linkedMapOf(
        "kokoro-82m-litert-cpu" to PackInfo(
            "kokoro-82m-litert-cpu",
            "Kokoro-82M TTS (LiteRT CPU)",
            294_783_298L,
        ),
        "kokoro-82m-litert-gpu" to PackInfo(
            "kokoro-82m-litert-gpu",
            "Kokoro-82M TTS (LiteRT GPU)",
            294_750_530L,
        ),
        "opus-mt-ja-en" to PackInfo(
            "opus-mt-ja-en",
            "OPUS-MT Japanese to English",
            235_785_279L,
        ),
        "opus-mt-zh-en" to PackInfo(
            "opus-mt-zh-en",
            "OPUS-MT Chinese to English",
            249_118_554L,
        ),
        "opus-mt-en-hi" to PackInfo(
            "opus-mt-en-hi",
            "OPUS-MT English to Hindi",
            240_103_743L,
        ),
    )

    private data class EngineStatus(
        val installed: Boolean,
        val versionName: String?,
        val versionCode: Long?,
    )

    private class DownloadCancelledException : Exception("cancelled")

    fun show(context: Context, setupPacks: List<String>) {
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val status = engineStatus(app)
        val upToDate = status.installed && (status.versionCode ?: 0L) >= ENGINE_VERSION_CODE

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun addText(
            text: CharSequence,
            size: Float,
            bold: Boolean = false,
            alpha: Float = 1f,
            topMargin: Int = 0,
        ): TextView {
            val view = TextView(context).apply {
                this.text = text
                textSize = size
                this.alpha = alpha
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setTextIsSelectable(false)
            }
            root.addView(
                view,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    this.topMargin = dp(topMargin)
                },
            )
            return view
        }
        fun addButton(
            label: String,
            enabled: Boolean,
            bold: Boolean = false,
            onClick: () -> Unit,
        ): Button {
            val button = Button(context).apply {
                text = label
                setAllCaps(false)
                textSize = 15f
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.45f
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setOnClickListener { if (isEnabled) onClick() }
            }
            root.addView(
                button,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(8)
                },
            )
            return button
        }

        lateinit var dialog: AlertDialog

        val installLabel = when {
            !status.installed -> "Download & install engine (${formatMb(ENGINE_APK_SIZE)})"
            !upToDate -> "Update engine to v$ENGINE_VERSION_NAME (${formatMb(ENGINE_APK_SIZE)})"
            else -> "Reinstall engine (v$ENGINE_VERSION_NAME)"
        }
        val engineLine = when {
            !status.installed -> "Not installed · required v$ENGINE_VERSION_NAME"
            else -> buildString {
                append("Installed · v").append(status.versionName ?: "?")
                append(" (code ").append(status.versionCode ?: 0L).append(")")
                append(if (upToDate) " · up to date" else " · update required")
            }
        }

        addText("Engine", 13f, bold = true, alpha = 0.7f)
        addText("App: $engineLine\nPackage: $ENGINE_PACKAGE", 15f)

        addText("Bridge", 13f, bold = true, alpha = 0.7f, topMargin = 10)
        val bridgeText = addText("Checking http://127.0.0.1:47653 …", 15f)

        addText(
            when {
                !status.installed ->
                    "Install the engine first. Android will ask you to confirm the install and, " +
                        "on newer versions, allow installs from CloudStream."
                !upToDate ->
                    "Update to v$ENGINE_VERSION_NAME first to enable one-tap pack setup from CloudStream."
                else ->
                    "Setup downloads the required model packs with SHA-256 verification, then starts " +
                        "the localhost bridge. Reopen an episode in CloudStream to attach the AI dub."
            },
            13f,
            alpha = 0.75f,
            topMargin = 12,
        )

        val installButton = addButton(installLabel, enabled = true, bold = true) {
            dialog.dismiss()
            confirmInstall(context, app)
        }
        addButton("Set up packs & start bridge", enabled = upToDate) {
            dialog.dismiss()
            launchEngine(context, app, setup = true, setupPacks = setupPacks)
        }
        addButton("Model packs & bridge settings", enabled = upToDate) {
            dialog.dismiss()
            launchEngine(context, app, openModels = true)
        }
        addButton("Open DubbingV3", enabled = status.installed) {
            dialog.dismiss()
            launchEngine(context, app)
        }
        addButton("Open release page (manual install)", enabled = true) {
            dialog.dismiss()
            openBrowser(context, ENGINE_RELEASE_URL)
        }

        val packInfos = setupPacks.mapNotNull { PACK_INFO[it] }
        val packTotal = packInfos.sumOf { it.bytes }
        addText(
            "Setup downloads ${formatMb(packTotal)} of model packs:\n" +
                packInfos.joinToString("\n") { "• ${it.label} — ${formatMb(it.bytes)}" } +
                "\n\nPinned APK: $ENGINE_ASSET_NAME · ${formatMb(ENGINE_APK_SIZE)} · " +
                "SHA-256 ${ENGINE_APK_SHA256.take(16)}…\n" +
                "Downloads come from the Pujan1306/AnilabRepo GitHub release ($ENGINE_RELEASE_TAG). " +
                "Video, subtitles and audio never leave this device.",
            12.5f,
            alpha = 0.7f,
            topMargin = 14,
        )

        dialog = AlertDialog.Builder(context)
            .setTitle("DubbingV3 engine")
            .setView(
                ScrollView(context).apply {
                    addView(
                        root,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                },
            )
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnShowListener { installButton.requestFocus() }
        dialog.show()

        probeBridge(app) { result ->
            postUi(handler) {
                if (dialog.isShowing) bridgeText.text = "Bridge: $result"
            }
        }
    }

    // -----------------------------------------------------------------
    // Engine APK download + installer
    // -----------------------------------------------------------------

    private fun confirmInstall(context: Context, app: Context) {
        val message = buildString {
            append("Download DubbingV3 engine v$ENGINE_VERSION_NAME ($ENGINE_ASSET_NAME)?\n\n")
            append("Size: ${formatMb(ENGINE_APK_SIZE)} (${ENGINE_APK_SIZE} bytes)\n")
            append("Source: $ENGINE_APK_URL\n")
            append("SHA-256: $ENGINE_APK_SHA256\n\n")
            append("CloudStream verifies the exact size and SHA-256 before opening Android's installer. ")
            append("A previously downloaded verified copy in CloudStream's cache is reused. ")
            append("Android may ask you to allow installs from CloudStream and to confirm the installation.")
        }
        AlertDialog.Builder(context)
            .setTitle("Install DubbingV3 engine")
            .setMessage(message)
            .setPositiveButton("Download") { _, _ -> startEngineDownload(context, app) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startEngineDownload(context: Context, app: Context) {
        val handler = Handler(Looper.getMainLooper())
        val cancelled = AtomicBoolean(false)
        val activeConnection = AtomicReference<HttpURLConnection?>(null)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val status = TextView(context).apply {
            textSize = 15f
            text = "Preparing download…"
        }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        layout.addView(
            status,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        layout.addView(
            bar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
            },
        )
        val dialog = AlertDialog.Builder(context)
            .setTitle("DubbingV3 engine v$ENGINE_VERSION_NAME")
            .setView(
                ScrollView(context).apply {
                    addView(
                        layout,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                },
            )
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                cancelled.set(true)
                try {
                    activeConnection.get()?.disconnect()
                } catch (_: Throwable) {
                }
            }
            .create()
        dialog.show()

        val targetName = "dubbingv3-engine-$ENGINE_VERSION_NAME.apk"
        val target = File(app.cacheDir, targetName)
        val part = File(app.cacheDir, "$targetName.part")

        Thread({
            fun postProgress(percent: Int, text: String, indeterminate: Boolean = false) {
                postUi(handler) {
                    if (!dialog.isShowing) return@postUi
                    status.text = text
                    bar.isIndeterminate = indeterminate
                    if (!indeterminate) bar.progress = percent.coerceIn(0, 100) * 10
                }
            }

            try {
                app.cacheDir.listFiles()
                    ?.filter {
                        it.name.startsWith("dubbingv3-engine-") &&
                            it.name != target.name &&
                            it.name != part.name
                    }
                    ?.forEach { it.delete() }

                postProgress(0, "Checking for a verified cached copy…", indeterminate = true)
                val cachedOk = target.isFile &&
                    target.length() == ENGINE_APK_SIZE &&
                    sha256Hex(target).equals(ENGINE_APK_SHA256, ignoreCase = true)
                if (cachedOk) {
                    postUi(handler) {
                        try {
                            dialog.dismiss()
                        } catch (_: Throwable) {
                        }
                        installOrPrompt(context, app, target)
                    }
                    return@Thread
                }
                if (target.exists()) target.delete()
                if (part.exists()) part.delete()

                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastUi = 0L
                postProgress(0, "Connecting to GitHub…\n0.0 / ${formatMb(ENGINE_APK_SIZE)} (0%)")
                val connection = (URL(ENGINE_APK_URL).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "CloudStream-AnilabEngineSetup/1.0")
                    setRequestProperty("Accept", "application/octet-stream")
                }
                activeConnection.set(connection)
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) throw IOException("HTTP $code from $ENGINE_APK_URL")
                    val declared = try {
                        connection.contentLengthLong
                    } catch (_: Throwable) {
                        -1L
                    }
                    if (declared > 0 && declared != ENGINE_APK_SIZE) {
                        throw IOException(
                            "server announced $declared bytes but the pinned APK is $ENGINE_APK_SIZE bytes",
                        )
                    }
                    connection.inputStream.use { input ->
                        FileOutputStream(part).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled.get()) throw DownloadCancelledException()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                downloaded += read
                                if (downloaded > ENGINE_APK_SIZE) {
                                    throw IOException(
                                        "download exceeded the pinned size of $ENGINE_APK_SIZE bytes",
                                    )
                                }
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastUi >= 350 || downloaded == ENGINE_APK_SIZE) {
                                    lastUi = now
                                    val percent = ((downloaded * 100) / ENGINE_APK_SIZE)
                                        .toInt()
                                        .coerceIn(0, 100)
                                    postProgress(
                                        percent,
                                        "Downloading DubbingV3 engine…\n" +
                                            "${formatMb(downloaded)} / ${formatMb(ENGINE_APK_SIZE)} ($percent%)",
                                    )
                                }
                            }
                            output.fd.sync()
                        }
                    }
                } finally {
                    activeConnection.set(null)
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                }

                if (cancelled.get()) throw DownloadCancelledException()
                if (downloaded != ENGINE_APK_SIZE) {
                    throw IOException(
                        "size mismatch: downloaded $downloaded bytes, expected $ENGINE_APK_SIZE",
                    )
                }
                val actual = hex(digest.digest())
                if (!actual.equals(ENGINE_APK_SHA256, ignoreCase = true)) {
                    throw IOException("SHA-256 mismatch: got $actual, expected $ENGINE_APK_SHA256")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    throw IOException("could not move verified APK into CloudStream's cache")
                }
                postProgress(100, "Verified SHA-256. Opening Android installer…")
                postUi(handler) {
                    try {
                        dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    installOrPrompt(context, app, target)
                }
            } catch (_: DownloadCancelledException) {
                part.delete()
                postUi(handler) {
                    try {
                        dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    Toast.makeText(app, "DubbingV3 engine download cancelled.", Toast.LENGTH_SHORT).show()
                }
            } catch (exc: Throwable) {
                part.delete()
                if (cancelled.get()) {
                    postUi(handler) {
                        try {
                            dialog.dismiss()
                        } catch (_: Throwable) {
                        }
                        Toast.makeText(app, "DubbingV3 engine download cancelled.", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    postUi(handler) {
                        try {
                            dialog.dismiss()
                        } catch (_: Throwable) {
                        }
                        showDownloadError(context, exc.message ?: exc.javaClass.simpleName)
                    }
                }
            }
        }, "dubbingv3-engine-download").apply {
            isDaemon = true
            start()
        }
    }

    private fun showDownloadError(context: Context, detail: String) {
        val app = context.applicationContext
        AlertDialog.Builder(context)
            .setTitle("Engine download failed")
            .setMessage(
                "$detail\n\nNothing was installed. Check your connection and try again, or download " +
                    "the APK manually from the release page:\n$ENGINE_RELEASE_URL",
            )
            .setPositiveButton("Retry") { _, _ -> startEngineDownload(context, app) }
            .setNeutralButton("Release page") { _, _ -> openBrowser(context, ENGINE_RELEASE_URL) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun installOrPrompt(context: Context, app: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val allowed = try {
                app.packageManager.canRequestPackageInstalls()
            } catch (_: Throwable) {
                true
            }
            if (!allowed) {
                AlertDialog.Builder(context)
                    .setTitle("Allow installs from CloudStream")
                    .setMessage(
                        "Android needs your permission before CloudStream can install the DubbingV3 engine.\n\n" +
                            "Tap Open settings, enable \"Allow from this source\", then return to CloudStream " +
                            "and tap Download & install engine again. The verified APK stays cached, so it will " +
                            "not be downloaded twice.",
                    )
                    .setPositiveButton("Open settings") { _, _ -> openUnknownSourcesSettings(context, app) }
                    .setNegativeButton("Close", null)
                    .show()
                return
            }
        }
        val uri = fileProviderUri(app, apkFile)
        if (uri == null) {
            showInstallError(
                context,
                "CloudStream's FileProvider could not expose the downloaded APK.",
            )
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        try {
            context.startActivity(intent)
            Toast.makeText(
                app,
                "Finish the install in Android's dialog, then reopen DubbingV3 engine settings to run setup.",
                Toast.LENGTH_LONG,
            ).show()
        } catch (exc: Throwable) {
            showInstallError(context, exc.message ?: exc.javaClass.simpleName)
        }
    }

    private fun openUnknownSourcesSettings(context: Context, app: Context) {
        val candidates = ArrayList<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates.add(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}"),
                ),
            )
        }
        candidates.add(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${app.packageName}"),
            ),
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Throwable) {
            }
        }
        Toast.makeText(
            app,
            "Open Android Settings > Apps > CloudStream > Install unknown apps and allow it.",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showInstallError(context: Context, detail: String) {
        AlertDialog.Builder(context)
            .setTitle("Could not open Android installer")
            .setMessage(
                "$detail\n\nYou can still install the engine manually from the release page:\n$ENGINE_RELEASE_URL",
            )
            .setPositiveButton("Open release page") { _, _ -> openBrowser(context, ENGINE_RELEASE_URL) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun fileProviderUri(app: Context, file: File): Uri? {
        return try {
            val loader = app.classLoader ?: EngineSetup::class.java.classLoader
            val cls = Class.forName("androidx.core.content.FileProvider", false, loader)
            val method = cls.getMethod(
                "getUriForFile",
                Context::class.java,
                String::class.java,
                File::class.java,
            )
            method.invoke(null, app, "${app.packageName}.provider", file) as? Uri
        } catch (_: Throwable) {
            null
        }
    }

    // -----------------------------------------------------------------
    // Deep-link into DubbingV3 (setup packs + bridge)
    // -----------------------------------------------------------------

    private fun launchEngine(
        context: Context,
        app: Context,
        setup: Boolean = false,
        openModels: Boolean = false,
        startBridge: Boolean = false,
        setupPacks: List<String> = emptyList(),
    ) {
        val status = engineStatus(app)
        if (!status.installed) {
            showMessage(
                context,
                "Engine not installed",
                "Install the DubbingV3 engine first from the DubbingV3 engine settings dialog.",
            )
            return
        }
        if ((setup || openModels) && (status.versionCode ?: 0L) < ENGINE_VERSION_CODE) {
            showMessage(
                context,
                "Engine update required",
                "Installed DubbingV3 ${status.versionName ?: "?"} is older than v$ENGINE_VERSION_NAME. " +
                    "Install the update first, then one-tap setup can download model packs and start the bridge.",
            )
            return
        }
        if (setup) {
            val valid = setupPacks.filter { it in PACK_INFO }
            if (valid.isEmpty()) {
                showMessage(
                    context,
                    "No packs requested",
                    "This extension build has no setup packs configured.",
                )
                return
            }
        }
        val intent = Intent().apply {
            setClassName(ENGINE_PACKAGE, ENGINE_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            when {
                setup -> {
                    putExtra(EXTRA_CLOUDSTREAM_SETUP, true)
                    putStringArrayListExtra(EXTRA_SETUP_PACKS, ArrayList(setupPacks.filter { it in PACK_INFO }))
                    putExtra(EXTRA_START_BRIDGE, true)
                }
                openModels -> putExtra(EXTRA_OPEN_MODELS, true)
                startBridge -> putExtra(EXTRA_START_BRIDGE, true)
            }
        }
        try {
            context.startActivity(intent)
        } catch (exc: Throwable) {
            showMessage(
                context,
                "Could not open DubbingV3",
                "${exc.message ?: exc.javaClass.simpleName}\n\n" +
                    "You can open the app manually, or reinstall it from $ENGINE_RELEASE_URL",
            )
        }
    }

    // -----------------------------------------------------------------
    // Status + helpers
    // -----------------------------------------------------------------

    private fun engineStatus(app: Context): EngineStatus {
        return try {
            @Suppress("DEPRECATION")
            val info = app.packageManager.getPackageInfo(ENGINE_PACKAGE, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            EngineStatus(true, info.versionName, code)
        } catch (_: Throwable) {
            EngineStatus(false, null, null)
        }
    }

    private fun probeBridge(app: Context, onResult: (String) -> Unit) {
        Thread({
            val value = try {
                val connection = (URL("${DubBridge.BASE_URL}/v1/health").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 450
                    readTimeout = 700
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "CloudStream-AnilabEngineSetup/1.0")
                }
                try {
                    val code = connection.responseCode
                    if (code == 200) {
                        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            val builder = StringBuilder()
                            val buffer = CharArray(1024)
                            var total = 0
                            while (total < 8192) {
                                val read = reader.read(buffer, 0, minOf(buffer.size, 8192 - total))
                                if (read < 0) break
                                builder.append(buffer, 0, read)
                                total += read
                            }
                            builder.toString()
                        }
                        if (Regex("\"ok\"\\s*:\\s*true").containsMatchIn(body)) {
                            val engine = Regex("\"engine\"\\s*:\\s*\"([^\"]{1,80})\"")
                                .find(body)?.groupValues?.get(1)
                            val version = Regex("\"version\"\\s*:\\s*\"([^\"]{1,40})\"")
                                .find(body)?.groupValues?.get(1)
                            when {
                                !engine.isNullOrBlank() -> "Online · $engine"
                                !version.isNullOrBlank() -> "Online · v$version"
                                else -> "Online"
                            }
                        } else {
                            "Unexpected health response (HTTP 200)"
                        }
                    } else {
                        "Offline (HTTP $code)"
                    }
                } finally {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
                "Offline · no bridge on 127.0.0.1:47653"
            }
            onResult(value)
        }, "dubbingv3-bridge-probe").apply {
            isDaemon = true
            start()
        }
    }

    private fun openBrowser(context: Context, url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(
                context.applicationContext,
                "No browser available. Open $url manually.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showMessage(context: Context, title: String, message: String) {
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun postUi(handler: Handler, action: () -> Unit) {
        handler.post {
            try {
                action()
            } catch (_: WindowManager.BadTokenException) {
            } catch (_: IllegalStateException) {
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(hexChars[value ushr 4])
            out.append(hexChars[value and 0x0F])
        }
        return out.toString()
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
}
