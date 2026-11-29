package com.zenoplayer.app.data

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Repositories: device videos (MediaStore), Stalker portal, XMLTV EPG,
 * OpenSubtitles, TMDb posters.
 *
 * Honest limits (also in the plan §28-33): OpenSubtitles and TMDb need
 * an API key, entered in Settings; without a key those features stay
 * off and the app never pretends they work. Subtitle files (.srt/.ass/
 * .vtt) next to a video are always found locally, no key needed.
 */
object MediaStoreRepository {

    suspend fun scanDeviceVideos(context: Context): List<LibraryItemEntity> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<LibraryItemEntity>()
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.TITLE,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME
            )
            val cursor = context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, null, null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            ) ?: return@withContext out
            cursor.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val titleCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.TITLE)
                val nameCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val bucketCol = it.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                while (it.moveToNext()) {
                    val id = it.getLong(idCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id
                    ).toString()
                    val title = it.getString(titleCol)
                        ?: it.getString(nameCol)?.substringBeforeLast('.')
                        ?: "Vidéo"
                    out += LibraryItemEntity(
                        id = "device-$id",
                        title = title,
                        kind = ContentKind.VIDEO.name,
                        uri = uri,
                        category = it.getString(bucketCol),
                        posterUrl = null,
                        posterPath = null,
                        durationMs = it.getLong(durCol),
                        year = null,
                        synopsis = null,
                        sourceId = null,
                        seriesId = null,
                        season = null,
                        episode = null
                    )
                }
            }
            out
        }
}

/** Minimal Stalker portal client (MAC-based, plan §5). */
object StalkerClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class StalkerChannel(
        val id: String, val name: String, val url: String,
        val logo: String?, val category: String?
    )

    suspend fun handshake(portalUrl: String, mac: String): String? =
        withContext(Dispatchers.IO) {
            val url = portalUrl.trimEnd('/') +
                "/portal.php?action=handshake&type=stb&token=&mac=" +
                mac.uppercase()
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (QtEmbedded; U; Linux; C)")
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val token = json.optJSONObject("js")?.optString("token")
                    if (token.isNullOrBlank()) null else token
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun channels(
        portalUrl: String, mac: String, token: String
    ): List<StalkerChannel> = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("action", "get_ordered_list")
            .add("type", "itv")
            .add("JsHttpRequest", "1-xml")
            .build()
        val req = Request.Builder()
            .url(portalUrl.trimEnd('/') + "/portal.php")
            .header("Authorization", "Bearer $token")
            .header("Cookie", "mac=$mac; stb_lang=fr; timezone=Europe/Paris")
            .post(form)
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("js")?.optJSONArray("data") ?: return@withContext emptyList()
                val out = mutableListOf<StalkerChannel>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out += StalkerChannel(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        url = o.optString("cmd"),
                        logo = o.optString("logo").takeIf { it.isNotBlank() },
                        category = o.optString("tv_genre_id").takeIf { it.isNotBlank() }
                    )
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/** XMLTV EPG parser (plan §5): current + next programme per channel. */
object EpgParser {

    data class Program(val title: String, val startMs: Long, val stopMs: Long)

    fun parse(xml: String, channelId: String): List<Program> {
        val out = mutableListOf<Program>()
        try {
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            val doc = factory.newDocumentBuilder()
                .parse(xml.byteInputStream())
            val nodes = doc.getElementsByTagName("programme")
            val fmt = java.text.SimpleDateFormat(
                "yyyyMMddHHmmss Z", java.util.Locale.US
            )
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? org.w3c.dom.Element ?: continue
                if (el.getAttribute("channel") != channelId) continue
                val title = el.getElementsByTagName("title").item(0)?.textContent ?: continue
                val start = runCatching {
                    fmt.parse(el.getAttribute("start"))?.time ?: 0L
                }.getOrDefault(0L)
                val stop = runCatching {
                    fmt.parse(el.getAttribute("stop"))?.time ?: 0L
                }.getOrDefault(0L)
                out += Program(title, start, stop)
            }
        } catch (_: Exception) {
        }
        return out.sortedBy { it.startMs }
    }
}

/** OpenSubtitles REST client — needs an API key from Settings (off by default). */
object SubtitleDownloader {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class SubtitleResult(val language: String, val fileName: String, val downloadUrl: String)

    suspend fun search(
        apiKey: String, query: String, languages: String = "fr,en,ar"
    ): List<SubtitleResult> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext emptyList()
        val url = "https://api.opensubtitles.com/api/v1/subtitles" +
            "?query=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&languages=$languages"
        val req = Request.Builder().url(url)
            .header("Api-Key", apiKey)
            .header("User-Agent", "ZenoPlayer v1.0.0")
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("data") ?: return@withContext emptyList()
                val out = mutableListOf<SubtitleResult>()
                for (i in 0 until arr.length()) {
                    val attrs = arr.optJSONObject(i)?.optJSONObject("attributes") ?: continue
                    val file = attrs.optJSONArray("files")?.optJSONObject(0) ?: continue
                    out += SubtitleResult(
                        language = attrs.optString("language"),
                        fileName = file.optString("file_name"),
                        downloadUrl = attrs.optString("download_url")
                    )
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun downloadToFile(url: String, dest: java.io.File): Boolean =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext false
                    dest.outputStream().use { out ->
                        resp.body?.byteStream()?.copyTo(out)
                    }
                    true
                }
            } catch (_: Exception) {
                false
            }
        }
}

/** TMDb posters/metadata — needs an API key from Settings (off by default). */
object TmdbClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class TmdbResult(
        val title: String, val posterPath: String?, val year: Int?, val overview: String?
    )

    suspend fun searchMovie(apiKey: String, query: String): TmdbResult? =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext null
            val url = "https://api.themoviedb.org/3/search/movie" +
                "?api_key=$apiKey&language=fr-FR" +
                "&query=${java.net.URLEncoder.encode(query, "UTF-8")}"
            val req = Request.Builder().url(url).build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val first = json.optJSONArray("results")?.optJSONObject(0)
                        ?: return@withContext null
                    TmdbResult(
                        title = first.optString("title"),
                        posterPath = first.optString("poster_path")
                            .takeIf { it.isNotBlank() }
                            ?.let { "https://image.tmdb.org/t/p/w342$it" },
                        year = first.optString("release_date").take(4).toIntOrNull(),
                        overview = first.optString("overview").takeIf { it.isNotBlank() }
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
}
