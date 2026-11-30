package com.zenoplayer.app.feature

import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.VlcUserAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * P-073 — TMDb posters / metadata (posters only for FILM / SERIES
 * items that have none).
 *
 * Best-effort only: when a TMDb API key is set, the import asks
 * TMDb for a poster + year for a poster-less film/series item.
 * No key = the feature is off (nothing is sent anywhere). Strict
 * budget: at most 50 lookups per import, 2 s each, sequential —
 * a poster lookup never slows an import. Any failure is skipped
 * silently (the item keeps its playlist logo, or none).
 *
 * Only the title (and the media type) leave the device — the
 * search terms the API needs. No URL, no file path, no identity.
 */
object TmdbClient {

    private const val LOOKUP_TIMEOUT_MS = 2_000L
    const val MAX_LOOKUPS_PER_IMPORT = 50

    private const val API_BASE = "https://api.themoviedb.org/3"
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p/w342"

    private val http = OkHttpClient.Builder()
        .dns(DnsConfig.currentDns)
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    data class TmdbHit(val posterUrl: String?, val year: Int?)

    /** API key present? (Empty = the feature is off.) */
    fun isConfigured(): Boolean = try {
        Prefs.tmdbKey.isNotBlank()
    } catch (_: Exception) {
        false
    }

    /**
     * Look up [title] as a movie or a TV show. Returns the poster
     * URL + year, or null. Never throws.
     */
    suspend fun lookup(title: String, isSeries: Boolean): TmdbHit? {
        val key = try {
            Prefs.tmdbKey
        } catch (_: Exception) {
            ""
        }
        if (key.isBlank() || title.isBlank()) return null
        return withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
            withContext(Dispatchers.IO) { lookupOnce(title, isSeries, key) }
        }
    }

    private fun lookupOnce(title: String, isSeries: Boolean, key: String): TmdbHit? {
        return try {
            val kind = if (isSeries) "tv" else "movie"
            val url = "$API_BASE/search/$kind?api_key=$key&query=" +
                java.net.URLEncoder.encode(title, "UTF-8") +
                "&language=fr-FR&page=1"
            val req = Request.Builder().url(url)
                .header("Accept", "application/json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseFirst(body, isSeries)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseFirst(body: String, isSeries: Boolean): TmdbHit? {
        return try {
            val results = JSONObject(body).optJSONArray("results") ?: return null
            if (results.length() == 0) return null
            val first = results.optJSONObject(0) ?: return null
            val posterPath = first.optString("poster_path", "")
            val date = first.optString(
                if (isSeries) "first_air_date" else "release_date", ""
            )
            TmdbHit(
                posterUrl = if (posterPath.isNotBlank()) "$IMAGE_BASE$posterPath" else null,
                year = date.take(4).toIntOrNull()
            )
        } catch (_: Exception) {
            null
        }
    }
}
