package com.zenoplayer.app.data

import java.io.BufferedReader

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
 */
object M3uParser {

    data class M3uEntry(
        val title: String,
        val url: String,
        val logo: String?,
        val group: String?,
        val tvgId: String?,
        val kind: ContentKind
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

    /** Streaming parse: reads line by line, reports progress. */
    fun parse(reader: BufferedReader, onProgress: (scanned: Int) -> Unit = {}): ParseResult {
        val entries = mutableListOf<M3uEntry>()
        var malformed = 0
        var epgUrl: String? = null
        var scanned = 0
        var pending: PendingExtinf? = null

        reader.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                scanned++
                if (scanned % 200 == 0) onProgress(scanned)
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXTM3U") -> {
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
                    line.startsWith("#") -> {
                        // Other directives (#EXTGRP, #EXTVLCOPT, …): a
                        // pending #EXTINF with no URL yet is malformed.
                        if (pending != null) { malformed++; pending = null }
                    }
                    else -> {
                        // A URL line: it belongs to the pending #EXTINF,
                        // or it is a bare URL (its own entry).
                        val p = pending
                        if (p != null) {
                            val title = p.line.substringAfterLast(",", "").trim()
                                .ifEmpty { p.attrs["tvg-name"] ?: "Sans titre" }
                            entries += M3uEntry(
                                title = title,
                                url = line,
                                logo = p.attrs["tvg-logo"],
                                group = p.attrs["group-title"],
                                tvgId = p.attrs["tvg-id"],
                                kind = classify(title, line, p.attrs["group-title"])
                            )
                            pending = null
                        } else if (looksLikeMediaUrl(line)) {
                            val title = titleFromUrl(line)
                            entries += M3uEntry(
                                title = title,
                                url = line,
                                logo = null,
                                group = null,
                                tvgId = null,
                                kind = classify(title, line, null)
                            )
                        }
                    }
                }
            }
        }
        if (pending != null) malformed++
        onProgress(scanned)
        return ParseResult(entries, malformed, epgUrl)
    }

    private data class PendingExtinf(val attrs: Map<String, String>, val line: String)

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
    fun parse(text: String): List<M3uEntry> =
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

    /** An m3u8 URL that is a channel list vs a single HLS video (§12:26). */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return u.endsWith(".m3u") || u.endsWith(".m3u8") && url.contains("list", ignoreCase = true)
    }
}
