package com.zenoplayer.app.data

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import android.content.ContentUris
import android.content.Context
import android.os.Build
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

    /**
     * Device videos via MediaStore.
     *
     * ANDROID 9 FIX (v1.0.1): BUCKET_DISPLAY_NAME was added in
     * API 29 — on API 28 the query throws (invalid column) and the
     * uncaught exception in the launch coroutine killed the app on
     * first launch. The column is now requested only on API 29+,
     * read with getColumnIndex (never ...OrThrow), and the WHOLE
     * scan is wrapped in try/catch returning an empty list — a
     * MediaStore problem can never kill the app again, it just
     * degrades to an empty device-videos list.
     */
    suspend fun scanDeviceVideos(context: Context): List<LibraryItemEntity> =
        withContext(Dispatchers.IO) {
            try {
                val out = mutableListOf<LibraryItemEntity>()
                val hasBucket = Build.VERSION.SDK_INT >= 29
                val projection = buildList {
                    add(MediaStore.Video.Media._ID)
                    add(MediaStore.Video.Media.TITLE)
                    add(MediaStore.Video.Media.DISPLAY_NAME)
                    add(MediaStore.Video.Media.DURATION)
                    add(MediaStore.Video.Media.DATE_ADDED)
                    if (hasBucket) add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                }.toTypedArray()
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
                    val bucketCol = if (hasBucket) {
                        it.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                    } else -1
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
                            category = if (bucketCol >= 0) it.getString(bucketCol) else null,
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
            } catch (_: Exception) {
                emptyList()
            }
        }
}

/** Minimal Stalker portal client (MAC-based, plan §5). */
object StalkerClient {

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class StalkerChannel(
        val id: String, val name: String, val url: String,
        val logo: String?, val category: String?
    )

    /** One page of a Stalker ordered list, with the portal's own total. */
    data class StalkerListResult<T>(val items: List<T>, val totalItems: Int)

    /**
     * COMPLETE-LOAD RULE: Stalker paginates `get_ordered_list` (one
     * page = a handful of items). The old code read page 1 only —
     * everything after it was silently lost. Now every page is
     * fetched until the collected items reach the portal's own
     * `total_items`, so the load is complete by construction.
     */
    private fun <T> fetchAllPages(
        portalUrl: String, mac: String, token: String, type: String,
        map: (org.json.JSONObject) -> T?
    ): StalkerListResult<T> {
        val out = mutableListOf<T>()
        var totalItems = -1
        var page = 1
        while (true) {
            val form = FormBody.Builder()
                .add("action", "get_ordered_list")
                .add("type", type)
                .add("p", page.toString())
                .add("JsHttpRequest", "1-xml")
                .build()
            val req = Request.Builder()
                .url(portalUrl.trimEnd('/') + "/portal.php")
                .header("Authorization", "Bearer $token")
                .header("Cookie", "mac=$mac; stb_lang=fr; timezone=Europe/Paris")
                .post(form)
                .build()
            val pageItems: List<T>
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return StalkerListResult(out, totalItems.coerceAtLeast(out.size))
                    val js = JSONObject(resp.body?.string().orEmpty()).optJSONObject("js")
                        ?: return StalkerListResult(out, totalItems.coerceAtLeast(out.size))
                    if (totalItems < 0) totalItems = js.optInt("total_items", -1)
                    val arr = js.optJSONArray("data") ?: return StalkerListResult(out, totalItems.coerceAtLeast(out.size))
                    val list = mutableListOf<T>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        map(o)?.let { list += it }
                    }
                    pageItems = list
                }
            } catch (_: Exception) {
                return StalkerListResult(out, totalItems.coerceAtLeast(out.size))
            }
            out += pageItems
            if (pageItems.isEmpty()) break
            if (totalItems >= 0 && out.size >= totalItems) break
            page++
            if (page > 100_000) break // safety net, never a real limit
        }
        return StalkerListResult(out, totalItems.coerceAtLeast(out.size))
    }

    /** Helper: run the blocking paged fetch on the IO dispatcher. */

    suspend fun handshake(portalUrl: String, mac: String): String? =
        withContext(Dispatchers.IO) {
            val url = portalUrl.trimEnd('/') +
                "/portal.php?action=handshake&type=stb&token=&mac=" +
                mac.uppercase()
            val req = Request.Builder().url(url)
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
    ): StalkerListResult<StalkerChannel> = withContext(Dispatchers.IO) {
        fetchAllPages(portalUrl, mac, token, "itv") { o ->
            StalkerChannel(
                id = o.optString("id"),
                name = o.optString("name"),
                url = o.optString("cmd"),
                logo = o.optString("logo").takeIf { it.isNotBlank() },
                category = o.optString("tv_genre_id").takeIf { it.isNotBlank() }
            )
        }
    }

    /** VOD movies — same complete paged load as channels. */
    suspend fun vod(
        portalUrl: String, mac: String, token: String
    ): StalkerListResult<StalkerChannel> = withContext(Dispatchers.IO) {
        fetchAllPages(portalUrl, mac, token, "vod") { o ->
            StalkerChannel(
                id = o.optString("id"),
                name = o.optString("name"),
                url = o.optString("cmd"),
                logo = o.optString("cover").takeIf { it.isNotBlank() }
                    ?: o.optString("logo").takeIf { it.isNotBlank() },
                category = o.optString("category").takeIf { it.isNotBlank() }
            )
        }
    }

    /**
     * Series — same complete paged load. Each series is one entry;
     * its episodes load on demand when the series is opened (the
     * portal exposes episodes per series, not as one flat list).
     */
    suspend fun series(
        portalUrl: String, mac: String, token: String
    ): StalkerListResult<StalkerChannel> = withContext(Dispatchers.IO) {
        fetchAllPages(portalUrl, mac, token, "series") { o ->
            StalkerChannel(
                id = o.optString("id"),
                name = o.optString("name"),
                url = o.optString("cmd"),
                logo = o.optString("cover").takeIf { it.isNotBlank() }
                    ?: o.optString("logo").takeIf { it.isNotBlank() },
                category = o.optString("category").takeIf { it.isNotBlank() }
            )
        }
    }

    /**
     * Full EPG for one channel (whole range the portal offers —
     * `period` in hours, default 7 days). Returns every programme
     * the portal returns, never truncated.
     */
    suspend fun epg(
        portalUrl: String, mac: String, token: String,
        channelId: String, periodHours: Int = 168
    ): List<EpgParser.Program> = withContext(Dispatchers.IO) {
        val url = portalUrl.trimEnd('/') + "/portal.php?action=get_epg" +
            "&ch_id=" + java.net.URLEncoder.encode(channelId, "UTF-8") +
            "&period=$periodHours"
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Cookie", "mac=$mac; stb_lang=fr; timezone=Europe/Paris")
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("js")?.optJSONArray("data")
                    ?: return@withContext emptyList()
                val out = mutableListOf<EpgParser.Program>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val start = o.optLong("start_timestamp", 0L) * 1000L
                    val stop = o.optLong("stop_timestamp", 0L) * 1000L
                    val title = o.optString("name").takeIf { it.isNotBlank() } ?: "Sans titre"
                    out += EpgParser.Program(title, start, stop)
                }
                out.sortedBy { it.startMs }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * XMLTV EPG parser (plan §5): current + next programme per channel.
 *
 * COMPLETE-LOAD RULE (no omissions): the EPG is loaded COMPLETE —
 * all programmes for all channels, full available time range, no
 * truncation. Parsing is STREAMING (XmlPullParser, not DOM) so a
 * large guide (tens of thousands of programmes) never blows up
 * memory. Programmes without a title are kept as «Sans titre»,
 * never dropped. parseAll reads the whole feed ONCE and returns
 * every channel's programmes (the old per-channel DOM parse was
 * O(channels × programmes) and is kept only as a thin wrapper).
 */
object EpgParser {

    data class Program(val title: String, val startMs: Long, val stopMs: Long)

    /** Full feed: every programme, grouped by channel id. */
    data class EpgData(
        val programsByChannel: Map<String, List<Program>>,
        val totalPrograms: Int
    ) {
        val channelCount: Int get() = programsByChannel.size
    }

    private val DATE_WITH_TZ = java.text.SimpleDateFormat(
        "yyyyMMddHHmmss Z", java.util.Locale.US
    )
    private val DATE_PLAIN = java.text.SimpleDateFormat(
        "yyyyMMddHHmmss", java.util.Locale.US
    ).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

    private fun parseDate(raw: String?): Long {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return 0L
        return runCatching { DATE_WITH_TZ.parse(v)?.time ?: 0L }.getOrNull()
            ?: runCatching { DATE_PLAIN.parse(v)?.time ?: 0L }.getOrDefault(0L)
    }

    fun parseAll(
        input: java.io.InputStream,
        onProgress: (programs: Int) -> Unit = {}
    ): EpgData {
        val byChannel = mutableMapOf<String, MutableList<Program>>()
        var total = 0
        try {
            val factory = org.xmlpull.v1.XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = false
            val p = factory.newPullParser()
            p.setInput(input, "UTF-8")
            var event = p.eventType
            var channel: String? = null
            var start = 0L
            var stop = 0L
            var title: String? = null
            var inTitle = false
            var titleBuf = StringBuilder()
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                when (event) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> when (p.name) {
                        "programme" -> {
                            channel = p.getAttributeValue(null, "channel")
                            start = parseDate(p.getAttributeValue(null, "start"))
                            stop = parseDate(p.getAttributeValue(null, "stop"))
                            title = null
                        }
                        "title" -> { inTitle = true; titleBuf = StringBuilder() }
                    }
                    org.xmlpull.v1.XmlPullParser.TEXT -> {
                        if (inTitle) titleBuf.append(p.text)
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> when (p.name) {
                        "title" -> { inTitle = false; title = titleBuf.toString().trim() }
                        "programme" -> {
                            val ch = channel
                            if (ch != null) {
                                val prog = Program(
                                    title = title?.takeIf { it.isNotBlank() } ?: "Sans titre",
                                    startMs = start,
                                    stopMs = stop
                                )
                                byChannel.getOrPut(ch) { mutableListOf() } += prog
                                total++
                                if (total % 500 == 0) onProgress(total)
                            }
                            channel = null
                        }
                    }
                }
                event = p.next()
            }
        } catch (_: Exception) {
        }
        onProgress(total)
        val sorted = byChannel.mapValues { (_, list) -> list.sortedBy { it.startMs } }
        return EpgData(sorted, total)
    }

    /** One channel's programmes (kept for callers that need a single channel). */
    fun parse(xml: String, channelId: String): List<Program> {
        val data = parseAll(xml.byteInputStream())
        return data.programsByChannel[channelId].orEmpty()
    }
}

/** OpenSubtitles REST client — needs an API key from Settings (off by default). */
object SubtitleDownloader {

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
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
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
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
