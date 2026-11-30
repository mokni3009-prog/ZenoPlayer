package com.zenoplayer.app.report

/**
 * Strict scrubber for crash / error reports (BUILD_SPEC §10, rule 12-d).
 *
 * HARD RULE (coach decision 2026-11-29): NO user data ever leaves the
 * device — not in any field of any report. That means, in particular:
 *  - no m3u / m3u8 URLs (whole or partial — host, path, parameters),
 *  - no MAC addresses,
 *  - no subscription / playlist / profile names,
 *  - no local m3u file names or paths,
 *  - no Xtream credentials (URL / port / user / pass),
 *  - no channel / movie / series names from the user's lists,
 *  - no URL, address or source identifier of ANY kind, in ANY field
 *    (error message, stack trace, playback context, file name).
 *
 * Two layers, both mandatory:
 *  1. [scrub] redacts every match (URL, MAC, IP, file path, credential
 *     parameter, m3u token, bare domain, e-mail, Xtream path segments)
 *     with "[redacted]".
 *  2. [isClean] re-scans the scrubbed text: if ANY user-data pattern
 *     is still present, the report is REJECTED and never sent
 *     ([scrubAndVerify] returns null). A report that cannot be cleaned
 *     is dropped — the local log file keeps the full trace on the
 *     device, so nothing is lost for on-device debugging.
 *
 * HONEST LIMIT (2026-11-30): a regex cannot recognise an arbitrary
 * playlist / channel / movie name ("My Playlist") — no pattern
 * matches it. That kind of user text is kept out AT THE SOURCE:
 * report builders ([ErrorReporter.buildPayload]) only ever put
 * platform exception types/messages and technical extras in a
 * payload, never a playlist, channel, title or file name. The
 * scrubber is the second line of defence for everything that CAN
 * be recognised by pattern; it is not a licence to put user text
 * in a report.
 *
 * What MAY be sent (only): generic technical information — app
 * version, device model, Android version, exception type and the
 * scrubbed stack trace.
 *
 * Hosts that are the app's own infrastructure (the crash-reporter
 * worker, the GitHub API, the DNS-over-HTTPS providers) or the test
 * host example.com are allow-listed: they carry no user data and
 * redacting them would only hide which of OUR servers failed. The
 * app's own package (com.zenoplayer.app) is allow-listed too, so stack
 * traces stay readable.
 */
object CrashScrubber {

    private const val REDACTED = "[redacted]"

    /** Our own hosts / test hosts — no user data, keep them readable. */
    private val ALLOWLIST_HOSTS = listOf(
        "com.zenoplayer.app",
        "zeno-crash-reporter.streammaster.workers.dev",
        "api.github.com",
        "cloudflare-dns.com",
        "dns.google",
        "example.com"
    )

    private val TLD = "(?:com|net|org|dev|tv|io|me|app|xyz|live|stream|online|site|club|top|info|biz|pro|cc|co|fr|de|uk|us|ru|eu|nl|ca|au|in|br)"

    /** Any URL with a scheme (http, rtsp, file, content, …). */
    private val URL = Regex(
        "(?i)\\b(?:https?|rtsp|rtsps|rtmp|rtmps|mms|mmsh|ftp|sftp|file|content|smb|nfs|webdav|dav)://[^\\s\"'<>]+"
    )

    /** Bare domain (host without a scheme), e.g. playlist.example.net:8080/x.
     *  Swallows an optional :port and /path too, so a bare host never
     *  leaves ":8080/live/user/pass/123.ts" behind (2026-11-30: that
     *  remainder used to survive and leak credentials-as-path).
     *  The "(?!\\.[A-Za-z])" guard keeps Java/Kotlin package prefixes
     *  readable: "com.zenoplayer.app.ui.MainActivity", "java.net.URL"
     *  and "org.json.JSONObject" are NOT domains (2026-11-30: the old
     *  pattern redacted them to "[redacted].ui.LiveTvActivity"). */
    private val BARE_DOMAIN = Regex(
        "(?<![\\w.])[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.$TLD\\b(?!\\.[A-Za-z])(?::\\d+)?(?:/[^\\s\"'<>]*)?"
    )

    /** MAC address, colon or dash separated. */
    private val MAC = Regex(
        "(?i)\\b(?:[0-9A-F]{2}[:-]){5}[0-9A-F]{2}\\b"
    )

    /** MAC address without separators (12 hex chars, e.g. A1B2C3D4E5F6).
     *  A longer hex run (commit hash, "0x…" address) has no word
     *  boundary inside it, so it does not match — only a standalone
     *  12-hex word is redacted. */
    private val MAC_FLAT = Regex(
        "(?i)\\b[0-9A-F]{12}\\b"
    )

    /** E-mail address. */
    private val EMAIL = Regex(
        "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b"
    )

    /** Xtream-style credential path segments without a host, e.g.
     *  "/live/user/pass/123.ts" (the host itself is caught by [URL]
     *  or [BARE_DOMAIN]; this catches the host-less remainder). */
    private val XTREAM_PATH = Regex(
        "(?i)/(live|movie|series|timeshift)/[^\\s\"'<>]+"
    )

    /** IPv4 address. */
    private val IPV4 = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")

    /** IPv6 address (full or ::-compressed). Times like 12:34:56 do
     *  NOT match: the full form needs 8 groups, the compressed form
     *  needs "::". */
    private val IPV6 = Regex(
        "(?i)\\b(?:(?:[0-9A-F]{1,4}:){7}[0-9A-F]{1,4}|[0-9A-F]{1,4}(?::[0-9A-F]{1,4})*::(?:[0-9A-F]{1,4}:)*[0-9A-F]{1,4})\\b"
    )

    /** On-device / shared-storage file paths. */
    private val FILE_PATH = Regex(
        "(?i)(?:/storage/[^\\s\"'<>]*|/sdcard/[^\\s\"'<>]*|/data/[^\\s\"'<>]*|/emulated/[^\\s\"'<>]*|[A-Za-z]:\\\\[^\\s\"'<>]*)"
    )

    /** Any token ending in .m3u / .m3u8 (even without a scheme). */
    private val M3U_TOKEN = Regex("(?i)\\b\\S+\\.m3u8?\\b")

    /** Credential query parameters (Xtream-style login, tokens, keys).
     *  The leading "\\b" matters: without it "pass=" also matched
     *  inside "bypass=" and "code=" inside "errorCode=" (2026-11-30).
     *  Extra keys (auth/session/sid/pin/secret/bearer/device-id/mac
     *  and *-token forms) — any of them can carry user data. */
    private val CREDENTIAL_PARAM = Regex(
        "(?i)\\b(username|password|user|pass|passwd|token|api[_-]?key|access[_-]?key|api[_-]?token|access[_-]?token|refresh[_-]?token|auth|session|sid|pin|secret|bearer|device[_-]?id|mac)=[^&\\s\"'<>]*"
    )

    /** The scrub patterns, in application order. E-mail runs before
     *  the bare-domain pass (otherwise "user@mail.com" would leave
     *  "user@[redacted]"); the bare-domain pass runs before the
     *  Xtream-path pass so "host:port/live/user/pass/x.ts" becomes
     *  ONE "[redacted]" instead of two. */
    private val PATTERNS = listOf(
        URL, M3U_TOKEN, MAC, MAC_FLAT, IPV4, IPV6, FILE_PATH,
        CREDENTIAL_PARAM, EMAIL, BARE_DOMAIN, XTREAM_PATH
    )

    /** True if the raw text contains ANY user-data pattern. */
    fun containsUserData(text: String): Boolean {
        if (text.isEmpty()) return false
        val unprotected = protectAllowlisted(text).first
        return PATTERNS.any { it.containsMatchIn(unprotected) }
    }

    /** True if the text is free of every user-data pattern. */
    fun isClean(text: String): Boolean = !containsUserData(text)

    /** Redact every user-data pattern in [text]. Never throws. */
    fun scrub(text: String): String {
        if (text.isEmpty()) return text
        return try {
            val (protected, placeholders) = protectAllowlisted(text)
            var out = protected
            for (pattern in PATTERNS) {
                out = pattern.replace(out, REDACTED)
            }
            restoreAllowlisted(out, placeholders)
        } catch (_: Exception) {
            // If scrubbing itself fails, the safe answer is "not clean":
            // callers treat a null from scrubAndVerify as "drop it".
            REDACTED
        }
    }

    /**
     * Scrub [text] and verify the result. Returns the scrubbed text,
     * or null when the text still contains user data after scrubbing —
     * the caller must then DROP the report (never send it).
     */
    fun scrubAndVerify(text: String): String? {
        val scrubbed = scrub(text)
        return if (isClean(scrubbed)) scrubbed else null
    }

    /**
     * Scrub a whole report payload (message + stack + extra values).
     * Returns null when ANY field cannot be cleaned — the whole report
     * is rejected, not partially sent.
     */
    fun scrubReport(
        message: String,
        stackTrace: String?,
        extra: Map<String, String>
    ): Triple<String, String, Map<String, String>>? {
        val cleanMessage = scrubAndVerify(message) ?: return null
        val cleanStack = if (stackTrace == null) "" else scrubAndVerify(stackTrace) ?: return null
        val cleanExtra = mutableMapOf<String, String>()
        for ((key, value) in extra) {
            val cleanKey = scrubAndVerify(key) ?: return null
            val cleanValue = scrubAndVerify(value) ?: return null
            cleanExtra[cleanKey] = cleanValue
        }
        return Triple(cleanMessage, cleanStack, cleanExtra)
    }

    // --- Allow-list protection (placeholders survive the regex pass) ---

    private fun protectAllowlisted(text: String): Pair<String, List<String>> {
        var out = text
        val placeholders = mutableListOf<String>()
        for (host in ALLOWLIST_HOSTS) {
            // Whole-host match only (not preceded/followed by a word
            // character or a dot): "example.com" must stay protected
            // when it stands alone, but must NOT shield a longer
            // user host such as "playlist.example.com".
            val wholeHost = Regex("(?<![\\w.])${Regex.escape(host)}(?![\\w.])")
            if (wholeHost.containsMatchIn(out)) {
                val placeholder = "\u0001${placeholders.size}\u0001"
                placeholders += host
                out = wholeHost.replace(out, placeholder)
            }
        }
        return out to placeholders
    }

    private fun restoreAllowlisted(text: String, placeholders: List<String>): String {
        var out = text
        placeholders.forEachIndexed { index, host ->
            out = out.replace("\u0001$index\u0001", host)
        }
        return out
    }
}
