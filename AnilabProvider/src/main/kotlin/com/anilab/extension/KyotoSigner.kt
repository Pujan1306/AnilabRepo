package com.anilab.extension

import com.lagradost.cloudstream3.ErrorLoadingException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

private const val KYOTO_HOST = "api.kyotoplayer.com"
private const val KYOTO_APP_ID = "com.kyotoplayer"
private const val KYOTO_APP_VERSION = "137"
private const val KYOTO_OS_VERSION = "36"
private const val KYOTO_CERT_HEX =
    "482a900b2906766b2e8d3cf19fcf6d06d0b6c9569cb6305c9c43200a8e20979e"
private const val KYOTO_SEED_HEX =
    "38559dcba97914a033bd00064d1a7cd3e3b61ca81d7fdd1656587a0d80015afd"

private val SECURE_RANDOM = SecureRandom()
private val DEVICE_MODEL = listOf(
    "Google Pixel 8",
    "Google Pixel 8 Pro",
    "Google Pixel 9",
    "samsung SM-S928B",
    "samsung SM-S931B",
    "OnePlus CPH2581",
).random()

private val KYOTO_KEY: ByteArray by lazy {
    hmacSha256(hexToBytes(KYOTO_SEED_HEX), hexToBytes(KYOTO_CERT_HEX))
}

class KyotoSigner : Interceptor {
    @Volatile
    private var timeOffset = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != KYOTO_HOST) return chain.proceed(request)

        val usedOffset = timeOffset
        val response = chain.proceed(sign(request, usedOffset))
        val serverDate = response.headers.getDate("Date") ?: return response
        val offset = serverDate.time / 1000 - System.currentTimeMillis() / 1000
        timeOffset = offset

        // Like the official client, retry a rejected signature once with the server clock.
        if (response.code != 401 || abs(offset - usedOffset) < 2) return response
        response.close()
        return chain.proceed(sign(request, offset))
    }

    private fun sign(request: Request, offset: Long): Request {
        val ts = (System.currentTimeMillis() / 1000 + offset).toString()
        val nonce = ByteArray(16).also { SECURE_RANDOM.nextBytes(it) }.let {
            android.util.Base64.encodeToString(
                it,
                android.util.Base64.URL_SAFE or
                    android.util.Base64.NO_WRAP or
                    android.util.Base64.NO_PADDING
            )
        }

        val bodyHash = request.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            sha256Hex(buffer.readByteArray())
        } ?: sha256Hex(ByteArray(0))

        val canonical = listOf(
            request.method,
            request.url.encodedPath,
            bodyHash,
            ts,
            nonce,
            KYOTO_APP_VERSION
        ).joinToString("\n")

        val sig = hmacSha256(KYOTO_KEY, canonical.encodeToByteArray()).toHex()

        return request.newBuilder()
            .header("Accept", "application/json")
            .header("User-Agent", "okhttp/4.12.0")
            .header("os-version", KYOTO_OS_VERSION)
            .header("app-id", KYOTO_APP_ID)
            .header("app-version", KYOTO_APP_VERSION)
            .header("device-model", DEVICE_MODEL)
            .header("X-Kyoto-Ts", ts)
            .header("X-Kyoto-Nonce", nonce)
            .header("X-Kyoto-Sig", sig)
            .header("X-Kyoto-Cert", KYOTO_CERT_HEX)
            .build()
    }
}

private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).toHex()

private fun ByteArray.toHex(): String =
    joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

private fun hexToBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

internal val kyotoClient: okhttp3.OkHttpClient = okhttp3.OkHttpClient.Builder()
    .addInterceptor(KyotoSigner())
    // The default dispatcher only allows 5 simultaneous calls per host, which
    // serialises multi-server link loading. Allow the whole server list to be
    // resolved in parallel.
    .dispatcher(
        okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 24
        }
    )
    .connectionPool(okhttp3.ConnectionPool(32, 5, TimeUnit.MINUTES))
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

internal suspend fun kyotoPost(
    path: String,
    fields: Map<String, String>
): String {
    val body = okhttp3.FormBody.Builder().apply {
        fields.forEach { (k, v) -> add(k, v) }
    }.build()

    val request = okhttp3.Request.Builder()
        .url("https://api.kyotoplayer.com$path")
        .post(body)
        .build()

    // Enqueue instead of execute so coroutine timeouts (and page navigation)
    // can actually cancel an in-flight Kyoto request.
    return suspendCancellableCoroutine { continuation ->
        val call = kyotoClient.newCall(request)
        continuation.invokeOnCancellation { runCatching { call.cancel() } }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isCancelled) return
                continuation.resumeWith(
                    Result.failure(
                        ErrorLoadingException(
                            "Kyoto $path failed: ${e.message ?: e.javaClass.simpleName}"
                        )
                    )
                )
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (continuation.isCancelled) return

                    val text = resp.body?.string().orEmpty()
                    when {
                        !resp.isSuccessful -> continuation.resumeWith(
                            Result.failure(
                                ErrorLoadingException("Kyoto $path HTTP ${resp.code}: ${text.take(300)}")
                            )
                        )

                        text.isBlank() -> continuation.resumeWith(
                            Result.failure(ErrorLoadingException("Kyoto $path empty body"))
                        )

                        else -> continuation.resumeWith(Result.success(text))
                    }
                }
            }
        })
    }
}
