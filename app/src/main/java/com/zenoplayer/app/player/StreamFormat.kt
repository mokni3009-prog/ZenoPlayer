package com.zenoplayer.app.player

/**
 * Stream format rung (P-018 — format ladder). The format is a
 * routing decision, not the manifest type: the same URL can be
 * tried as HLS and as raw TS. The ladder is ordered by preference:
 * EXO_HLS → EXO_TS → VLC_HLS → VLC_TS, each rung once.
 */
enum class StreamFormat {
    HLS, TS, OTHER;

    /** MIME the engine should force for this rung. */
    fun forcedMime(): String? = when (this) {
        HLS -> StreamMime.HLS_MIME
        TS -> StreamMime.TS_MIME
        OTHER -> null
    }

    companion object {
        /** The ladder for a ladder-eligible item, starting at [first]. */
        fun ladderFor(firstEngine: EngineId, firstFormat: StreamFormat): List<Pair<EngineId, StreamFormat>> {
            val full = listOf(
                EngineId.EXO to HLS,
                EngineId.EXO to TS,
                EngineId.VLC to HLS,
                EngineId.VLC to TS
            )
            val start = full.indexOf(firstEngine to firstFormat)
            return if (start < 0) full else full.subList(start, full.size)
        }
    }
}
