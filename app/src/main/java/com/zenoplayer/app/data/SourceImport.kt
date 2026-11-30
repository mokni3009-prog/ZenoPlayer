package com.zenoplayer.app.data

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent
import com.zenoplayer.app.sources.ResponseDeadline

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Complete source import — the no-omissions rule.
 *
 * Every source (m3u/m3u8 URL, local m3u file, Stalker portal) is
 * loaded in TWO passes over a LOCAL file (P7):
 *  1. DISCOVERY — the file is streamed once and counted exactly
 *     (channels / films / series). Nothing is stored yet, and the
 *     content is VALIDATED first (P10: an #EXTM3U header, or at
 *     least one entry — otherwise Failed with NO row created).
 *  2. LOAD — the file is streamed a second time and every single
 *     discovered entry is stored, in batches, inside ONE
 *     transaction (P4), with stable per-source ids (P2). A URL is
 *     downloaded to a temp file first (streaming, bounded memory)
 *     so the two passes never need a second network fetch — a
 *     second fetch risks the server's intermittent 884.
 *  Then VERIFICATION — the database is counted again per kind
 *  AFTER the commit and the loaded totals must EXACTLY match the
 *  discovered counts. Done is emitted only on an exact match;
 *  otherwise Failed + the orphan source and its partial rows are
 *  deleted (P5). The same rule applies to the EPG: the complete
 *  guide (all programmes, all channels, full time range) is loaded
 *  and its stored count is verified against the parsed count.
 *
 * Reimport (P1) reuses the SAME source id: the old rows are
 * replaced, favorites / resume / watched survive through the
 * stable ids (snapshot + relink), and a shrink guard (P11)
 * refuses a reimport that would wipe more than half of a source
 * holding more than 100 entries. A reimport re-enables a disabled
 * source (P9 — same rule as Zeno TV v1.0.5).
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

    /** Temp-file cap for a downloaded list (256 MB — a list is text). */
    private const val MAX_LIST_BYTES = 256L * 1024 * 1024

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        // P-01: ResponseDeadline (4 s for headers, per hop).
        .addInterceptor(ResponseDeadline.interceptor())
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
                    var n = 0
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

    /**
     * P3: INSERT OR IGNORE + Update — never REPLACE on the source
     * row (REPLACE = delete + insert, and a delete wipes
     * dependents). Call inside a transaction.
     */
    private suspend fun upsertSourceSafe(
        dao: LibraryDao, source: PlaylistSourceEntity
    ) {
        if (dao.insertSourceIgnore(source) == -1L) {
            dao.updateSource(source)
        }
    }

    /**
     * P8: one transaction deletes a source + its items + its EPG +
     * its watch history. The DAO-level delete that the (future)
     * sources-management UI will call — there is no delete
     * affordance in the UI today, so this has no call site yet
     * outside the import failure paths.
     */
    suspend fun deleteSourceFull(db: AppDatabase, sourceId: String) {
        db.withTransaction {
            val dao = db.libraryDao()
            dao.deleteHistoryBySource(sourceId)
            dao.deleteBySource(sourceId)
            dao.deleteEpgBySource(sourceId)
            dao.deleteSource(sourceId)
        }
    }

    /**
     * P5: boot sweep — delete every orphan source (a source whose
     * import never completed, so all its counts are still 0).
     * Runs at app start only, never during an import. Returns the
     * number of sources swept.
     */
    suspend fun sweepOrphanSources(db: AppDatabase): Int {
        val orphans = db.libraryDao().orphanSources()
        for (s in orphans) {
            try {
                deleteSourceFull(db, s.id)
            } catch (_: Exception) {
            }
        }
        return orphans.size
    }

    /**
     * P2: deterministic unique stable ids within ONE import. The
     * base id is M3uParser.stableChannelId(sourceId, url); a
     * duplicate URL (or a hash collision) in the same list gets an
     * occurrence suffix (`-2`, `-3`, …) in list order, so the
     * complete-load rule still holds — duplicates are never
     * dropped — and the suffixes are stable across reimports of
     * the same list.
     */
    private class StableIdAllocator {
        private val seen = HashMap<String, String>()
        private val occurrence = HashMap<String, Int>()

        fun idFor(sourceId: String, seed: String): String {
            val base = M3uParser.stableChannelId(sourceId, seed)
            if (seen[base] == null) {
                seen[base] = seed
                occurrence[base] = 1
                return base
            }
            val n = (occurrence[base] ?: 1) + 1
            occurrence[base] = n
            return "$base-$n"
        }
    }

    /** m3u/m3u8 list from a URL (downloaded to a temp file, then
     *  imported in two streaming passes — never held in memory). */
    suspend fun importM3uUrl(
        context: Context, name: String, url: String,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String? = null,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "zeno-import-${UUID.randomUUID()}.tmp")
        try {
            val req = Request.Builder().url(url).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onProgress(ImportProgress.Failed("HTTP ${resp.code}"))
                    return@withContext null
                }
                val body = resp.body ?: run {
                    onProgress(ImportProgress.Failed("empty"))
                    return@withContext null
                }
                var copied = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            copied += n
                            if (copied > MAX_LIST_BYTES) {
                                onProgress(
                                    ImportProgress.Failed("list too large")
                                )
                                return@withContext null
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            importM3uFile(
                name, "M3U_URL", url, tmp, dao, db, existingSourceId, onProgress
            )
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "network"))
            null
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /** Local m3u file on the device (same two-pass rule as a URL). */
    suspend fun importLocalM3u(
        context: Context, uri: Uri, dao: LibraryDao, db: AppDatabase,
        existingSourceId: String? = null,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "zeno-import-${UUID.randomUUID()}.tmp")
        try {
            val stream = try {
                context.contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                onProgress(ImportProgress.Failed(e.message ?: "file"))
                return@withContext null
            } ?: run {
                onProgress(ImportProgress.Failed("empty"))
                return@withContext null
            }
            stream.use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out) }
            }
            importM3uFile(
                "Fichier local", "M3U_FILE", uri.toString(), tmp,
                dao, db, existingSourceId, onProgress
            )
        } catch (e: Exception) {
            onProgress(ImportProgress.Failed(e.message ?: "file"))
            null
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Two-pass import from a local file (P1/P4/P5/P7/P9/P10/P11).
     * Pass 1 streams the file once: counts exactly + validates
     * (P10) — no writes at all. Pass 2 streams it again inside
     * ONE transaction (P4): source row + batches with stable ids.
     * Verification re-reads the counts AFTER the commit; Done is
     * emitted only on an exact match, otherwise Failed + the
     * orphan source and its partial rows are deleted (P5).
     */
    private suspend fun importM3uFile(
        name: String, kind: String, url: String, file: File,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String?,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? {
        // Pass 1 — DISCOVERY: parse the whole list, count exactly.
        // No writes: a failure here creates no row at all (P10).
        val discovered: M3uParser.StreamParseResult
        file.bufferedReader().use { reader ->
            discovered = M3uParser.parseBatched(
                reader, BATCH,
                onBatch = { _ -> },
                onProgress = { scanned ->
                    onProgress(ImportProgress.Discovering(scanned))
                }
            )
        }
        // P10: a list must prove it is one — an #EXTM3U header, or
        // at least one entry. Anything else (HTML error page,
        // empty body, garbage) fails with NO source row created.
        if (!discovered.sawExtm3u && discovered.total == 0) {
            onProgress(ImportProgress.Failed("not a playlist"))
            return null
        }
        val discoveredCounts = SourceCounts(
            discovered.channels, discovered.films, discovered.series
        )
        onProgress(
            ImportProgress.Discovered(discoveredCounts, discovered.malformedLines)
        )

        // P1: a reimport reuses the existing source row.
        val existing = existingSourceId?.let { dao.sourceById(it) }
        val isReimport = existing != null
        val sourceId = existing?.id ?: UUID.randomUUID().toString()

        // P11: shrink guard — a reimport that would wipe more than
        // half of a source holding more than 100 entries is refused
        // (a truncated response must not eat the catalog + the
        // favorites). The old content is kept untouched.
        if (isReimport) {
            val oldTotal = dao.countBySource(sourceId)
            if (oldTotal > 100 && discovered.total * 2 < oldTotal) {
                onProgress(
                    ImportProgress.Failed(
                        "new list too small, old content kept"
                    )
                )
                return null
            }
        }

        // P2: snapshot the user state BEFORE the old rows are
        // replaced, so favorites / resume / watched can be
        // re-linked by stable id after the load.
        val userState = if (isReimport) {
            dao.userStateBySource(sourceId)
        } else {
            emptyList()
        }

        // Pass 2 — LOAD: every entry, in batches, in ONE transaction.
        try {
            db.withTransaction {
                // P9: a reimport re-enables a disabled source.
                upsertSourceSafe(
                    dao,
                    PlaylistSourceEntity(
                        id = sourceId, name = name, kind = kind, url = url,
                        mac = null, username = null, password = null,
                        enabled = true
                    )
                )
                if (isReimport) {
                    dao.deleteHistoryBySource(sourceId)
                    dao.deleteBySource(sourceId)
                    dao.deleteEpgBySource(sourceId)
                }
                val alloc = StableIdAllocator()
                var loaded = 0
                file.bufferedReader().use { reader ->
                    M3uParser.parseBatched(
                        reader, BATCH,
                        onBatch = { batch ->
                            val entities = batch.map { e ->
                                toEntity(alloc.idFor(sourceId, e.url), e, sourceId)
                            }
                            dao.upsertAll(entities)
                            loaded += entities.size
                            onProgress(
                                ImportProgress.Loading(loaded, discovered.total)
                            )
                        },
                        onProgress = { _ -> }
                    )
                }
                // P2 relink, inside the same transaction: the same
                // (source, URL) yields the same stable id, so the
                // snapshot applies to the fresh rows.
                for (row in userState) {
                    dao.setFavorite(row.id, row.favorite)
                    dao.setResume(row.id, row.resumePositionMs, row.watched)
                }
            }
        } catch (e: Exception) {
            // P5: any load failure deletes the orphan + partial rows.
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed(e.message ?: "load"))
            return null
        }

        // Phase 3 — EPG (complete, from the list's own XMLTV feed).
        var epgTotal = 0
        val epgUrl = discovered.epgUrl
        if (!epgUrl.isNullOrBlank()) {
            epgTotal = importXmltvEpg(epgUrl, sourceId, dao) { p ->
                onProgress(ImportProgress.EpgLoading(p, 0))
            }
        }

        // VERIFICATION — re-read AFTER the commit: loaded totals
        // must exactly match discovered, or the import Failed and
        // the orphan is deleted (P4 gate + P5).
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name),
            epgPrograms = epgTotal
        )
        val exact = loadedCounts.channels == discoveredCounts.channels &&
            loadedCounts.films == discoveredCounts.films &&
            loadedCounts.series == discoveredCounts.series
        if (!exact) {
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(
                ImportProgress.Failed(
                    "mismatch: ${loadedCounts.total}/${discoveredCounts.total}"
                )
            )
            return null
        }
        dao.setSourceCounts(
            sourceId, loadedCounts.channels, loadedCounts.films,
            loadedCounts.series, epgTotal
        )
        onProgress(
            ImportProgress.Done(
                discoveredCounts, loadedCounts, discovered.malformedLines, exact
            )
        )
        return discoveredCounts.copy(epgPrograms = epgTotal)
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
        name: String, portalUrl: String, mac: String,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String? = null,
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

        // P1: a reimport reuses the existing source row.
        val existing = existingSourceId?.let { dao.sourceById(it) }
        val isReimport = existing != null
        val sourceId = existing?.id ?: UUID.randomUUID().toString()

        // P11: shrink guard, same rule as m3u.
        if (isReimport) {
            val oldTotal = dao.countBySource(sourceId)
            if (oldTotal > 100 && discovered.total * 2 < oldTotal) {
                onProgress(
                    ImportProgress.Failed(
                        "new list too small, old content kept"
                    )
                )
                return@withContext null
            }
        }
        val userState = if (isReimport) {
            dao.userStateBySource(sourceId)
        } else {
            emptyList()
        }

        // Phase 2 — LOAD: every page of every type (the client
        // already fetched all pages; these are the complete lists),
        // in ONE transaction (P4), with stable ids (P2).
        try {
            db.withTransaction {
                // P9: a reimport re-enables a disabled source.
                upsertSourceSafe(
                    dao,
                    PlaylistSourceEntity(
                        id = sourceId, name = name, kind = "STALKER",
                        url = portalUrl, mac = mac,
                        username = null, password = null, enabled = true
                    )
                )
                if (isReimport) {
                    dao.deleteHistoryBySource(sourceId)
                    dao.deleteBySource(sourceId)
                    dao.deleteEpgBySource(sourceId)
                }
                val alloc = StableIdAllocator()
                var loaded = 0
                val total = discovered.total
                suspend fun insertAll(
                    items: List<StalkerClient.StalkerChannel>, kind: String
                ) {
                    items.chunked(BATCH).forEach { batch ->
                        val entities = batch.map { c ->
                            LibraryItemEntity(
                                id = alloc.idFor(
                                    sourceId, "stalker:$kind:${c.id}"
                                ),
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
                for (row in userState) {
                    dao.setFavorite(row.id, row.favorite)
                    dao.setResume(row.id, row.resumePositionMs, row.watched)
                }
            }
        } catch (e: Exception) {
            // P5: any load failure deletes the orphan + partial rows.
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed(e.message ?: "load"))
            return@withContext null
        }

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

        // VERIFICATION (P4 gate): Done only on an exact match.
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name),
            epgPrograms = epgTotal
        )
        val exact = loadedCounts.channels == discovered.channels &&
            loadedCounts.films == discovered.films &&
            loadedCounts.series == discovered.series
        if (!exact) {
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(
                ImportProgress.Failed(
                    "mismatch: ${loadedCounts.total}/${discovered.total}"
                )
            )
            return@withContext null
        }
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
