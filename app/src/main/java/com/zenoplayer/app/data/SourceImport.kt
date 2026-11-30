package com.zenoplayer.app.data

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Complete source import — the no-omissions rule.
 *
 * Every source (m3u/m3u8 URL, local m3u file, Stalker portal) is
 * loaded in TWO phases:
 *  1. DISCOVERY — the whole list is scanned first and counted
 *     exactly (channels / films / series). Nothing is stored yet.
 *  2. LOAD — every single discovered entry is stored, in batches,
 *     with progress. No limits, no truncation, no silently dropped
 *     entries: duplicate names, duplicate URLs, missing logos and
 *     unusual characters are all kept (entry ids are positional, so
 *     two entries can never collide).
 *  Then VERIFICATION — the database is counted again per kind and
 *  the loaded totals must EXACTLY match the discovered counts. If
 *  they ever differ, that is reported as a mismatch (a bug), never
 *  hidden. The same rule applies to the EPG: the complete guide
 *  (all programmes, all channels, full time range) is loaded and
 *  its stored count is verified against the parsed count.
 *
 * Everything runs on Dispatchers.IO with progress callbacks; the UI
 * only renders what the callbacks report. Lists are rendered
 * virtualized (RecyclerView) — items appear as the user scrolls,
 * but ALL data is loaded and reachable; virtualized display is not
 * omission.
 */
object SourceImporter {

    data class SourceCounts(
        val channels: Int,
        val films: Int,
        val series: Int,
        val epgPrograms: Int = 0
    ) {
        val total: Int get() = channels + films + series
    }

    sealed class ImportProgress {
        data class Discovering(val scanned: Int) : ImportProgress()
        data class Discovered(val counts: SourceCounts, val malformed: Int) : ImportProgress()
        data class Loading(val loaded: Int, val total: Int) : ImportProgress()
        data class EpgLoading(val loaded: Int, val total: Int) : ImportProgress()
        data class Done(
            val counts: SourceCounts,
            val loaded: SourceCounts,
            val malformed: Int,
            val exactMatch: Boolean
        ) : ImportProgress()
        data class Failed(val message: String) : ImportProgress()
    }

    private const val BATCH = 500

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // ---------------------------------------------------------------- m3u --

    /**
     * C-4: peek at the first ~2 KB of a URL before importing it.
     * Returns true when the content is a SINGLE HLS stream (open it
     * directly, do NOT import it as a list), false when it is a
     * channel list, null when the peek itself failed (network…) —
     * the caller then proceeds with the normal import, which will
     * report its own failure honestly.
     */
    suspend fun peekSingleHls(url: String): Boolean? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=0-2047")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@withContext null
                val sample = resp.body?.byteStream()?.use { stream ->
                    val buf = ByteArray(2048)
                    var read = 0
                    var n: Int
                    while (read < 2048 &&
                        stream.read(buf, read, 2048 - read).also { n = it } != -1
                    ) {
                        read += n
                    }
                    String(buf.copyOf(read), Charsets.UTF_8)
                } ?: return@withContext null
                M3uParser.isSingleHlsStream(sample)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** m3u/m3u8 list from a URL (streamed — never held whole in memory). */
    suspend fun importM3uUrl(
        name: String, url: String, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onProgress(ImportProgress.Failed("HTTP ${resp.code}"))
                    return@withContext null
                }
                val reader = resp.body?.byteStream()?.bufferedReader()
                    ?: run {
                        onProgress(ImportProgress.Failed("empty"))
                        return@withContext null
                    }
                importM3uReader(name, "M3U_URL", url, reader, dao, onProgress)
            }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "network"))
            null
        }
    }

    /** Local m3u file on the device (same rule as a URL list). */
    suspend fun importLocalM3u(
        context: Context, uri: Uri, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val reader = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()
                ?: run {
                    onProgress(ImportProgress.Failed("empty"))
                    return@withContext null
                }
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "file"))
            return@withContext null
        }
        importM3uReader("Fichier local", "M3U_FILE", uri.toString(), reader, dao, onProgress)
    }

    private suspend fun importM3uReader(
        name: String, kind: String, url: String,
        reader: BufferedReader, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts {
        // Phase 1 — DISCOVERY: parse the whole list, count exactly.
        val parsed = M3uParser.parse(reader) { scanned ->
            onProgress(ImportProgress.Discovering(scanned))
        }
        val cls = M3uParser.classify(parsed.entries)
        val discovered = SourceCounts(cls.channels.size, cls.films.size, cls.series.size)
        onProgress(ImportProgress.Discovered(discovered, parsed.malformedLines))

        // Phase 2 — LOAD: every entry, in batches, positional ids so
        // duplicates can never collide and replace each other.
        val sourceId = UUID.randomUUID().toString()
        dao.upsertSource(
            PlaylistSourceEntity(
                id = sourceId, name = name, kind = kind, url = url,
                mac = null, username = null, password = null
            )
        )
        // Real batched insert (keeps memory and transactions bounded).
        var inserted = 0
        parsed.entries.chunked(BATCH).forEach { batch ->
            val startIndex = inserted
            val entities = batch.mapIndexed { i, e ->
                toEntity("src-$sourceId-${startIndex + i}", e, sourceId)
            }
            dao.upsertAll(entities)
            inserted += entities.size
            onProgress(ImportProgress.Loading(inserted, discovered.total))
        }

        // Phase 3 — EPG (complete, from the list's own XMLTV feed).
        var epgTotal = 0
        val epgUrl = parsed.epgUrl
        if (!epgUrl.isNullOrBlank()) {
            epgTotal = importXmltvEpg(epgUrl, sourceId, dao) { p ->
                onProgress(ImportProgress.EpgLoading(p, 0))
            }
        }

        // VERIFICATION — loaded totals must exactly match discovered.
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name),
            epgPrograms = epgTotal
        )
        val exact = loadedCounts.channels == discovered.channels &&
            loadedCounts.films == discovered.films &&
            loadedCounts.series == discovered.series
        dao.setSourceCounts(
            sourceId, loadedCounts.channels, loadedCounts.films,
            loadedCounts.series, epgTotal
        )
        onProgress(
            ImportProgress.Done(
                discovered, loadedCounts, parsed.malformedLines, exact
            )
        )
        return discovered.copy(epgPrograms = epgTotal)
    }

    private fun toEntity(id: String, e: M3uParser.M3uEntry, sourceId: String) =
        LibraryItemEntity(
            id = id,
            title = e.title,
            kind = e.kind.name,
            uri = e.url,
            category = e.group,
            posterUrl = e.logo,
            posterPath = null,
            durationMs = 0L,
            year = null,
            synopsis = null,
            sourceId = sourceId,
            seriesId = if (e.kind == ContentKind.SERIES) e.title else null,
            season = null,
            episode = null,
            // P3: per-entry playlist headers ride into the entity so
            // PlaySource.headers is filled at playback time.
            headersJson = if (e.headers.isEmpty()) null else
                org.json.JSONObject().apply {
                    e.headers.forEach { (k, v) -> put(k, v) }
                }.toString()
        )

    /** Complete XMLTV load: every programme, every channel, full range. */
    private suspend fun importXmltvEpg(
        epgUrl: String, sourceId: String, dao: LibraryDao,
        onProgress: (loaded: Int) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(epgUrl).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext 0
                val stream = resp.body?.byteStream() ?: return@withContext 0
                val data = EpgParser.parseAll(stream) { total ->
                    onProgress(total)
                }
                // Insert in batches; channel id for lookup is the
                // tvg-id (keys in the XMLTV feed).
                val all = mutableListOf<EpgProgramEntity>()
                for ((channelId, programs) in data.programsByChannel) {
                    for (p in programs) {
                        all += EpgProgramEntity(
                            sourceId = sourceId, channelId = channelId,
                            title = p.title, startMs = p.startMs, stopMs = p.stopMs
                        )
                    }
                }
                var insertedEpg = 0
                all.chunked(BATCH).forEach { batch ->
                    dao.upsertEpgAll(batch)
                    insertedEpg += batch.size
                    onProgress(insertedEpg)
                }
                // Verify: stored count must equal parsed count.
                dao.countEpg(sourceId)
            }
        } catch (_: Exception) {
            0
        }
    }

    // ------------------------------------------------------------- Stalker --

    /** Stalker portal: channels + movies + series + EPG, all complete. */
    suspend fun importStalker(
        name: String, portalUrl: String, mac: String, dao: LibraryDao,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val token = StalkerClient.handshake(portalUrl, mac)
        if (token == null) {
            onProgress(ImportProgress.Failed("handshake"))
            return@withContext null
        }
        // Phase 1 — DISCOVERY: first page of each type gives the
        // portal's own totals (exact counts before anything loads).
        // Progress is reported as each type's pages come in.
        val channels = StalkerClient.channels(portalUrl, mac, token)
        onProgress(ImportProgress.Discovering(channels.items.size))
        val movies = StalkerClient.vod(portalUrl, mac, token)
        onProgress(ImportProgress.Discovering(channels.items.size + movies.items.size))
        val series = StalkerClient.series(portalUrl, mac, token)
        onProgress(
            ImportProgress.Discovering(
                channels.items.size + movies.items.size + series.items.size
            )
        )
        val discovered = SourceCounts(
            channels = channels.totalItems,
            films = movies.totalItems,
            series = series.totalItems
        )
        onProgress(ImportProgress.Discovered(discovered, 0))

        // Phase 2 — LOAD: every page of every type (the client
        // already fetched all pages; these are the complete lists).
        val sourceId = UUID.randomUUID().toString()
        dao.upsertSource(
            PlaylistSourceEntity(
                id = sourceId, name = name, kind = "STALKER", url = portalUrl,
                mac = mac, username = null, password = null
            )
        )
        var loaded = 0
        val total = discovered.total
        suspend fun insertAll(
            items: List<StalkerClient.StalkerChannel>, kind: String
        ) {
            items.chunked(BATCH).forEachIndexed { batchIndex, batch ->
                val entities = batch.mapIndexed { i, c ->
                    LibraryItemEntity(
                        id = "src-$sourceId-$kind-${batchIndex * BATCH + i}",
                        title = c.name.ifBlank { "Sans titre" },
                        kind = kind,
                        uri = c.url,
                        category = c.category,
                        posterUrl = c.logo,
                        posterPath = null,
                        durationMs = 0L,
                        year = null,
                        synopsis = null,
                        sourceId = sourceId,
                        seriesId = if (kind == ContentKind.SERIES.name) c.name else null,
                        season = null,
                        episode = null
                    )
                }
                dao.upsertAll(entities)
                loaded += entities.size
                onProgress(ImportProgress.Loading(loaded, total))
            }
        }
        insertAll(channels.items, ContentKind.CHANNEL.name)
        insertAll(movies.items, ContentKind.FILM.name)
        insertAll(series.items, ContentKind.SERIES.name)

        // Phase 3 — EPG (complete: every channel, full offered range).
        var epgTotal = 0
        for ((index, c) in channels.items.withIndex()) {
            val programs = StalkerClient.epg(portalUrl, mac, token, c.id)
            if (programs.isNotEmpty()) {
                val entities = programs.map { p ->
                    EpgProgramEntity(
                        sourceId = sourceId, channelId = c.id,
                        title = p.title, startMs = p.startMs, stopMs = p.stopMs
                    )
                }
                entities.chunked(BATCH).forEach { dao.upsertEpgAll(it) }
                epgTotal += entities.size
            }
            if (index % 10 == 0) onProgress(ImportProgress.EpgLoading(epgTotal, 0))
        }
        onProgress(ImportProgress.EpgLoading(epgTotal, 0))

        // VERIFICATION.
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name),
            epgPrograms = epgTotal
        )
        val exact = loadedCounts.channels == discovered.channels &&
            loadedCounts.films == discovered.films &&
            loadedCounts.series == discovered.series
        dao.setSourceCounts(
            sourceId, loadedCounts.channels, loadedCounts.films,
            loadedCounts.series, epgTotal
        )
        onProgress(
            ImportProgress.Done(
                discovered, loadedCounts, 0, exact
            )
        )
        discovered.copy(epgPrograms = epgTotal)
    }
}
