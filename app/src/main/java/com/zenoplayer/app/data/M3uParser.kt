package com.zenoplayer.app.data

import java.io.BufferedReader
import org.json.JSONObject

/**
 * #EXTM3U parser + content classification (prototype decision 12:38).
 *
 * When a list contains many channels, many films and many series, the
 * app separates the content into THREE separate interfaces:
 * Channels / Films / Series. Classification rules:
 *  - group-title containing "série/series/مسلسل" or a S01E01 pattern
 *    in the title -> SERIES (episode)
 *  - group-title containing "film/movie/سينما" or a video file
 *    extension (.mkv/.mp4/.avi) in a VOD group -> FILM
 *  - otherwise (live stream, no file extension) -> CHANNEL
 *
 * COMPLETE-LOAD RULE (no omissions): the parser NEVER silently drops
 * an entry. Unusual characters, missing logos and duplicate names or
 * duplicate URLs are all kept — every playable line becomes an entry.
 * The only lines that cannot become entries are #EXTINF headers with
 * no URL after them; those are COUNTED as malformed and reported to
 * the caller (never hidden). Bare URL lines (no #EXTINF above them)
 * become entries titled from the file name. Parsing is streaming
 * (line by line, background thread, progress callback) so lists of
 * tens of thousands of entries work without blocking the UI.
 *
 * v1.0.2 (P3 — Prysm m3u-parser): per-entry HTTP headers are
 * extracted from the playlist and carried on [M3uEntry.headers]
 * (then into PlaySource.headers): #EXTVLCOPT, KODIPROP
 * stream_headers, #EXTHTTP JSON, #EXTINF attributes, and the VLC
 * `|` URL syntax. Priority: `|` > KODIPROP/EXTVLCOPT/EXTHTTP >
 * EXTINF. Header names are normalised (user-agent → User-Agent,
 * referer → Referer, origin → Origin).
 *
 * v1.0.2 (C-4): HLS directives (#EXT-X-*) are IGNORED — they are
 * neither entries nor malformed lines. Before this fix an HLS
 * playlist imported as a "list" turned every `.ts` segment into a
 * bogus «Sans titre» entry.
 */
object M3uParser {

    data class M3uEntry(
        val title: String,
        val url: String,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val kind: ContentKind,
        /** Per-entry HTTP headers (P3): User-Agent / Referer / … */
        val headers: Map<String, String> = emptyMap()
    )

    data class Classification(
        val channels: List<M3uEntry>,
        val films: List<M3uEntry>,
        val series: List<M3uEntry>
    )

    /** Result of a full parse: every entry, plus what could not be one. */
    data class ParseResult(
        val entries: List<M3uEntry>,
        /** #EXTINF headers with no playable URL after them. */
        val malformedLines: Int,
        /** XMLTV EPG feed declared by the list (#EXTM3U x-tvg-url). */
        val epgUrl: String?
    )

    private val SERIES_EPISODE = Regex("(?i)s\\d{1,2}e\\d{1,3}")
    private val VIDEO_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|ts)$")
    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS = listOf("film", "movie", "cinéma", "cinema", "vod", "فيلم")
    private val URL_LIKE = Regex("(?i)^(https?|rtsp|rtmp|rtmps|mms|ftp|file)://.+")

    /**
     * P2 — stable item id (Prysm: DJB2 hash of the URL).
     * The seed is `sourceId + "\n" + url`: the id is stable across
     * reimports of the SAME source (P1 keeps the source id), but
     * two different sources sharing one channel URL get different
     * ids — a globally URL-only id would collide across sources
     * (Prysm has a single playlist namespace; this app has many
     * sources). Favorites and resume positions survive a reimport
     * because the same (source, URL) always yields the same id.
     * A caller that meets the same id twice in one import (a
     * duplicate URL, or a hash collision) suffixes deterministically
     * (`-2`, `-3`, … in list order) so duplicates are still kept.
     */
    fun stableChannelId(sourceId: String, url: String): String {
        var h = 5381L
        val seed = "$sourceId\n$url"
        for (ch in seed) {
            h = ((h shl 5) + h + ch.code) and 0xFFFFFFFFL
        }
        return "ch-%08x".format(h)
    }

    /** Result of a streaming parse: counts only, no entries held. */
    data class StreamParseResult(
        val channels: Int,
        val films: Int,
        val series: Int,
        /** #EXTINF headers with no playable URL after them. */
        val malformedLines: Int,
        /** XMLTV EPG feed declared by the list (#EXTM3U x-tvg-url). */
        val epgUrl: String?,
        /** True once an #EXTM3U header was seen (P10 validity). */
        val sawExtm3u: Boolean
    ) {
        val total: Int get() = channels + films + series
    }

    /** One parsed entry waiting for its header window to close. */
    private data class PendingEntry(
        val urlLineNo: Int,
        val entry: M3uEntry,
        val extinfHeaders: Map<String, String>,
        val pipeHeaders: Map<String, String>
    )

    /**
     * P7 — streaming parse: reads line by line and emits finished
     * batches to [onBatch] (written and released by the caller),
     * so a 150k-entry list never sits in memory as a whole. Only
     * the current batch, a few pending entries and a sliding
     * window of header directives are held.
     *
     * The P3 header window ([urlLine - 30, urlLine + 5]) is
     * honoured exactly: an entry is emitted only after 5 more
     * lines have been read past its URL line, and directives older
     * than the oldest pending entry's window are pruned — so the
     * merged headers are identical to the old whole-file parse.
     */
    suspend fun parseBatched(
        reader: BufferedReader,
        batchSize: Int = 500,
        onBatch: suspend (List<M3uEntry>) -> Unit,
        onProgress: (scanned: Int) -> Unit = {}
    ): StreamParseResult {
        val batch = mutableListOf<M3uEntry>()
        val pendingEntries = ArrayDeque<PendingEntry>()
        val directives = mutableListOf<Pair<Int, String>>()
        var malformed = 0
        var epgUrl: String? = null
        var sawExtm3u = false
        var scanned = 0
        var channels = 0
        var films = 0
        var series = 0
        var pending: PendingExtinf? = null

        suspend fun flushDue(forceAll: Boolean = false) {
            while (pendingEntries.isNotEmpty() &&
                (forceAll || pendingEntries.first().urlLineNo <= scanned - 5)
            ) {
                val pe = pendingEntries.removeFirst()
                val window = windowHeaders(directives, pe.urlLineNo)
                val all = pe.extinfHeaders + window + pe.pipeHeaders
                val merged = if (all.isEmpty()) pe.entry
                else pe.entry.copy(headers = all)
                batch += merged
                when (merged.kind) {
                    ContentKind.CHANNEL -> channels++
                    ContentKind.FILM -> films++
                    ContentKind.SERIES -> series++
                    else -> {}
                }
                if (batch.size >= batchSize) {
                    onBatch(batch.toList())
                    batch.clear()
                }
            }
            // Prune directives that can no longer apply: a directive
            // at line D serves URL lines in [D - 5, D + 30]; anything
            // below (oldest pending URL line - 30) is dead.
            val floor = (pendingEntries.firstOrNull()?.urlLineNo
                ?: (scanned + 1)) - 30
            directives.removeAll { it.first < floor }
        }

        reader.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                scanned++
                if (scanned % 200 == 0) onProgress(scanned)
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXTM3U") -> {
                        sawExtm3u = true
                        epgUrl = parseAttrs(line)["x-tvg-url"]
                            ?.takeIf { it.isNotBlank() } ?: epgUrl
                        // An #EXTM3U header ends a pending entry with no URL.
                        if (pending != null) { malformed++; pending = null }
                    }
                    line.startsWith("#EXTINF:") -> {
                        // Previous #EXTINF never got its URL line.
                        if (pending != null) malformed++
                        pending = PendingExtinf(parseAttrs(line), line)
                    }
                    // C-4: HLS directives (#EXT-X-STREAM-INF,
                    // #EXT-X-KEY, #EXT-X-VERSION, …) are part of a
                    // playlist's own syntax — ignore them entirely:
                    // not entries, not malformed.
                    line.startsWith("#EXT-X-") -> {
                        // Deliberately nothing.
                    }
                    line.startsWith("#KODIPROP:") ||
                        line.startsWith("#EXTVLCOPT:") ||
                        line.startsWith("#EXTHTTP:") -> {
                        directives += scanned to line
                    }
                    line.startsWith("#") -> {
                        // Other directives (#EXTGRP, #EXTVLCOPT, …): a
                        // pending #EXTINF with no URL yet is malformed.
                        if (pending != null) { malformed++; pending = null }
                    }
                    else -> {
                        // A URL line: it belongs to the pending #EXTINF,
                        // or it is a bare URL (its own entry).
                        // P3: split a VLC-style `|` header suffix first.
                        val (cleanUrl, pipeHeaders) = parseUrlHeaders(line)
                        val p = pending
                        if (p != null) {
                            val title = p.line.substringAfterLast(",", "").trim()
                                .ifEmpty { p.attrs["tvg-name"] ?: "Sans titre" }
                            pendingEntries += PendingEntry(
                                urlLineNo = scanned,
                                entry = M3uEntry(
                                    title = title,
                                    url = cleanUrl,
                                    logo = p.attrs["tvg-logo"],
                                    group = p.attrs["group-title"],
                                    tvgId = p.attrs["tvg-id"],
                                    kind = classify(
                                        title, cleanUrl, p.attrs["group-title"]
                                    )
                                ),
                                extinfHeaders = extinfHeaders(p.attrs),
                                pipeHeaders = pipeHeaders
                            )
                            pending = null
                        } else if (looksLikeMediaUrl(cleanUrl)) {
                            val title = titleFromUrl(cleanUrl)
                            pendingEntries += PendingEntry(
                                urlLineNo = scanned,
                                entry = M3uEntry(
                                    title = title,
                                    url = cleanUrl,
                                    logo = null,
                                    group = null,
                                    tvgId = null,
                                    kind = classify(title, cleanUrl, null)
                                ),
                                extinfHeaders = emptyMap(),
                                pipeHeaders = pipeHeaders
                            )
                        }
                    }
                }
                flushDue()
            }
        }
        if (pending != null) malformed++
        // End of file closes every remaining header window.
        flushDue(forceAll = true)
        if (batch.isNotEmpty()) onBatch(batch.toList())
        onProgress(scanned)
        return StreamParseResult(
            channels, films, series, malformed, epgUrl, sawExtm3u
        )
    }

    /** Streaming parse: reads line by line, reports progress. */
    suspend fun parse(
        reader: BufferedReader,
        onProgress: (scanned: Int) -> Unit = {}
    ): ParseResult {
        val entries = mutableListOf<M3uEntry>()
        val r = parseBatched(
            reader, onBatch = { entries += it }, onProgress = onProgress
        )
        return ParseResult(entries, r.malformedLines, r.epgUrl)
    }

    private data class PendingExtinf(val attrs: Map<String, String>, val line: String)

    // ------------------------------------------------------------------
    // P3 — header extraction (Prysm m3u-parser.ts)
    // ------------------------------------------------------------------

    /** Normalise common header names (Prysm): user-agent → User-Agent,
     *  referer → Referer, origin → Origin; anything else unchanged. */
    fun normalizeHeaderName(name: String): String = when (name.lowercase()) {
        "user-agent" -> "User-Agent"
        "referer", "referrer" -> "Referer"
        "origin" -> "Origin"
        else -> name
    }

    /** VLC-style URL headers: `http://…|User-Agent:foo|Referer:bar`
     *  → clean URL + headers. Split on the FIRST ':' per entry. */
    fun parseUrlHeaders(url: String): Pair<String, Map<String, String>> {
        val pipe = url.indexOf('|')
        if (pipe == -1) return url to emptyMap()
        val clean = url.substring(0, pipe)
        val headers = mutableMapOf<String, String>()
        for (entry in url.substring(pipe + 1).split('|')) {
            val colon = entry.indexOf(':')
            if (colon == -1) continue
            val name = entry.substring(0, colon).trim()
            val value = entry.substring(colon + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                headers[normalizeHeaderName(name)] = value
            }
        }
        return clean to headers
    }

    /** `#KODIPROP:inputstream.adaptive.stream_headers` value:
     *  `key1=value1&key2=value2` — split each pair on the FIRST '='
     *  only, so values keep their '=' and ':' (tokens, URLs). */
    fun parseKodiStreamHeaders(value: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (pair in value.split('&')) {
            val eq = pair.indexOf('=')
            if (eq == -1) continue
            val key = pair.substring(0, eq).trim()
            val v = pair.substring(eq + 1).trim()
            if (key.isNotEmpty() && v.isNotEmpty()) {
                out[normalizeHeaderName(key)] = v
            }
        }
        return out
    }

    /** `#EXTHTTP:{"User-Agent":"…","Referer":"…"}` (OTT Navigator). */
    fun parseExtHttpJson(line: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        return try {
            val json = JSONObject(line.substringAfter("#EXTHTTP:").trim())
            for (key in json.keys()) {
                val v = json.optString(key, "")
                if (v.isNotBlank()) out[normalizeHeaderName(key)] = v
            }
            out
        } catch (_: Exception) {
            out
        }
    }

    /** #EXTINF attributes that are headers (lowest priority). */
    private fun extinfHeaders(attrs: Map<String, String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for ((k, v) in attrs) {
            when (k.lowercase()) {
                "http-user-agent" -> out["User-Agent"] = v
                "http-referrer", "http-referer" -> out["Referer"] = v
                "http-origin" -> out["Origin"] = v
            }
        }
        return out
    }

    /** Headers from directive lines in the [urlLineNo - 30,
     *  urlLineNo + 5] window (Prysm: some providers put #KODIPROP
     *  after #EXTINF but before the URL, others interleave them). */
    private fun windowHeaders(
        directives: List<Pair<Int, String>>,
        urlLineNo: Int
    ): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for ((lineNo, line) in directives) {
            if (lineNo < urlLineNo - 30 || lineNo > urlLineNo + 5) continue
            when {
                line.startsWith("#KODIPROP:") -> {
                    val rest = line.removePrefix("#KODIPROP:")
                    val eq = rest.indexOf('=')
                    if (eq == -1) continue
                    val key = rest.substring(0, eq).trim()
                    val value = rest.substring(eq + 1).trim()
                    if (key == "inputstream.adaptive.stream_headers") {
                        out.putAll(parseKodiStreamHeaders(value))
                    }
                    // license_type / license_key are DRM — ignored
                    // (no DRM in this app, by design).
                }
                line.startsWith("#EXTVLCOPT:") -> {
                    val rest = line.removePrefix("#EXTVLCOPT:")
                    val eq = rest.indexOf('=')
                    if (eq == -1) continue
                    val key = rest.substring(0, eq).trim().lowercase()
                    val value = rest.substring(eq + 1).trim()
                    when (key) {
                        "http-user-agent" -> out["User-Agent"] = value
                        "http-referrer", "http-referer" -> out["Referer"] = value
                        "http-origin" -> out["Origin"] = value
                    }
                }
                line.startsWith("#EXTHTTP:") -> {
                    out.putAll(parseExtHttpJson(line))
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Classification helpers
    // ------------------------------------------------------------------

    private fun looksLikeMediaUrl(line: String): Boolean {
        if (URL_LIKE.containsMatchIn(line)) return true
        // Local path or bare file name with a media extension.
        return VIDEO_EXT.containsMatchIn(line.substringBefore('?')) ||
            line.endsWith(".m3u8", ignoreCase = true)
    }

    private fun titleFromUrl(url: String): String {
        val name = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBeforeLast('.', "")
            .replace("%20", " ").replace('_', ' ').trim()
        return name.ifEmpty { url }
    }

    /** In-memory parse (kept for the self-test and small inputs). */
    suspend fun parse(text: String): List<M3uEntry> =
        parse(text.reader().buffered()).entries

    fun classify(entries: List<M3uEntry>): Classification {
        return Classification(
            channels = entries.filter { it.kind == ContentKind.CHANNEL },
            films = entries.filter { it.kind == ContentKind.FILM },
            series = entries.filter { it.kind == ContentKind.SERIES }
        )
    }

    private fun classify(title: String, url: String, group: String?): ContentKind {
        val g = group?.lowercase().orEmpty()
        val t = title.lowercase()
        if (SERIES_WORDS.any { g.contains(it) } || SERIES_EPISODE.containsMatchIn(title)) {
            return ContentKind.SERIES
        }
        if (FILM_WORDS.any { g.contains(it) } || VIDEO_EXT.containsMatchIn(url)) {
            // A video file in a series group is a series episode.
            if (SERIES_EPISODE.containsMatchIn(title)) return ContentKind.SERIES
            return ContentKind.FILM
        }
        return ContentKind.CHANNEL
    }

    private fun parseAttrs(line: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("""([\w-]+)="([^"]*)"""")
        for (m in re.findAll(line)) out[m.groupValues[1]] = m.groupValues[2]
        return out
    }

    /**
     * C-4: URL-only hint — "could this URL be a playlist?" (.m3u /
     * .m3u8). The old version had an `||`/`&&` precedence bug
     * (`u.endsWith(".m3u") || u.endsWith(".m3u8") && …`) and, worse,
     * a URL alone CANNOT tell a list from a single HLS stream — the
     * real decision is [isSingleHlsStream] on the fetched content.
     * Callers must peek at the content before importing.
     */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return u.endsWith(".m3u") || u.endsWith(".m3u8")
    }

    /**
     * C-4: content-based decision on the first ~2 KB of the fetched
     * body: `#EXT-X-STREAM-INF` (master playlist) or `#EXTINF` +
     * `.ts` segments = a SINGLE HLS stream (open it directly, do
     * NOT import it as a list); many http(s) URLs = a channel list.
     */
    fun isSingleHlsStream(sample: String): Boolean {
        if (sample.contains("#EXT-X-STREAM-INF")) return true
        return sample.contains("#EXTINF") && sample.contains(".ts")
    }
}
