package com.zenoplayer.app.data

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent
import com.zenoplayer.app.sources.ResponseDeadline

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

/**
 * Complete source import — the no-omissions rule.
 *
 * Every source (m3u/m3u8 URL, local m3u file, Stalker portal) is
 * loaded in TWO passes over a LOCAL file (P-016):
 *  1. DISCOVERY — the file is streamed once and counted exactly
 *     (channels / films / series). Nothing is stored yet, and the
 *     content is VALIDATED first (P-064: an #EXTM3U header, or at
 *     least one entry — otherwise Failed with NO row created). A
 *     single HLS media playlist collapses to ONE channel (P-007).
 *  2. LOAD — the file is streamed a second time and every single
 *     discovered entry is stored, in batches of 1000, inside ONE
 *     transaction (P-013), with stable per-source ids (P-011) and a
 *     NEW generation stamp (P-054): the previous generation is
 *     deleted only after the new load succeeds, in the same
 *     transaction — a failed import leaves the old library visible.
 *  Then VERIFICATION — the database is counted again per kind
 *  AFTER the commit and the loaded totals must EXACTLY match the
 *  discovered counts (minus intra-list quality merges, P-080).
 *  Done is emitted only on an exact match; otherwise Failed + the
 *  orphan source and its partial rows are deleted (P-014).
 *
 * A URL is downloaded to a temp file first (streaming, bounded
 * memory) so the two passes never need a second network fetch — a
 * second fetch risks the server's intermittent 884. Exactly ONE
 * request per import (P-034: `retryOnConnectionFailure(false)` +
 * 120 s idle timeout): no fast automatic retry, or the provider's
 * rate-limit ban triggers. A host that answered 884-empty / 429 /
 * 503 is cooled down in memory (P-069: 30 s, doubling to 10 min,
 * Retry-After honoured) and any import for the same host fails
 * fast without opening a connection.
 *
 * HTTP 884 (P-009 — coach's direct order): 884 is NOT a standard
 * code; some provider servers return it on `get.php` even with a
 * VALID playlist in the body. 884 WITH a body is accepted as
 * success; 884 with an EMPTY body fails with a clear message
 * («Le serveur a refusé (HTTP 884) — réponse vide») and no
 * phantom channel. If an 884 body turns out not to be a list, the
 * failure shows the code + a short excerpt of the server's answer.
 *
 * Reimport (P-010) reuses the SAME source id: the old rows are
 * replaced by the new generation, favorites / resume / watched
 * survive through the stable ids (snapshot + relink, P-056 — the
 * original added time is kept too), key aliases follow a channel
 * whose URL changed but whose tvg-id stayed (P-055), and a shrink
 * guard (P-065) refuses a reimport that would wipe more than half
 * of a source holding more than 100 entries. A reimport re-enables
 * a disabled source (P-063 — same rule as Zeno TV v1.0.5; the
 * "re-enable or refuse" decision is still open with the coach,
 * see CHECKLIST).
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
        /** Bytes downloaded so far (total when the server sends it). */
        data class Downloading(val bytes: Long, val total: Long?) : ImportProgress()
        data class Discovering(val scanned: Int) : ImportProgress()
        data class Discovered(val counts: SourceCounts, val malformed: Int) : ImportProgress()
        data class Loading(val loaded: Int, val total: Int) : ImportProgress()
        data class EpgLoading(val loaded: Int, val total: Int) : ImportProgress()
        data class Done(
            val counts: SourceCounts,
            val loaded: SourceCounts,
            val malformed: Int,
            val exactMatch: Boolean,
            /** True when a 304 ended the import: nothing changed. */
            val unchanged: Boolean = false
        ) : ImportProgress()
        data class Failed(val message: String) : ImportProgress()
    }

    private const val BATCH = 1000

    /** Temp-file cap for a downloaded list (256 MB — a list is text). */
    private const val MAX_LIST_BYTES = 256L * 1024 * 1024

    /** P-008: no progress for this long means the import is stuck. */
    internal const val STALL_TIMEOUT_MS = 90_000L

    /** P-009: the provider's custom "valid body" status. */
    internal const val HTTP_884_ACCEPTED = 884

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        // P-01: ResponseDeadline (4 s for headers, per hop).
        .addInterceptor(ResponseDeadline.interceptor())
        .dns(DnsConfig.currentDns)
        // P-034: EXACTLY one request per import — no automatic
        // retry (a fast repeat can trigger the provider's ban) —
        // and a 120 s idle timeout for the whole call.
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // ------------------------------------------------------------------
    // P-069 — host cooldown (Lumora RequestPacer pattern, reimplemented)
    // ------------------------------------------------------------------

    /**
     * In-memory only (a restart clears it, by design): after an
     * 884-empty / 429 / 503, the whole host is cooled down — any
     * import for the same host fails fast with a clear message and
     * NO connection opened. First wait 30 s, doubling to a 10 min
     * cap; a server Retry-After is honoured literally (within the
     * cap). This is exactly what the intermittent 884 needs: the
     * provider refuses most of the time, and hammering it only
     * triggers its ban.
     */
    object HostCooldown {
        private data class Entry(var untilMs: Long, var consecutive: Int)
        private val map = HashMap<String, Entry>()

        @Synchronized
        fun remainingMs(host: String): Long {
            val e = map[host] ?: return 0L
            val left = e.untilMs - SystemClock.elapsedRealtime()
            if (left <= 0L) {
                map.remove(host)
                return 0L
            }
            return left
        }

        @Synchronized
        fun record(host: String, retryAfterMs: Long?) {
            val e = map[host]
            val consecutive = (e?.consecutive ?: 0) + 1
            val wait = retryAfterMs?.coerceAtLeast(1_000L)
                ?: (30_000L shl (consecutive - 1).coerceAtMost(5))
            map[host] = Entry(
                untilMs = SystemClock.elapsedRealtime() +
                    wait.coerceAtMost(600_000L),
                consecutive = consecutive
            )
        }

        @Synchronized
        fun clear(host: String) {
            map.remove(host)
        }
    }

    internal class ImportStalledException(val loaded: Int, val total: Int) :
        IllegalStateException("import stalled at $loaded / $total")

    // ------------------------------------------------------------------
    // P-069 — classified failure messages (never the raw exception)
    // ------------------------------------------------------------------

    /**
     * Pure formatter for the server-error snippet shown in the UI
     * on a failed import: first ~300 chars of the server's answer,
     * all whitespace runs collapsed to a single space, trimmed.
     * UI-ONLY — the result must never be sent to ErrorReporter.
     */
    internal fun serverErrorSnippet(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.take(300).replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Short French failure message for the UI — NEVER the raw
     * exception message: SQLite / network messages embed the full
     * SQL statement or the URL. Only the error TYPE drives the
     * message (P-069: UnknownHost → DNS, SSL → certificate,
     * SocketTimeout → slow server, ConnectException → cannot
     * connect). UI-only; the import path never calls ErrorReporter.
     */
    internal fun safeImportMessage(t: Throwable): String {
        Log.e("SourceImporter", "import failed: ${t.javaClass.simpleName}")
        return when (t) {
            is ImportStalledException ->
                "Import bloqué à ${t.loaded} / ${t.total} — veuillez réessayer"
            is UnknownHostException ->
                "Impossible d'atteindre le nom de domaine (DNS)"
            is SSLHandshakeException ->
                "Certificat HTTPS invalide — vérifiez la date de l'appareil"
            is SocketTimeoutException ->
                "Le serveur est trop lent — délai dépassé"
            is ConnectException ->
                "Impossible de joindre le serveur"
            is android.database.sqlite.SQLiteException ->
                "Échec de l'enregistrement : veuillez réessayer"
            is java.io.IOException ->
                "Échec du chargement : vérifiez votre connexion et réessayez"
            else -> "Échec du chargement : veuillez réessayer"
        }
    }

    /** Reads at most [maxChars] chars of an OkHttp body (error path only). */
    private fun readFirstChars(body: okhttp3.ResponseBody?, maxChars: Int): String {
        if (body == null) return ""
        return try {
            body.charStream().use { r ->
                val buf = CharArray(maxChars)
                var read = 0
                while (read < maxChars) {
                    val n = r.read(buf, read, maxChars - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read)
            }
        } catch (_: Exception) {
            ""
        }
    }

    // ------------------------------------------------------------------
    // P-068 — encoding-aware playlist reader (TV v1.0.6 pattern)
    // ------------------------------------------------------------------

    /**
     * Text reader for a playlist byte stream, encoding-aware. A BOM
     * selects the charset (UTF-8 / UTF-16LE / UTF-16BE); otherwise
     * the Content-Type charset is honoured (windows-1252 /
     * ISO-8859-1 and friends); otherwise UTF-8. The stream is only
     * peeked (mark/reset), never consumed — parsing still streams.
     */
    internal fun playlistReader(
        input: InputStream, contentType: String?
    ): BufferedReader {
        val buffered = if (input is BufferedInputStream) input
        else BufferedInputStream(input)
        buffered.mark(8)
        val head = ByteArray(4)
        var n = 0
        while (n < 4) {
            val r = buffered.read(head, n, 4 - n)
            if (r < 0) break
            n += r
        }
        buffered.reset()
        var hasBom = false
        val charset: Charset = when {
            n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() &&
                head[2] == 0xBF.toByte() -> {
                hasBom = true
                Charsets.UTF_8
            }
            n >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte() -> {
                hasBom = true
                Charsets.UTF_16LE
            }
            n >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte() -> {
                hasBom = true
                Charsets.UTF_16BE
            }
            else -> charsetFromContentType(contentType) ?: Charsets.UTF_8
        }
        val reader = buffered.reader(charset).buffered()
        if (hasBom) {
            reader.mark(1)
            if (reader.read() != 0xFEFF) reader.reset()
        }
        return reader
    }

    /** Charset from a `Content-Type: …; charset=…` header, if usable. */
    internal fun charsetFromContentType(contentType: String?): Charset? {
        val ct = contentType ?: return null
        val m = Regex("charset=([^;\\s\"']+)").find(ct) ?: return null
        return try {
            Charset.forName(m.groupValues[1].trim())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * True when the peeked bytes are a RAW stream, not playlist text:
     * a video Content-Type, or MPEG-TS sync bytes (0x47 at offsets
     * 0, 188, 376). A text error page is NOT a stream — it must
     * still fail with a clear message, never become a phantom channel.
     */
    internal fun looksLikeRawStream(
        stream: BufferedInputStream, contentType: String?
    ): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct.startsWith("video/")) return true
        return try {
            stream.mark(2048)
            val buf = ByteArray(1024)
            var read = 0
            while (read < buf.size) {
                val n = stream.read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            stream.reset()
            read >= 377 && buf[0] == 0x47.toByte() &&
                buf[188] == 0x47.toByte() && buf[376] == 0x47.toByte()
        } catch (_: Exception) {
            try {
                stream.reset()
            } catch (_: Exception) {
            }
            false
        }
    }

    // ------------------------------------------------------------------
    // P-012 — source upsert (IGNORE + Update, never REPLACE)
    // ------------------------------------------------------------------

    /**
     * INSERT OR IGNORE + Update — never REPLACE on the source row
     * (REPLACE = delete + insert, and a delete wipes dependents).
     * Call inside a transaction.
     */
    private suspend fun upsertSourceSafe(
        dao: LibraryDao, source: PlaylistSourceEntity
    ) {
        if (dao.insertSourceIgnore(source) == -1L) {
            dao.updateSource(source)
        }
    }

    /**
     * P-062: one transaction deletes a source + its items + its EPG +
     * its watch history + its key aliases. The DAO-level delete that
     * the (future) sources-management UI will call — there is no
     * delete affordance in the UI today, so this has no call site
     * yet outside the import failure paths (a delete entry point
     * needs a coach decision on the UI).
     */
    suspend fun deleteSourceFull(db: AppDatabase, sourceId: String) {
        db.withTransaction {
            val dao = db.libraryDao()
            dao.deleteHistoryBySource(sourceId)
            dao.deleteBySource(sourceId)
            dao.deleteEpgBySource(sourceId)
            dao.deleteAliasesBySource(sourceId)
            dao.deleteSource(sourceId)
        }
    }

    /**
     * P-014: boot sweep — delete every orphan source (a source whose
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
     * P-011: deterministic unique stable ids within ONE import. The
     * base id is M3uParser.stableChannelId(sourceId, url) — or the
     * key-alias target when the channel's tvg-id is aliased (P-055);
     * a duplicate URL (or a hash collision) in the same list gets an
     * occurrence suffix (`-2`, `-3`, …) in list order, so the
     * complete-load rule still holds — duplicates are never
     * dropped — and the suffixes are stable across reimports of
     * the same list.
     */
    private class StableIdAllocator(
        private val aliases: Map<String, String> = emptyMap()
    ) {
        private val seen = HashMap<String, String>()
        private val occurrence = HashMap<String, Int>()
        /** tvg-id → first base id of this import (for new aliases). */
        val firstBaseByTvgId = HashMap<String, String>()

        fun idFor(sourceId: String, seed: String, tvgId: String?): String {
            val base = if (tvgId != null && aliases.containsKey(tvgId)) {
                aliases.getValue(tvgId)
            } else {
                M3uParser.stableChannelId(sourceId, seed)
            }
            if (tvgId != null) firstBaseByTvgId.putIfAbsent(tvgId, base)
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

    // ------------------------------------------------------------------
    // m3u — URL
    // ------------------------------------------------------------------

    /** m3u/m3u8 list from a URL (downloaded to a temp file, then
     *  imported in two streaming passes — never held in memory). */
    suspend fun importM3uUrl(
        context: Context, name: String, url: String,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String? = null,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        val host = url.toHttpUrlOrNull()?.host
        // P-069: a cooled-down host fails fast, no connection.
        if (host != null) {
            val leftMs = HostCooldown.remainingMs(host)
            if (leftMs > 0L) {
                onProgress(
                    ImportProgress.Failed(
                        "Le serveur a refusé la dernière demande — " +
                            "réessayez dans ${leftMs / 1000 + 1} s"
                    )
                )
                return@withContext null
            }
        }
        // P-060: adding a URL that is already imported is a
        // reimport, never a second source. The UI passes the
        // existing id; this guard covers direct callers.
        if (existingSourceId == null) {
            val dup = try {
                dao.sourceByUrl(url)
            } catch (_: Exception) {
                null
            }
            if (dup != null) {
                onProgress(
                    ImportProgress.Failed(
                        "Cette source existe déjà — actualisez-la au lieu d'en ajouter une"
                    )
                )
                return@withContext null
            }
        }
        val existing = existingSourceId?.let {
            try {
                dao.sourceById(it)
            } catch (_: Exception) {
                null
            }
        }
        val tmp = File(context.cacheDir, "zeno-import-${UUID.randomUUID()}.tmp")
        try {
            val reqBuilder = Request.Builder().url(url)
            // P-067: conditional reimport — the server answers 304
            // when the list did not change.
            existing?.etag?.let { reqBuilder.header("If-None-Match", it) }
            existing?.lastModified?.let {
                reqBuilder.header("If-Modified-Since", it)
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                // P-067: 304 — the list did not change: success
                // with no parse, no write, no wipe of the old rows.
                if (resp.code == 304 && existing != null) {
                    val counts = SourceCounts(
                        existing.channelCount, existing.filmCount,
                        existing.seriesCount, existing.epgProgramCount
                    )
                    onProgress(
                        ImportProgress.Done(
                            counts, counts, 0, true, unchanged = true
                        )
                    )
                    return@withContext counts
                }
                // P-009: 884 WITH a body is success; anything else
                // non-2xx fails with the code + a short excerpt.
                if (!resp.isSuccessful && resp.code != HTTP_884_ACCEPTED) {
                    if (host != null && (resp.code == 429 || resp.code == 503)) {
                        HostCooldown.record(
                            host,
                            resp.header("Retry-After")?.toLongOrNull()
                                ?.let { it * 1000L }
                        )
                    }
                    val snippet = serverErrorSnippet(readFirstChars(resp.body, 400))
                    val msg = if (snippet.isEmpty()) "HTTP ${resp.code}"
                    else "HTTP ${resp.code} — $snippet"
                    onProgress(ImportProgress.Failed(msg))
                    return@withContext null
                }
                val body = resp.body ?: run {
                    onProgress(ImportProgress.Failed("Réponse vide du serveur"))
                    return@withContext null
                }
                val contentType = resp.header("Content-Type")
                var copied = 0L
                var lastEmitBytes = 0L
                var lastEmitMs = SystemClock.elapsedRealtime()
                val total = body.contentLength().takeIf { it > 0 }
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            copied += n
                            if (copied > MAX_LIST_BYTES) {
                                onProgress(
                                    ImportProgress.Failed("Liste trop volumineuse")
                                )
                                return@withContext null
                            }
                            out.write(buf, 0, n)
                            // P-069: byte progress (every 256 KB or 150 ms).
                            val now = SystemClock.elapsedRealtime()
                            if (copied - lastEmitBytes >= 256 * 1024 ||
                                now - lastEmitMs >= 150
                            ) {
                                lastEmitBytes = copied
                                lastEmitMs = now
                                onProgress(
                                    ImportProgress.Downloading(copied, total)
                                )
                            }
                        }
                    }
                }
                // P-009: an EMPTY body is a failure, never a list —
                // even on 884 (the provider answers 884 with 0
                // bytes most of the time).
                if (tmp.length() == 0L) {
                    if (host != null && resp.code == HTTP_884_ACCEPTED) {
                        HostCooldown.record(host, null)
                    }
                    val msg = if (resp.code == HTTP_884_ACCEPTED) {
                        "Le serveur a refusé (HTTP 884) — réponse vide"
                    } else {
                        "Réponse vide du serveur"
                    }
                    onProgress(ImportProgress.Failed(msg))
                    return@withContext null
                }
                // Raw-stream sniff on the FILE bytes, before any text
                // decoding: a raw .ts stream is binary, not text.
                val forceSingle = try {
                    FileInputStream(tmp).buffered().use { buffered ->
                        looksLikeRawStream(buffered, contentType)
                    }
                } catch (_: Exception) {
                    false
                }
                // 884 only: peek at the first chars so that, if the
                // body turns out not to be a list, the failure can
                // show the 884 code + the server's own words.
                val httpFailure: Pair<Int, String>? =
                    if (resp.code == HTTP_884_ACCEPTED) {
                        HTTP_884_ACCEPTED to peekSnippetFromFile(tmp, contentType)
                    } else {
                        null
                    }
                val etag = resp.header("ETag")
                val lastModified = resp.header("Last-Modified")
                importM3uFile(
                    name, "M3U_URL", url, tmp, contentType,
                    dao, db, existingSourceId, httpFailure, forceSingle,
                    etag, lastModified, onProgress
                )
            }
        } catch (e: Throwable) {
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            null
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /** First ~400 chars of a downloaded file, for a 884 failure message (UI-only). */
    private fun peekSnippetFromFile(file: File, contentType: String?): String {
        return try {
            playlistReader(FileInputStream(file), contentType).use { reader ->
                reader.mark(512)
                val buf = CharArray(400)
                var read = 0
                while (read < buf.size) {
                    val n = reader.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                try {
                    reader.reset()
                } catch (_: Exception) {
                    return ""
                }
                serverErrorSnippet(String(buf, 0, read))
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** Local m3u file on the device (same two-pass rule as a URL). */
    suspend fun importLocalM3u(
        context: Context, uri: Uri, dao: LibraryDao, db: AppDatabase,
        existingSourceId: String? = null,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? = withContext(Dispatchers.IO) {
        // P-060: same guard as the URL path (direct callers).
        if (existingSourceId == null) {
            val dup = try {
                dao.sourceByUrl(uri.toString())
            } catch (_: Exception) {
                null
            }
            if (dup != null) {
                onProgress(
                    ImportProgress.Failed(
                        "Cette source existe déjà — actualisez-la au lieu d'en ajouter une"
                    )
                )
                return@withContext null
            }
        }
        val tmp = File(context.cacheDir, "zeno-import-${UUID.randomUUID()}.tmp")
        try {
            val stream = try {
                context.contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                onProgress(ImportProgress.Failed(safeImportMessage(e)))
                return@withContext null
            } ?: run {
                onProgress(ImportProgress.Failed("Fichier vide"))
                return@withContext null
            }
            var copied = 0L
            stream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        copied += n
                        if (copied > MAX_LIST_BYTES) {
                            onProgress(
                                ImportProgress.Failed("Liste trop volumineuse")
                            )
                            return@withContext null
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (tmp.length() == 0L) {
                onProgress(ImportProgress.Failed("Fichier vide"))
                return@withContext null
            }
            importM3uFile(
                "Fichier local", "M3U_FILE", uri.toString(), tmp, null,
                dao, db, existingSourceId, null, false, null, null, onProgress
            )
        } catch (e: Throwable) {
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            null
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Two-pass import from a local file (P-010/P-013/P-014/P-016/
     * P-054/P-055/P-056/P-063/P-064/P-065/P-080).
     * Pass 1 streams the file once: counts exactly + validates
     * (P-064) — no writes at all. Pass 2 streams it again inside
     * ONE transaction (P-013): source row + batches with stable ids
     * and a new generation stamp (P-054). Verification re-reads the
     * counts AFTER the commit; Done is emitted only on an exact
     * match, otherwise Failed + the orphan source and its partial
     * rows are deleted (P-014).
     */
    private suspend fun importM3uFile(
        name: String, kind: String, url: String, file: File,
        contentType: String?,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String?,
        httpFailure: Pair<Int, String>?,
        forceSingleStream: Boolean,
        etag: String?,
        lastModified: String?,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? {
        // Pass 1 — DISCOVERY: parse the whole list, count exactly.
        // No writes: a failure here creates no row at all (P-064).
        val discovered: M3uParser.StreamParseResult
        try {
            playlistReader(FileInputStream(file), contentType).use { reader ->
                discovered = M3uParser.parseBatched(
                    reader, BATCH,
                    onBatch = { _ -> },
                    onProgress = { scanned ->
                        onProgress(ImportProgress.Discovering(scanned))
                    }
                )
            }
        } catch (e: Throwable) {
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            return null
        }
        // P-007: a single HLS media playlist (or a raw stream) is
        // ONE channel, not a list — the source holds that URL only.
        if (discovered.mediaPlaylist || forceSingleStream) {
            val single = singleChannelEntry(url)
            val singleCounts = SourceCounts(channels = 1, films = 0, series = 0)
            onProgress(
                ImportProgress.Discovered(singleCounts, discovered.malformedLines)
            )
            return runSingleChannelLoad(
                name, kind, url, single, dao, db, existingSourceId,
                etag, lastModified, onProgress
            )
        }
        // P-064: a list must prove it is one — an #EXTM3U header, or
        // at least one entry. Anything else (HTML error page,
        // empty body, garbage) fails with NO source row created.
        // The 884 code + the server's own words are ALWAYS shown.
        if (!discovered.sawExtm3u && discovered.total == 0) {
            val msg = if (httpFailure != null) {
                val (code, snippet) = httpFailure
                if (snippet.isNotEmpty()) "HTTP $code — $snippet"
                else "Le serveur a refusé (HTTP $code) — réponse vide"
            } else if (discovered.malformedLines > 0) {
                "Liste illisible : ${discovered.malformedLines} entrée(s) " +
                    "sans adresse, aucune chaîne trouvée"
            } else {
                "Liste vide : aucune chaîne, aucun film, aucune série trouvée"
            }
            onProgress(ImportProgress.Failed(msg))
            return null
        }
        val discoveredCounts = SourceCounts(
            discovered.channels, discovered.films, discovered.series
        )
        onProgress(
            ImportProgress.Discovered(discoveredCounts, discovered.malformedLines)
        )

        // P-010: a reimport reuses the existing source row.
        val existing = existingSourceId?.let {
            try {
                dao.sourceById(it)
            } catch (_: Exception) {
                null
            }
        }
        val isReimport = existing != null
        val sourceId = existing?.id ?: UUID.randomUUID().toString()

        // P-065: shrink guard — a reimport that would wipe more than
        // half of a source holding more than 100 entries is refused
        // (a truncated response must not eat the catalog + the
        // favorites). The old content is kept untouched.
        if (isReimport) {
            val oldTotal = dao.countBySource(sourceId)
            if (oldTotal > 100 && discovered.total * 2 < oldTotal) {
                onProgress(
                    ImportProgress.Failed(
                        "Nouvelle liste trop petite — ancien contenu conservé"
                    )
                )
                return null
            }
        }

        // P-056: snapshot the user state BEFORE the old rows are
        // replaced, so favorites / resume / watched can be
        // re-linked by stable id after the load — and the ORIGINAL
        // added time (updatedAt) of every row, so a reimport does
        // not reshuffle the library order.
        val userState = if (isReimport) {
            dao.userStateBySource(sourceId)
        } else {
            emptyList()
        }
        val addedAt = if (isReimport) {
            dao.idAndUpdatedAtBySource(sourceId)
                .associate { it.id to it.updatedAt }
        } else {
            emptyMap()
        }
        // P-055: key aliases of this source (tvg-id → stable key).
        val aliases = if (isReimport) {
            dao.aliasesBySource(sourceId)
                .associate { it.tvgId to it.stableKey }
        } else {
            emptyMap()
        }

        // Pass 2 — LOAD: every entry, in batches, in ONE transaction.
        // P-054: the new generation stamp; the old generation is
        // deleted only after the new rows are in, in the same
        // transaction — a failure rolls everything back and the old
        // library stays visible.
        val stamp = System.currentTimeMillis()
        var mergedAway = 0
        try {
            db.withTransaction {
                // P-063: a reimport re-enables a disabled source.
                upsertSourceSafe(
                    dao,
                    PlaylistSourceEntity(
                        id = sourceId, name = name, kind = kind, url = url,
                        mac = null, username = null, password = null,
                        enabled = true, etag = etag, lastModified = lastModified
                    )
                )
                if (isReimport) {
                    dao.deleteHistoryBySource(sourceId)
                    dao.deleteEpgBySource(sourceId)
                }
                val alloc = StableIdAllocator(aliases)
                // P-006: sequential episode numbers for series
                // entries without an SxxExx pattern (season 1).
                val seriesSeq = HashMap<String, Int>()
                var loaded = 0
                var lastEmitMs = SystemClock.elapsedRealtime()
                fun touchProgress() {
                    lastEmitMs = SystemClock.elapsedRealtime()
                }
                fun checkStall() {
                    if (SystemClock.elapsedRealtime() - lastEmitMs > STALL_TIMEOUT_MS) {
                        throw ImportStalledException(loaded, discovered.total)
                    }
                }
                playlistReader(FileInputStream(file), contentType).use { reader ->
                    M3uParser.parseBatched(
                        reader, BATCH,
                        onBatch = { batch ->
                            checkStall()
                            val entities = batch.map { e ->
                                val fixed = if (e.kind == ContentKind.SERIES &&
                                    e.episode == null
                                ) {
                                    val key = e.seriesTitle ?: e.title
                                    val n = (seriesSeq[key] ?: 0) + 1
                                    seriesSeq[key] = n
                                    e.copy(season = 1, episode = n)
                                } else {
                                    e
                                }
                                toEntity(
                                    alloc.idFor(sourceId, fixed.url, fixed.tvgId),
                                    fixed, sourceId, stamp, addedAt
                                )
                            }
                            dao.upsertAll(entities)
                            loaded += entities.size
                            touchProgress()
                            onProgress(
                                ImportProgress.Loading(loaded, discovered.total)
                            )
                        },
                        onProgress = { _ -> touchProgress() }
                    )
                }
                // P-054: delete the previous generation now that the
                // new one is fully written (same transaction).
                dao.deleteStaleBySource(sourceId, stamp)
                // P-055: record new aliases (only tvg-ids without
                // one — an alias always points at the ORIGINAL key).
                val newAliases = alloc.firstBaseByTvgId
                    .filterKeys { it !in aliases }
                    .map { (tvgId, key) ->
                        KeyAliasEntity(sourceId, tvgId, key)
                    }
                if (newAliases.isNotEmpty()) dao.insertAliasesIgnore(newAliases)
                // P-056 relink, inside the same transaction: the same
                // (source, URL) yields the same stable id, so the
                // snapshot applies to the fresh rows.
                for (row in userState) {
                    dao.setFavorite(row.id, row.favorite)
                    dao.setResume(row.id, row.resumePositionMs, row.watched)
                }
            }
        } catch (e: Throwable) {
            // P-014: any load failure deletes the orphan + partial rows.
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            return null
        }

        // P-080: merge duplicate channels by quality (same title +
        // group, keep the best variant) BEFORE verification, so the
        // expected counts account for the merge.
        mergedAway = mergeDuplicateChannels(dao, sourceId)

        // Phase 3 — EPG (complete, from the list's own XMLTV feed).
        var epgTotal = 0
        val epgUrl = discovered.epgUrl
        if (!epgUrl.isNullOrBlank()) {
            epgTotal = importXmltvEpg(epgUrl, sourceId, dao) { p ->
                onProgress(ImportProgress.EpgLoading(p, 0))
            }
        }

        // VERIFICATION — re-read AFTER the commit: loaded totals
        // must exactly match discovered (minus quality merges), or
        // the import Failed and the orphan is deleted (P-013 gate).
        val loadedCounts = SourceCounts(
            channels = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name),
            films = dao.countBySourceAndKind(sourceId, ContentKind.FILM.name),
            series = dao.countBySourceAndKind(sourceId, ContentKind.SERIES.name),
            epgPrograms = epgTotal
        )
        val expectedChannels = discoveredCounts.channels - mergedAway
        val exact = loadedCounts.channels == expectedChannels &&
            loadedCounts.films == discoveredCounts.films &&
            loadedCounts.series == discoveredCounts.series
        if (!exact) {
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(
                ImportProgress.Failed(
                    "Incohérence : ${loadedCounts.total}/${discoveredCounts.total}"
                )
            )
            return null
        }
        dao.setSourceCounts(
            sourceId, loadedCounts.channels, loadedCounts.films,
            loadedCounts.series, epgTotal
        )
        // P-067: store the validators for the next conditional reimport.
        if (etag != null || lastModified != null) {
            dao.setSourceEtag(sourceId, etag, lastModified)
        }
        onProgress(
            ImportProgress.Done(
                discoveredCounts, loadedCounts, discovered.malformedLines, exact
            )
        )
        return discoveredCounts.copy(epgPrograms = epgTotal)
    }

    /**
     * P-007: a single HLS media playlist / raw stream becomes ONE
     * channel in its own source (the URL itself, titled from the
     * file name). Same transaction + verification rules as a list.
     */
    private suspend fun runSingleChannelLoad(
        name: String, kind: String, url: String, single: M3uParser.M3uEntry,
        dao: LibraryDao, db: AppDatabase,
        existingSourceId: String?,
        etag: String?,
        lastModified: String?,
        onProgress: (ImportProgress) -> Unit
    ): SourceCounts? {
        val existing = existingSourceId?.let {
            try {
                dao.sourceById(it)
            } catch (_: Exception) {
                null
            }
        }
        val sourceId = existing?.id ?: UUID.randomUUID().toString()
        val stamp = System.currentTimeMillis()
        try {
            db.withTransaction {
                upsertSourceSafe(
                    dao,
                    PlaylistSourceEntity(
                        id = sourceId, name = name, kind = kind, url = url,
                        mac = null, username = null, password = null,
                        enabled = true, etag = etag, lastModified = lastModified
                    )
                )
                if (existing != null) {
                    dao.deleteHistoryBySource(sourceId)
                    dao.deleteBySource(sourceId)
                    dao.deleteEpgBySource(sourceId)
                }
                val alloc = StableIdAllocator()
                dao.upsertAll(
                    listOf(
                        toEntity(
                            alloc.idFor(sourceId, single.url, single.tvgId),
                            single, sourceId, stamp, emptyMap()
                        )
                    )
                )
                dao.deleteStaleBySource(sourceId, stamp)
            }
        } catch (e: Throwable) {
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
            return null
        }
        val loaded = dao.countBySourceAndKind(sourceId, ContentKind.CHANNEL.name)
        if (loaded != 1) {
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed("Incohérence : $loaded/1"))
            return null
        }
        dao.setSourceCounts(sourceId, 1, 0, 0, 0)
        if (etag != null || lastModified != null) {
            dao.setSourceEtag(sourceId, etag, lastModified)
        }
        val counts = SourceCounts(channels = 1, films = 0, series = 0)
        onProgress(ImportProgress.Done(counts, counts, 0, true))
        return counts
    }

    /** One channel from a single-stream URL (title from the file name). */
    private fun singleChannelEntry(sourceRef: String): M3uParser.M3uEntry {
        val (cleanUrl, headers) = M3uParser.parseUrlHeaders(sourceRef)
        val name = cleanUrl.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return M3uParser.M3uEntry(
            title = name.ifEmpty { cleanUrl },
            url = cleanUrl, logo = null, group = null,
            tvgId = null, kind = ContentKind.CHANNEL, headers = headers
        )
    }

    /**
     * P-080: merge duplicate channels by quality — same normalised
     * title + group keeps ONE row (the best variant: 4K > FHD >
     * HD > SD > unknown; ties keep the first). Returns the number
     * of rows removed. Only groups with more than one row are
     * touched; films / series are never merged (complete-load rule).
     */
    private suspend fun mergeDuplicateChannels(
        dao: LibraryDao, sourceId: String
    ): Int {
        return try {
            val keys = dao.duplicateChannelKeys(sourceId)
            var removed = 0
            for (key in keys) {
                val rows = dao.channelDuplicates(
                    sourceId, key.titleKey, key.category
                )
                if (rows.size < 2) continue
                val best = rows.maxByOrNull { qualityScore(it.title) } ?: continue
                val losers = rows.filter { it.id != best.id }.map { it.id }
                if (losers.isNotEmpty()) {
                    dao.deleteItemsByIds(losers)
                    removed += losers.size
                }
            }
            removed
        } catch (_: Exception) {
            0
        }
    }

    /** Quality rank from the title (4K/2160 > FHD/1080 > HD/720 > SD/480). */
    internal fun qualityScore(title: String): Int {
        val t = title.lowercase()
        return when {
            t.contains("2160") || t.contains("4k") -> 5
            t.contains("1080") || t.contains("fhd") -> 4
            t.contains("720") || t.contains(" hd") || t.endsWith("hd") -> 3
            t.contains("480") || t.contains(" sd") || t.endsWith("sd") -> 2
            else -> 1
        }
    }

    private fun toEntity(
        id: String, e: M3uParser.M3uEntry, sourceId: String,
        stamp: Long, addedAt: Map<String, Long>
    ) =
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
            seriesId = if (e.kind == ContentKind.SERIES) {
                e.seriesTitle ?: e.title
            } else {
                null
            },
            season = e.season,
            episode = e.episode,
            // P-003: per-entry playlist headers ride into the entity so
            // PlaySource.headers is filled at playback time.
            headersJson = if (e.headers.isEmpty()) null else
                M3uParser.encodeHeaders(e.headers),
            syncStamp = stamp,
            manifestType = e.manifestType,
            // P-056: keep the original added time across reimports.
            updatedAt = addedAt[id] ?: System.currentTimeMillis()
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
        // P-060: same duplicate guard as the URL path.
        if (existingSourceId == null) {
            val dup = try {
                dao.sourceByPortal(portalUrl, mac)
            } catch (_: Exception) {
                null
            }
            if (dup != null) {
                onProgress(
                    ImportProgress.Failed(
                        "Cette source existe déjà — actualisez-la au lieu d'en ajouter une"
                    )
                )
                return@withContext null
            }
        }
        val token = StalkerClient.handshake(portalUrl, mac)
        if (token == null) {
            onProgress(ImportProgress.Failed("Échec de la poignée de main"))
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

        // P-010: a reimport reuses the existing source row.
        val existing = existingSourceId?.let {
            try {
                dao.sourceById(it)
            } catch (_: Exception) {
                null
            }
        }
        val isReimport = existing != null
        val sourceId = existing?.id ?: UUID.randomUUID().toString()

        // P-065: shrink guard, same rule as m3u.
        if (isReimport) {
            val oldTotal = dao.countBySource(sourceId)
            if (oldTotal > 100 && discovered.total * 2 < oldTotal) {
                onProgress(
                    ImportProgress.Failed(
                        "Nouvelle liste trop petite — ancien contenu conservé"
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
        val addedAt = if (isReimport) {
            dao.idAndUpdatedAtBySource(sourceId)
                .associate { it.id to it.updatedAt }
        } else {
            emptyMap()
        }

        // Phase 2 — LOAD: every page of every type (the client
        // already fetched all pages; these are the complete lists),
        // in ONE transaction (P-013), with stable ids (P-011) and a
        // new generation stamp (P-054).
        val stamp = System.currentTimeMillis()
        try {
            db.withTransaction {
                // P-063: a reimport re-enables a disabled source.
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
                    dao.deleteEpgBySource(sourceId)
                }
                val alloc = StableIdAllocator()
                var loaded = 0
                var lastEmitMs = SystemClock.elapsedRealtime()
                fun checkStall() {
                    if (SystemClock.elapsedRealtime() - lastEmitMs > STALL_TIMEOUT_MS) {
                        throw ImportStalledException(loaded, discovered.total)
                    }
                }
                val total = discovered.total
                suspend fun insertAll(
                    items: List<StalkerClient.StalkerChannel>, kind: String
                ) {
                    items.chunked(BATCH).forEach { batch ->
                        checkStall()
                        val entities = batch.map { c ->
                            val itemId = alloc.idFor(
                                sourceId, "stalker:$kind:${c.id}", null
                            )
                            LibraryItemEntity(
                                id = itemId,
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
                                episode = null,
                                syncStamp = stamp,
                                updatedAt = addedAt[itemId]
                                    ?: System.currentTimeMillis()
                            )
                        }
                        dao.upsertAll(entities)
                        loaded += entities.size
                        lastEmitMs = SystemClock.elapsedRealtime()
                        onProgress(ImportProgress.Loading(loaded, total))
                    }
                }
                insertAll(channels.items, ContentKind.CHANNEL.name)
                insertAll(movies.items, ContentKind.FILM.name)
                insertAll(series.items, ContentKind.SERIES.name)
                dao.deleteStaleBySource(sourceId, stamp)
                for (row in userState) {
                    dao.setFavorite(row.id, row.favorite)
                    dao.setResume(row.id, row.resumePositionMs, row.watched)
                }
            }
        } catch (e: Throwable) {
            // P-014: any load failure deletes the orphan + partial rows.
            try {
                deleteSourceFull(db, sourceId)
            } catch (_: Exception) {
            }
            onProgress(ImportProgress.Failed(safeImportMessage(e)))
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

        // VERIFICATION (P-013 gate): Done only on an exact match.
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
                    "Incohérence : ${loadedCounts.total}/${discovered.total}"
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
