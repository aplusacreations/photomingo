package com.photohub.app.connectors.googlephotos

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * Google Photos Picker API client. The picker is Google-hosted: we create a session,
 * the user opens its pickerUri in a browser and hand-picks photos, we poll until the
 * selection is committed, then list the picked items and download their originals.
 * Sessions and baseUrls are short-lived (baseUrls ~60 min) — download promptly and
 * re-list once on an expired URL.
 */
class GooglePhotosImporter(
    private val tokenProvider: GooglePhotosTokenProvider,
    private val http: OkHttpClient = OkHttpClient(),
) {

    data class PickerSession(
        val id: String,
        val pickerUri: String,
        val pollIntervalMs: Long,
        val timeoutMs: Long,
    )

    data class PickedItem(
        val id: String,
        val baseUrl: String,
        val filename: String,
        val mimeType: String,
        val createTimeMillis: Long?,
        val isImage: Boolean,
    )

    /** Open a new picker session; the user completes it at [PickerSession.pickerUri]. */
    suspend fun createSession(): PickerSession = withContext(Dispatchers.IO) {
        val request = authorized("$BASE/v1/sessions")
            .post("{}".toRequestBody(null))
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Picker session create ${resp.code}: $text")
            val session = json.decodeFromString(SessionJson.serializer(), text)
            PickerSession(
                id = session.id,
                pickerUri = session.pickerUri,
                pollIntervalMs = parseDurationMs(session.pollingConfig?.pollInterval) ?: 3_000L,
                timeoutMs = parseDurationMs(session.pollingConfig?.timeoutIn) ?: 300_000L,
            )
        }
    }

    /** True once the user has committed their selection in the picker. */
    suspend fun isSelectionDone(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        val request = authorized("$BASE/v1/sessions/$sessionId").build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Picker session poll ${resp.code}: $text")
            json.decodeFromString(SessionJson.serializer(), text).mediaItemsSet
        }
    }

    /** All items the user picked, paged internally. Also used to refresh expired baseUrls. */
    suspend fun listPickedItems(sessionId: String): List<PickedItem> = withContext(Dispatchers.IO) {
        val out = mutableListOf<PickedItem>()
        var pageToken: String? = null
        do {
            val url = buildString {
                append("$BASE/v1/mediaItems?sessionId=$sessionId&pageSize=100")
                pageToken?.let { append("&pageToken=$it") }
            }
            val request = authorized(url).build()
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("Picker list ${resp.code}: $text")
                val page = json.decodeFromString(MediaItemsPage.serializer(), text)
                page.mediaItems.forEach { item ->
                    val file = item.mediaFile ?: return@forEach
                    val createMillis = item.createTime?.let(::parseTimestampMillis)
                    if (createMillis == null) {
                        android.util.Log.i(
                            "PhotoHub",
                            "picker item ${file.filename}: createTime=${item.createTime}",
                        )
                    }
                    out.add(
                        PickedItem(
                            id = item.id,
                            baseUrl = file.baseUrl,
                            filename = file.filename.ifBlank { "google-photo.jpg" },
                            mimeType = file.mimeType.orEmpty(),
                            createTimeMillis = createMillis,
                            isImage = item.type == "PHOTO" ||
                                file.mimeType.orEmpty().startsWith("image/"),
                        ),
                    )
                }
                pageToken = page.nextPageToken
            }
        } while (pageToken != null)
        out
    }

    /**
     * Stream the item's ORIGINAL bytes ("=d") into [dest]. The Authorization header is
     * required — baseUrls are not bearer-token-free. Throws [BaseUrlExpiredException]
     * when the URL has aged out (~60 min) so callers can re-list and retry.
     */
    suspend fun downloadOriginal(item: PickedItem, dest: File): Unit = withContext(Dispatchers.IO) {
        val request = authorized(item.baseUrl + "=d").build()
        http.newCall(request).execute().use { resp ->
            val body = resp.body
            if (resp.code == 403 || resp.code == 401) throw BaseUrlExpiredException(resp.code)
            if (!resp.isSuccessful || body == null) {
                throw IOException("Picker download ${resp.code}: ${resp.body?.string().orEmpty()}")
            }
            dest.sink().buffer().use { it.writeAll(body.source()) }
        }
    }

    /** Best-effort session cleanup; failures are logged, never surfaced. */
    suspend fun deleteSession(sessionId: String): Unit = withContext(Dispatchers.IO) {
        runCatching {
            val request = authorized("$BASE/v1/sessions/$sessionId").delete().build()
            http.newCall(request).execute().use { }
        }.onFailure {
            android.util.Log.w("PhotoHub", "Picker session delete failed", it)
        }
    }

    class BaseUrlExpiredException(code: Int) : IOException("Picker baseUrl rejected ($code)")

    private suspend fun authorized(url: String): Request.Builder =
        Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${tokenProvider.validAccessToken()}")

    private companion object {
        const val BASE = "https://photospicker.googleapis.com"
        val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Google duration strings: "3s", "1.5s", "300s". */
        fun parseDurationMs(value: String?): Long? =
            value?.removeSuffix("s")?.toDoubleOrNull()?.let { (it * 1000).toLong() }

        /** RFC 3339 timestamp, with or without a zone offset ("...Z" or "...-05:00"). */
        fun parseTimestampMillis(value: String): Long? =
            runCatching { Instant.parse(value).toEpochMilli() }
                .recoverCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }
                .getOrNull()
    }
}

// --- JSON models (only the fields we consume) ------------------------------------

@Serializable
private data class SessionJson(
    val id: String = "",
    val pickerUri: String = "",
    val pollingConfig: PollingConfig? = null,
    val mediaItemsSet: Boolean = false,
)

@Serializable
private data class PollingConfig(
    val pollInterval: String? = null,
    val timeoutIn: String? = null,
)

@Serializable
private data class MediaItemsPage(
    val mediaItems: List<PickedMediaItem> = emptyList(),
    val nextPageToken: String? = null,
)

@Serializable
private data class PickedMediaItem(
    val id: String = "",
    val createTime: String? = null,
    val type: String? = null,
    val mediaFile: MediaFileJson? = null,
)

@Serializable
private data class MediaFileJson(
    val baseUrl: String = "",
    val filename: String = "",
    @SerialName("mimeType") val mimeType: String? = null,
)
