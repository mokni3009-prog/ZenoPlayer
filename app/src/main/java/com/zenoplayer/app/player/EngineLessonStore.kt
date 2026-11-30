package com.zenoplayer.app.player

/**
 * P-019 — per-item engine lessons (session-scoped, in-memory).
 *
 * When an item plays successfully, the (engine, format) that worked
 * is remembered under a STABLE key — the URL's host + path, no
 * query string, lower-cased — so a re-tune of the same channel
 * starts on the engine that worked last time instead of re-trying
 * the whole ladder. The key is stable across reimports (the URL is
 * the identity, not the database row id).
 *
 * Only SUCCESS writes a lesson (P-050): a rejection (458/429/403)
 * is never format evidence, so a failure never records — or erases —
 * a lesson. A failed item keeps its old lesson; the ladder still
 * advances forward from it, so a stale lesson costs at most one
 * rung, never a GiveUp.
 *
 * Cap 512 entries (LRU, access-ordered): a session that zaps
 * through hundreds of channels does not grow this without bound.
 * The lifetime (session vs persistent) is still an open decision
 * with the coach (MASTER §5 #2) — session-scoped for now.
 */
class EngineLessonStore(private val maxEntries: Int = 512) {

    data class Lesson(val engine: EngineId, val format: StreamFormat)

    private val map = object : LinkedHashMap<String, Lesson>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lesson>?): Boolean {
            return size > maxEntries
        }
    }

    fun get(key: String): Lesson? = map[key]

    fun put(key: String, lesson: Lesson) {
        map[key] = lesson
    }

    fun clear() {
        map.clear()
    }

    companion object {
        /**
         * Stable lesson key for a URI: host + path, no query, no
         * fragment, lower-cased. File URLs use the path only.
         * A URL that cannot be parsed falls back to the raw URI,
         * lower-cased — still stable for the same input.
         */
        fun keyFor(uri: String): String {
            return try {
                val noFrag = uri.substringBefore('#')
                val noQuery = noFrag.substringBefore('?')
                val noScheme = noQuery.substringAfter("://", noQuery)
                // Drop userinfo (never part of the identity).
                val noUserinfo = noScheme.substringAfter('@', noScheme)
                noUserinfo.lowercase()
            } catch (_: Exception) {
                uri.lowercase()
            }
        }
    }
}
