package com.zenoplayer.app.data

import java.io.BufferedReader

/**
 * #EXTM3U parser + content classification.
 *
 * v1.0.2 (P-006 — MASTER-REPORT, port of Zeno TV v1.0.6 `M3uParser`):
 * rewritten on the TV pattern — `streamEntries` is a lazy pull-based
 * stream (no whole `List` in memory), `parseAttrs` is a single linear
 * hand-rolled scan over the #EXTINF HEADER ONLY (no regex at all —
 * the old two-regex scan over the whole line, title included, was
 * quadratic and froze TV's import at 41800 / 150429 on one long
 * unbroken word run), the title starts after the FIRST comma OUTSIDE
 * quotes, and any `#` directive between #EXTINF and its URL (notably
 * #EXTGRP / #EXTVLCOPT) never kills the pending entry — only a new
 * #EXTINF, a second #EXTM3U, or end-of-file closes it.
 *
 * When a list contains many channels, many films and many series, the
 * app separates the content into THREE separate interfaces:
 * Channels / Films / Series. Classification (P-033, Lumora priority):
 *  - explicit `tvg-type` first, then URL structure (`/series/`,
 *    `/movie/`/…`/vod/`, `/live/`), then group-title, then the
 *    SxxExx pattern in the title, then a VOD file extension —
 *    `.ts` is a LIVE transport stream, never a film (only real VOD
 *    extensions .mkv/.mp4/.avi/.mov/.webm/.m4v make a FILM alone),
 *    and `.ts`/`.m3u8`/`.m4s`/`.mpd` never count as VOD evidence.
 *    The group word "Cinema" is ambiguous (a live cinema channel)
 *    and does NOT force FILM on its own.
 *
 * COMPLETE-LOAD RULE (no omissions): the parser NEVER silently drops
 * an entry. Unusual characters, missing logos and duplicate names or
 * duplicate URLs are all kept — every playable line becomes an entry.
 * The only lines that cannot become entries are #EXTINF headers with
 * no URL after them; those are COUNTED as malformed (P-031) and
 * reported to the caller (never hidden). Bare URL lines (no #EXTINF
 * above them) become entries titled from the file name. Parsing is
 * streaming (line by line, background thread, progress callback) so
 * lists of tens of thousands of entries work without blocking the UI.
 *
 * P-007: the content decides whether a source is a playlist or a
 * single HLS media playlist (`#EXT-X-STREAM-INF` / TARGETDURATION /
 * MEDIA-SEQUENCE with NO channel-like #EXTINF) — `isPlaylistUrl`
 * (extension guessing) is GONE: any http(s) URL may be a playlist,
 * only the fetched content decides. A media playlist collapses to
 * ONE channel (see SourceImporter), never to bogus `.ts` entries.
 *
 * Headers (P-003, Prysm m3u-parser): per-entry HTTP headers from
 * #EXTVLCOPT / #KODIPROP:inputstream.adaptive.stream_headers /
 * #EXTHTTP:{JSON} / #EXTINF http-user-agent+referrer / VLC `|`
 * URL syntax, priority `|` > directives > EXTINF. `manifest_type`
 * (KODIPROP) is captured separately as [M3uEntry.manifestType]
 * (P-049) — it is a routing hint, not a header.
 *
 * EPG: none. `tvg-id` / `tvg-logo` / `tvg-name` are kept as plain
 * attributes (logo + display name only). `x-tvg-url` is still READ
 * into [StreamParseResult.epgUrl] (pre-existing v1.0.1 baseline
 * behaviour — the XMLTV load that consumes it is untouched, not
 * extended, not deleted).
 */
object M3uParser {

    data class M3uEntry(
        val title: String,
        val url: String,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val kind: ContentKind,
        /** Series base title ("Breaking Bad" for "Breaking Bad S01E01"). */
        val seriesTitle: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        /** Declared manifest type from KODIPROP (`hls` / `mpd`, P-049). */
        val manifestType: String? = null,
        /** Per-channel request headers (P-003): User-Agent / Referer / … */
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
        val epgUrl: String?,
        /**
         * True when the text is a single HLS *media* playlist (one
         * stream) AND no channel-like #EXTINF entry was seen.
         */
        val mediaPlaylist: Boolean = false
    )

    private val SERIES_EPISODE = Regex("(?i)s\\d{1,4}e\\d{1,4}")
    private val SERIES_EPISODE_FULL = Regex("(?i)\\bs(\\d{1,4})e(\\d{1,4})\\b")
    private val SERIES_SEASON_EPISODE_WORDS =
        Regex("(?i)\\bseason\\s*(\\d{1,2})\\s*episode\\s*(\\d{1,3})\\b")
    private val SERIES_X_PATTERN = Regex("(?i)\\b(\\d{1,2})x(\\d{1,3})\\b")
    /** VOD file extensions only — .ts is a live stream, not a film. */
    private val VOD_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v)$")
    private val VIDEO_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|ts)$")
    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS = listOf("film", "movie", "vod", "فيلم", "أفلام", "افلام")
    private val URL_LIKE = Regex("(?i)^(https?|rtsp|rtmp|rtmps|mms|ftp|file)://.+")
    private val MEDIA_PLAYLIST_MARKERS = listOf(
        "#EXT-X-STREAM-INF", "#EXT-X-TARGETDURATION", "#EXT-X-MEDIA-SEQUENCE"
    )

    /**
     * P-011 (old P2) — stable item id (Prysm: DJB2 hash of the URL).
     * The seed is `sourceId + "\n" + url`: the id is stable across
     * reimports of the SAME source, but two different sources sharing
     * one channel URL get different ids. Favorites and resume
     * positions survive a reimport because the same (source, URL)
     * always yields the same id. A caller that meets the same id
     * twice in one import (a duplicate URL, or a hash collision)
     * suffixes deterministically (`-2`, `-3`, … in list order) so
     * duplicates are still kept.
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
        /** Series EPISODE lines (the load total, not distinct series). */
        val series: Int,
        /** #EXTINF headers with no playable URL after them. */
        val malformedLines: Int,
        /** XMLTV EPG feed declared by the list (#EXTM3U x-tvg-url). */
        val epgUrl: String?,
        /** True once an #EXTM3U header was seen (P-064 validity). */
        val sawExtm3u: Boolean,
        /** True when the content is a single HLS media playlist. */
        val mediaPlaylist: Boolean = false
    ) {
        val total: Int get() = channels + films + series
    }

    /**
     * P-006/P-016 — streaming parse: reads line by line and emits
     * finished batches to [onBatch] (written and released by the
     * caller), so a 150k-entry list never sits in memory as a whole.
     * Only the current batch is held. The P-003 header window
     * ([urlLine − 30, urlLine + 5]) is honoured by [streamEntries]
     * itself (directive window + 5-line lookahead).
     */
    suspend fun parseBatched(
        reader: BufferedReader,
        batchSize: Int = 500,
        onBatch: suspend (List<M3uEntry>) -> Unit,
        onProgress: (scanned: Int) -> Unit = {}
    ): StreamParseResult {
        val batch = mutableListOf<M3uEntry>()
        var channels = 0
        var films = 0
        var series = 0
        var malformed = 0
        var epgUrl: String? = null
        var sawExtm3u = false
        var mediaPlaylist = false
        reader.use {
            val stream = streamEntries(reader, onProgress)
            for (e in stream) {
                batch += e
                when (e.kind) {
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
            malformed = stream.malformed
            mediaPlaylist = stream.mediaPlaylist
            epgUrl = stream.epgUrl
            sawExtm3u = stream.sawExtm3u
        }
        if (batch.isNotEmpty()) onBatch(batch.toList())
        return StreamParseResult(
            channels, films, series, malformed, epgUrl, sawExtm3u, mediaPlaylist
        )
    }

    /** Streaming parse: reads line by line, reports progress. */
    suspend fun parse(
        reader: BufferedReader,
        onProgress: (scanned: Int) -> Unit = {}
    ): ParseResult {
        val entries = mutableListOf<M3uEntry>()
        var malformed = 0
        var epgUrl: String? = null
        var mediaPlaylist = false
        reader.use {
            val stream = streamEntries(reader, onProgress)
            for (e in stream) entries += e
            malformed = stream.malformed
            mediaPlaylist = stream.mediaPlaylist
            epgUrl = stream.epgUrl
        }
        return ParseResult(entries, malformed, epgUrl, mediaPlaylist)
    }

    internal class ScanOutcomeBox(
        var malformed: Int = 0,
        var mediaPlaylist: Boolean = false,
        var epgUrl: String? = null,
        var sawExtm3u: Boolean = false
    )

    /**
     * Pull-based entry stream (P-006): the same line state machine
     * as [parse]/[parseBatched], but as a lazy [Sequence] — the
     * caller pulls one entry at a time and may do suspend work
     * (database writes) between pulls. Nothing is ever accumulated:
     * one line in, one entry out. [malformed], [mediaPlaylist],
     * [epgUrl] and [sawExtm3u] are valid once the sequence is
     * exhausted. The caller owns the reader and must close it
     * (e.g. with `use`) after the loop.
     */
    class EntryStream internal constructor(
        private val sequence: Sequence<M3uEntry>,
        private val outcome: ScanOutcomeBox
    ) : Sequence<M3uEntry> by sequence {
        /** #EXTINF headers with no playable URL after them. */
        val malformed: Int get() = outcome.malformed
        /** True when the text is a single HLS *media* playlist. */
        val mediaPlaylist: Boolean get() = outcome.mediaPlaylist
        /** XMLTV EPG feed declared by the list (#EXTM3U x-tvg-url). */
        val epgUrl: String? get() = outcome.epgUrl
        /** True once an #EXTM3U header was seen. */
        val sawExtm3u: Boolean get() = outcome.sawExtm3u
    }

    /**
     * Streaming entry source for the importer: each pull reads the
     * next entry from the reader, nothing is retained.
     */
    fun streamEntries(
        reader: BufferedReader,
        onProgress: (scanned: Int) -> Unit = {}
    ): EntryStream {
        val outcome = ScanOutcomeBox()
        val seq = sequence {
            var malformed = 0
            var scanned = 0
            var mediaPlaylist = false
            var sawChannelExtinf = false
            var sawExtm3u = false
            var epgUrl: String? = null
            var pending: PendingExtinf? = null
            // Last #EXTGRP seen: the group of the NEXT #EXTINF only.
            // It is consumed by that one entry and never leaks to
            // the entries after it.
            var lastExtgrp: String? = null
            // Last KODIPROP manifest_type seen: the declared type of
            // the NEXT entry only (P-049).
            var lastManifestType: String? = null
            // P-003: header-directive lines seen recently. Only
            // directive lines are kept (bounded, small), each with
            // its line number — the search window is 30 lines
            // before the URL (Prysm) + 5 lines after it (lookahead
            // below). Older entries are evicted as lines pass.
            val directiveWindow = ArrayDeque<Pair<Int, String>>()
            fun noteDirective(line: String) {
                directiveWindow.addLast(scanned to line)
                while (directiveWindow.isNotEmpty() &&
                    directiveWindow.first().first < scanned - 30
                ) directiveWindow.removeFirst()
            }

            // Pushback line source: the 5-after lookahead pulls
            // lines ahead and pushes them back, so the main loop
            // still processes every line exactly once, in order.
            val lineIterator = reader.lineSequence().iterator()
            val pushback = ArrayDeque<String>()
            fun nextRaw(): String? =
                if (pushback.isNotEmpty()) pushback.removeFirst()
                else if (lineIterator.hasNext()) lineIterator.next() else null

            var raw: String? = nextRaw()
            while (raw != null) {
                val line = raw.trim().removePrefix("\uFEFF")
                scanned++
                if (scanned % 200 == 0) onProgress(scanned)
                if (line.isEmpty()) {
                    raw = nextRaw()
                    continue
                }
                if (MEDIA_PLAYLIST_MARKERS.any { line.startsWith(it) }) {
                    mediaPlaylist = true
                }
                when {
                    line.startsWith("#EXTM3U") -> {
                        sawExtm3u = true
                        // Baseline compat: the x-tvg-url value is
                        // still recorded (see class doc) — nothing
                        // new is built on it.
                        parseAttrs(headerBeforeTitle(line))["x-tvg-url"]
                            ?.takeIf { it.isNotBlank() }?.let { epgUrl = it }
                        // An #EXTM3U header ends a pending entry with no URL.
                        if (pending != null) { malformed++; pending = null }
                    }
                    line.startsWith("#EXTINF:") -> {
                        // Previous #EXTINF never got its URL line.
                        if (pending != null) malformed++
                        val attrs = parseAttrs(headerBeforeTitle(line)).toMutableMap()
                        if (attrs["group-title"].isNullOrBlank()) {
                            lastExtgrp?.let { attrs["group-title"] = it }
                        }
                        lastExtgrp = null // consumed by this entry only
                        val manifestType = lastManifestType
                        lastManifestType = null
                        // Channel-like #EXTINF: attributes or a title.
                        // A media-playlist segment (#EXTINF:10.0,)
                        // has neither and does not count.
                        if (attrs.isNotEmpty() || titleFromExtinf(line).isNotEmpty()) {
                            sawChannelExtinf = true
                        }
                        pending = PendingExtinf(attrs, line, manifestType)
                    }
                    line.startsWith("#EXTGRP:") -> {
                        // The group of the pending entry (when it
                        // follows #EXTINF) or of the NEXT #EXTINF
                        // (when it precedes it) — never a lost entry,
                        // and never the group of later entries.
                        val grp = line.removePrefix("#EXTGRP:").trim()
                        if (grp.isNotEmpty()) {
                            val p = pending
                            if (p != null) {
                                if (p.attrs["group-title"].isNullOrBlank()) {
                                    pending = p.copy(attrs = p.attrs + ("group-title" to grp))
                                }
                            } else {
                                lastExtgrp = grp
                            }
                        }
                    }
                    line.startsWith("#EXTVLCOPT") -> {
                        noteDirective(line)
                    }
                    line.startsWith("#KODIPROP:") -> {
                        // P-049: manifest_type declares the stream
                        // type (hls / mpd) — captured for routing,
                        // never treated as a header.
                        val rest = line.removePrefix("#KODIPROP:")
                        val eq = rest.indexOf('=')
                        if (eq >= 0 &&
                            rest.substring(0, eq).trim() == "inputstream.adaptive.manifest_type"
                        ) {
                            val mt = rest.substring(eq + 1).trim().lowercase()
                            if (mt.isNotEmpty()) lastManifestType = mt
                        }
                        noteDirective(line)
                    }
                    line.startsWith("#EXTHTTP:") -> {
                        noteDirective(line)
                    }
                    line.startsWith("#") -> {
                        // Other directives (#EXT-X-…, comments, …):
                        // ignorable — they do NOT end a pending
                        // entry, the URL may still follow. Only a
                        // new #EXTINF / #EXTM3U (above) or the end
                        // of the file closes a pending entry.
                    }
                    else -> {
                        // A URL line: it belongs to the pending #EXTINF,
                        // or it is a bare URL (its own entry).
                        val p = pending
                        if (p != null) {
                            val title = titleFromExtinf(p.line)
                                .ifEmpty { p.attrs["tvg-name"] ?: "Sans titre" }
                            // P-003: headers, lowest priority first.
                            // EXTINF attributes < directive window
                            // (30 lines before + 5 after) < `|` URL.
                            val (cleanUrl, urlHeaders) = parseUrlHeaders(line)
                            val directiveHeaders = LinkedHashMap<String, String>()
                            for ((idx, dLine) in directiveWindow) {
                                if (idx < scanned - 30) continue
                                headersFromDirectiveLine(dLine, directiveHeaders)
                            }
                            // 5-after lookahead (Prysm): some
                            // providers put their directives AFTER
                            // the URL. Pull up to 5 lines, fold
                            // any directives in, then push the
                            // lines back for normal processing.
                            val after = ArrayList<String>(5)
                            repeat(5) { nextRaw()?.let { after += it } }
                            for (aLine in after) {
                                val t = aLine.trim().removePrefix("\uFEFF")
                                if (t.startsWith("#KODIPROP:") ||
                                    t.startsWith("#EXTVLCOPT") ||
                                    t.startsWith("#EXTHTTP:")
                                ) headersFromDirectiveLine(t, directiveHeaders)
                                pushback.addLast(aLine)
                            }
                            val headers = mergeHeaderTiers(
                                p.attrs, directiveHeaders, urlHeaders
                            )
                            yield(
                                toEntry(
                                    title, cleanUrl, p.attrs["tvg-logo"],
                                    p.attrs["group-title"], p.attrs["tvg-id"],
                                    p.manifestType, headers, p.attrs
                                )
                            )
                            pending = null
                        } else {
                            // Bare URL: split `|` headers FIRST, so
                            // the extension checks see the clean URL.
                            val (cleanUrl, urlHeaders) = parseUrlHeaders(line)
                            if (looksLikeMediaUrl(cleanUrl)) {
                                val title = titleFromUrl(cleanUrl)
                                yield(
                                    toEntry(
                                        title, cleanUrl, null, null, null,
                                        lastManifestType, urlHeaders, emptyMap()
                                    )
                                )
                                lastManifestType = null
                            }
                        }
                    }
                }
                raw = nextRaw()
            }
            if (pending != null) malformed++
            onProgress(scanned)
            outcome.malformed = malformed
            outcome.epgUrl = epgUrl
            outcome.sawExtm3u = sawExtm3u
            // A media playlist has no channel-like #EXTINF entries at
            // all: only then may the importer collapse the source to
            // one channel.
            outcome.mediaPlaylist = mediaPlaylist && !sawChannelExtinf
        }
        return EntryStream(seq, outcome)
    }

    private data class PendingExtinf(
        val attrs: Map<String, String>,
        val line: String,
        val manifestType: String? = null
    )

    private fun toEntry(
        title: String, url: String, logo: String?, group: String?, tvgId: String?,
        manifestType: String?, headers: Map<String, String> = emptyMap(),
        attrs: Map<String, String> = emptyMap()
    ): M3uEntry {
        // A blank group is no group: the importer falls back to
        // "Sans groupe", never to the list name.
        val cleanGroup = group?.ifBlank { null }
        val kind = classify(title, url, cleanGroup, attrs)
        val ep = if (kind == ContentKind.SERIES) parseEpisodeInfo(title) else null
        return M3uEntry(
            title = title, url = url, logo = logo, group = cleanGroup, tvgId = tvgId,
            kind = kind, seriesTitle = ep?.first, season = ep?.second,
            episode = ep?.third, manifestType = manifestType, headers = headers
        )
    }

    /**
     * Title of an #EXTINF line: text after the FIRST comma OUTSIDE
     * quotes. `#EXTINF:-1 tvg-name="A, B",Real Title` -> "Real Title"
     * (substringAfterLast(",") used to return " B").
     */
    private fun titleFromExtinf(line: String): String {
        val i = titleCommaIndex(line)
        return if (i < 0) "" else line.substring(i + 1).trim()
    }

    /**
     * Index of the first comma OUTSIDE quotes: the attributes end
     * here and the title begins.
     */
    private fun titleCommaIndex(line: String): Int {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) return i
        }
        return -1
    }

    /** Header of an #EXTINF line: the part before the title comma. */
    private fun headerBeforeTitle(line: String): String {
        val i = titleCommaIndex(line)
        return if (i < 0) line else line.substring(0, i)
    }

    /**
     * "Breaking Bad S01E01 - Pilot" -> ("Breaking Bad", 1, 1).
     * Also "Season 1 Episode 5" and "1x05"; up to 4 digits
     * ("S2019E05", "E1050"). No pattern -> (title, null, null)
     * — the importer then assigns season 1 + sequential episode
     * numbers per series, in list order (P-006 / D P-16).
     */
    fun parseEpisodeInfo(title: String): Triple<String, Int?, Int?> {
        val m = SERIES_EPISODE_FULL.find(title)
            ?: SERIES_SEASON_EPISODE_WORDS.find(title)
            ?: SERIES_X_PATTERN.find(title)
            ?: return Triple(title, null, null)
        val base = title.substring(0, m.range.first)
            .trim().removeSuffix("-").removeSuffix(":").trim()
            .ifEmpty { title }
        return Triple(
            base,
            m.groupValues[1].toIntOrNull(),
            m.groupValues[2].toIntOrNull()
        )
    }

    private fun looksLikeMediaUrl(line: String): Boolean {
        if (URL_LIKE.containsMatchIn(line)) return true
        // Bare path / file name: no spaces, no markup — an HTML
        // error page (or any junk line) must never become entries.
        if (line.contains(' ') || line.contains('<') || line.contains('>')) return false
        val beforeQuery = line.substringBefore('?')
        return VIDEO_EXT.containsMatchIn(beforeQuery) ||
            beforeQuery.endsWith(".m3u", ignoreCase = true) ||
            beforeQuery.endsWith(".m3u8", ignoreCase = true) ||
            beforeQuery.endsWith(".ts", ignoreCase = true) ||
            beforeQuery.contains("get.php", ignoreCase = true)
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

    /**
     * P-033 — classification, Lumora priority (5 levels):
     * explicit `tvg-type` > URL structure > group-title > scheme /
     * extension, with the conservative VOD check: `.ts`, `.m3u8`,
     * `.m4s`, `.mpd` are NEVER VOD evidence (a `.ts` URL is a live
     * transport stream).
     */
    private fun classify(
        title: String, url: String, group: String?, attrs: Map<String, String>
    ): ContentKind {
        val g = group?.lowercase().orEmpty()
        val u = url.lowercase().substringBefore('?')
        // 1 — explicit tvg-type.
        when (attrs["tvg-type"]?.lowercase()?.trim()) {
            "series", "serie" -> return ContentKind.SERIES
            "movie", "film", "vod" -> return ContentKind.FILM
            "live", "channel" -> return ContentKind.CHANNEL
        }
        // 2 — URL structure.
        when {
            u.contains("/series/") -> return ContentKind.SERIES
            u.contains("/movie/") || u.contains("/movies/") ||
                u.contains("/vod/") -> return ContentKind.FILM
            u.contains("/live/") -> return ContentKind.CHANNEL
        }
        // 3 — group-title (series first, then movies).
        if (SERIES_WORDS.any { g.contains(it) } || SERIES_EPISODE.containsMatchIn(title)) {
            return ContentKind.SERIES
        }
        if (FILM_WORDS.any { g.contains(it) }) {
            return ContentKind.FILM
        }
        // 4 — a VOD file extension on its own is a film — but NOT
        // .ts (live), and NOT .m3u8/.m4s/.mpd (stream manifests).
        if (VOD_EXT.containsMatchIn(u)) {
            return ContentKind.FILM
        }
        return ContentKind.CHANNEL
    }

    /**
     * Attributes of an #EXTINF header (P-006 — linear, no regex).
     * ONLY the header (before the title comma) is scanned — title
     * text after the comma is never attribute input (a long title
     * used to make the old regex scan quadratic and freeze the
     * import). Single linear pass: `key=value`, double- or
     * single-quoted value, or bare value up to whitespace / quote /
     * comma. Quoted values are collected first, then bare ones.
     * Keys are lower-cased and the first occurrence wins. A value
     * without a closing quote is taken to the end of the header.
     */
    private fun parseAttrs(header: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        // Quoted values first, then bare ones (old precedence).
        scanAttrs(header, out, quotedOnly = true)
        scanAttrs(header, out, quotedOnly = false)
        return out
    }

    /** One linear pass over [header], collecting either the quoted
     *  or the bare `key=value` pairs into [out] (first wins). */
    private fun scanAttrs(header: String, out: MutableMap<String, String>, quotedOnly: Boolean) {
        var i = 0
        val n = header.length
        while (i < n) {
            while (i < n && (header[i] == ' ' || header[i] == '\t')) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && isAttrKeyChar(header[i])) i++
            if (i == keyStart) {
                i++
                continue
            }
            val keyEnd = i
            if (i >= n || header[i] != '=') continue
            i++ // '='
            if (i >= n) break
            val q = header[i]
            val isQuoted = q == '"' || q == '\''
            if (isQuoted != quotedOnly) {
                // Wrong kind for this pass: skip the value.
                if (isQuoted) {
                    i++
                    while (i < n && header[i] != '"' && header[i] != '\'') i++
                    if (i < n) i++
                } else {
                    while (i < n && !isAttrValueEnd(header[i])) i++
                }
                continue
            }
            val value: String
            if (isQuoted) {
                i++
                val vStart = i
                while (i < n && header[i] != '"' && header[i] != '\'') i++
                value = header.substring(vStart, i)
                if (i < n) i++ // closing quote (either kind)
            } else {
                val vStart = i
                while (i < n && !isAttrValueEnd(header[i])) i++
                value = header.substring(vStart, i)
            }
            // A bare value must be non-empty; a quoted value may be
            // empty (`a=""`).
            if (isQuoted || value.isNotEmpty()) {
                out.putIfAbsent(header.substring(keyStart, keyEnd).lowercase(), value)
            }
        }
    }

    /** `[\w-]` exactly: ASCII letters / digits / '_' / '-'. */
    private fun isAttrKeyChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

    /** Ends a bare attribute value. */
    private fun isAttrValueEnd(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '"' || c == '\'' || c == ','

    // ------------------------------------------------------------------
    // P-003 — per-channel request headers (adapted from Prysm
    // `client/lib/m3u-parser.ts`, dereferencex, MIT License —
    // Copyright (c) dereferencex). Five sources, highest priority
    // last when merging:
    //   `#EXTINF` http-user-agent / http-referrer
    //   < `#KODIPROP:inputstream.adaptive.stream_headers` /
    //     `#EXTVLCOPT:http-*` / `#EXTHTTP:{JSON}`
    //   < VLC `|` URL syntax.
    // Search window (Prysm): 30 lines before the URL + 5 after.
    // Header names are normalised: user-agent → User-Agent,
    // referer/referrer → Referer, origin → Origin.
    // `#KODIPROP` license_type / license_key are DRM and are
    // deliberately NEVER read here (no DRM in Zeno Player).
    // ------------------------------------------------------------------

    /** `user-agent` → `User-Agent`, `referer` → `Referer`,
     *  `origin` → `Origin`; anything else stays as written. */
    fun normalizeHeaderName(name: String): String = when (name.lowercase()) {
        "user-agent" -> "User-Agent"
        "referer", "referrer" -> "Referer"
        "origin" -> "Origin"
        else -> name
    }

    /**
     * Headers carried by ONE directive line. `out` is filled in
     * document order — a later line wins on a repeated name, as
     * in Prysm. Values split on the FIRST `=` only, so `=` and
     * `:` inside a value survive. Non-directive lines add nothing.
     */
    internal fun headersFromDirectiveLine(line: String, out: MutableMap<String, String>) {
        when {
            line.startsWith("#KODIPROP:") -> {
                val rest = line.removePrefix("#KODIPROP:")
                val eq = rest.indexOf('=')
                if (eq < 0) return
                val key = rest.substring(0, eq).trim()
                val value = rest.substring(eq + 1).trim()
                // Only stream_headers carries request headers.
                if (key != "inputstream.adaptive.stream_headers") return
                // Format: key1=value1&key2=value2 — split each
                // pair on its FIRST `=` only.
                for (pair in value.split('&')) {
                    val peq = pair.indexOf('=')
                    if (peq < 0) continue
                    val hk = pair.substring(0, peq).trim()
                    val hv = pair.substring(peq + 1).trim()
                    if (hk.isNotEmpty() && hv.isNotEmpty()) {
                        out[normalizeHeaderName(hk)] = hv
                    }
                }
            }
            line.startsWith("#EXTVLCOPT:http-user-agent=") -> {
                val v = line.removePrefix("#EXTVLCOPT:http-user-agent=").trim()
                if (v.isNotEmpty()) out["User-Agent"] = v
            }
            line.startsWith("#EXTVLCOPT:http-referrer=") -> {
                val v = line.removePrefix("#EXTVLCOPT:http-referrer=").trim()
                if (v.isNotEmpty()) out["Referer"] = v
            }
            line.startsWith("#EXTVLCOPT:http-origin=") -> {
                val v = line.removePrefix("#EXTVLCOPT:http-origin=").trim()
                if (v.isNotEmpty()) out["Origin"] = v
            }
            line.startsWith("#EXTHTTP:") -> {
                val json = line.removePrefix("#EXTHTTP:").trim()
                for ((k, v) in parseFlatJsonObject(json)) {
                    if (v.isNotEmpty()) out[normalizeHeaderName(k)] = v
                }
            }
        }
    }

    /**
     * VLC `|` URL syntax: `http://…|User-Agent:foo|Referer:bar`
     * → clean URL + headers. Split on the FIRST `|`; each part
     * splits on the FIRST `:`.
     */
    fun parseUrlHeaders(url: String): Pair<String, Map<String, String>> {
        val pipe = url.indexOf('|')
        if (pipe < 0) return url to emptyMap()
        val headers = LinkedHashMap<String, String>()
        for (entry in url.substring(pipe + 1).split('|')) {
            val colon = entry.indexOf(':')
            if (colon < 0) continue
            val name = entry.substring(0, colon).trim()
            val value = entry.substring(colon + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                headers[normalizeHeaderName(name)] = value
            }
        }
        return url.substring(0, pipe) to headers
    }

    /** Merge the three tiers: EXTINF < directives < `|` URL. */
    internal fun mergeHeaderTiers(
        extinfAttrs: Map<String, String>,
        directiveHeaders: Map<String, String>,
        urlHeaders: Map<String, String>
    ): Map<String, String> {
        if (extinfAttrs.isEmpty() && directiveHeaders.isEmpty() &&
            urlHeaders.isEmpty()
        ) return emptyMap()
        val out = LinkedHashMap<String, String>()
        extinfAttrs["http-user-agent"]?.takeIf { it.isNotEmpty() }?.let {
            out["User-Agent"] = it
        }
        extinfAttrs["http-referrer"]?.takeIf { it.isNotEmpty() }?.let {
            out["Referer"] = it
        }
        out.putAll(directiveHeaders)
        out.putAll(urlHeaders)
        return out
    }

    /**
     * Minimal flat-JSON object parser (`{"k":"v",…}`) for
     * `#EXTHTTP:` — string values only, linear, no regex, no
     * dependency. Malformed input yields a partial map, never a throw.
     */
    internal fun parseFlatJsonObject(json: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        val n = json.length
        fun skipWs() {
            while (i < n && json[i].isWhitespace()) i++
        }
        fun parseString(): String? {
            if (i >= n || json[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = json[i]
                if (c == '\\' && i + 1 < n) {
                    when (val e = json[i + 1]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'u' -> {
                            if (i + 5 < n) {
                                json.substring(i + 2, i + 6)
                                    .toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                i += 4
                            }
                        }
                        else -> sb.append(e)
                    }
                    i += 2
                } else if (c == '"') {
                    i++
                    return sb.toString()
                } else {
                    sb.append(c)
                    i++
                }
            }
            return null
        }
        skipWs()
        if (i >= n || json[i] != '{') return out
        i++
        while (true) {
            skipWs()
            if (i >= n) break
            if (json[i] == '}') break
            val key = parseString() ?: break
            skipWs()
            if (i >= n || json[i] != ':') break
            i++
            skipWs()
            val value = parseString() ?: break
            out[key] = value
            skipWs()
            if (i < n && json[i] == ',') {
                i++
                continue
            }
            if (i < n && json[i] == '}') break
            break
        }
        return out
    }

    /** Encode headers as one flat JSON object string for Room. */
    internal fun encodeHeaders(headers: Map<String, String>): String {
        if (headers.isEmpty()) return ""
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in headers) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(jsonEscape(k)).append("\":\"")
                .append(jsonEscape(v)).append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    /** Decode [encodeHeaders] output; garbage → empty map. */
    internal fun decodeHeaders(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            parseFlatJsonObject(json)
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun jsonEscape(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }
}
