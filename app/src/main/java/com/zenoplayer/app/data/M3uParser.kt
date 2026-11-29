package com.zenoplayer.app.data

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

    private val SERIES_EPISODE = Regex("(?i)s\\d{1,2}e\\d{1,3}")
    private val VIDEO_EXT = Regex("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|ts)$")
    private val SERIES_WORDS = listOf("série", "series", "مسلسل", "serie", "season")
    private val FILM_WORDS = listOf("film", "movie", "cinéma", "cinema", "vod", "فيلم")

    fun parse(text: String): List<M3uEntry> {
        val entries = mutableListOf<M3uEntry>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXTINF:")) {
                val attrs = parseAttrs(line)
                val title = line.substringAfterLast(",", "").trim()
                    .ifEmpty { attrs["tvg-name"] ?: "Sans titre" }
                val url = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (url.isNotEmpty() && !url.startsWith("#")) {
                    entries += M3uEntry(
                        title = title,
                        url = url,
                        logo = attrs["tvg-logo"],
                        group = attrs["group-title"],
                        tvgId = attrs["tvg-id"],
                        kind = classify(title, url, attrs["group-title"])
                    )
                    i++
                }
            }
            i++
        }
        return entries
    }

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
