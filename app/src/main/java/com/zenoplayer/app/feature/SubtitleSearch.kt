package com.zenoplayer.app.feature

import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * P-072 — online subtitle search (OpenSubtitles).
 *
 * Best-effort only: when the user enabled automatic subtitle
 * download AND an OpenSubtitles API key is set, the controller
 * asks for a subtitle file for the playing item during the probe
 * phase. No key = the feature is off (nothing is sent anywhere).
 * 4 s timeout; any failure is swallowed silently — playback never
 * waits on a subtitle search.
 *
 * Only the title / year / language leave the device (the search
 * terms the API needs). No URL, no file path, no user identity.
 */
object SubtitleSearch {

    private const val TIMEOUT_MS = 4_000L
    private const val API_BASE = "https://api.opensubtitles.com/api/v1"

    private val http = OkHttpClient.Builder()
        .dns(DnsConfig.currentDns)
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    data class SubtitleHit(
        val downloadUrl: String,
        val language: String,
        val fileName: String
    )

    /** API key present? (Empty = the feature is off.) */
    fun isConfigured(): Boolean = try {
        Prefs.openSubtitlesKey.isNotBlank()
    } catch (_: Exception) {
        false
    }

    /**
     * Search one subtitle file for [title] ([year] when known) in
     * [language] ("fr" / "en" / …). Returns the best hit's
     * download URL, or null. Never throws.
     */
    suspend fun search(
        title: String, year: Int?, language: String
    ): SubtitleHit? {
        val key = try {
            Prefs.openSubtitlesKey
        } catch (_: Exception) {
            ""
        }
        if (key.isBlank() || title.isBlank()) return null
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { searchOnce(title, year, language, key) }
        }
    }

    private fun searchOnce(
        title: String, year: Int?, language: String, key: String
    ): SubtitleHit? {
        return try {
            val query = StringBuilder("$API_BASE/subtitles?query=")
                .append(java.net.URLEncoder.encode(title, "UTF-8"))
                .append("&languages=").append(language)
            if (year != null) query.append("&year=").append(year)
            val req = Request.Builder()
                .url(query.toString())
                .header("Api-Key", key)
                .header("Accept", "application/json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseBestHit(body, language)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Best hit: the first result with a download URL. */
    private fun parseBestHit(body: String, language: String): SubtitleHit? {
        return try {
            val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val attrs = item.optJSONObject("attributes") ?: continue
                val files = attrs.optJSONArray("files") ?: continue
                for (j in 0 until files.length()) {
                    val file = files.optJSONObject(j) ?: continue
                    val url = file.optString("file_url", "")
                    if (url.isNotBlank()) {
                        return SubtitleHit(
                            downloadUrl = url,
                            language = language,
                            fileName = file.optString("file_name", "subtitle.srt")
                        )
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Download a subtitle file's bytes (4 s cap). Null on failure. */
    suspend fun downloadBytes(url: String): ByteArray? {
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url(url).build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        resp.body?.bytes()
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    @Suppress("unused")
    private fun unusedJsonBody(): okhttp3.RequestBody =
        "{}".toRequestBody("application/json".toMediaType())
}
