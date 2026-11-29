package com.zenoplayer.app.player

/**
 * Auto intro/outro skip (prototype §8.6 — exact rule).
 *
 * Markers come from (1) file chapters — FIRST chapter = intro, LAST
 * chapter = outro (requires >= 3 chapters); else (2) intro/outro
 * markers supplied by the source (list/portal). If neither exists:
 * no skip at all, playback is normal.
 *
 * The rule was approved by the coach with the honest note that without
 * markers the player cannot guess where an intro/outro starts or ends.
 */
object SkipManager {

    data class SkipPoints(
        val introEndMs: Long?,
        val outroStartMs: Long?,
        val fromChapters: Boolean
    )

    fun computeSkip(source: PlaySource): SkipPoints {
        val chapters = source.chapters
        if (chapters.size >= 3) {
            // First chapter = intro (its end is the 2nd chapter's start),
            // last chapter = outro (its start).
            val introEnd = chapters[1].startMs
            val outroStart = chapters.last().startMs
            return SkipPoints(introEnd, outroStart, fromChapters = true)
        }
        if (source.introEndMs != null || source.outroStartMs != null) {
            return SkipPoints(source.introEndMs, source.outroStartMs, fromChapters = false)
        }
        return SkipPoints(null, null, fromChapters = false)
    }

    /** True when the current position is inside the intro zone. */
    fun inIntro(positionMs: Long, skip: SkipPoints): Boolean =
        skip.introEndMs != null && positionMs < skip.introEndMs

    /** True when the current position reached the outro zone. */
    fun inOutro(positionMs: Long, skip: SkipPoints): Boolean =
        skip.outroStartMs != null && positionMs >= skip.outroStartMs
}
