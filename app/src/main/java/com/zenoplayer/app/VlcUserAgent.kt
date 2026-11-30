package com.zenoplayer.app

/**
 * VLC User-Agent — the network identity of EVERY HTTP request the
 * app makes (user decision 2026-11-29).
 *
 * ALL HTTP requests carry VLC's User-Agent, so servers, playlists
 * and streams that accept VLC accept Zeno Player:
 *  - ExoPlayer's HTTP data source (its userAgent),
 *  - the app's own HTTP client (m3u/m3u8 lists, XMLTV EPG,
 *    Stalker, subtitles, TMDb, updater, error reports, LAN/WebDAV,
 *    self-test probes) — via the OkHttp interceptor below,
 *  - the VLC engine keeps libVLC's own default VLC User-Agent
 *    (never overridden to anything else).
 *
 * The string is the bundled libVLC version's own UA:
 * "VLC/<version> LibVLC/<version>". The version is derived from
 * the bundled libVLC at runtime (LibVLC.version(), the native
 * libvlc_get_version), so both engines present the identical
 * string; if the native library is not loaded yet, the fallback
 * is the version verified in the bundled libvlc-all 3.7.8 AAR's
 * libvlc.so ("VLC/3.0.25 LibVLC/3.0.25").
 *
 * This is a network-identification setting ONLY: the app's name,
 * launcher label, icon and package (com.zenoplayer.app) stay
 * Zeno Player — nothing else about the app's identity changes.
 */
object VlcUserAgent {

    /** Bundled libVLC version (libvlc-all 3.7.8), verified in its .so. */
    const val FALLBACK_VERSION = "3.0.25"

    /** The bundled libVLC's own version at runtime, or the fallback. */
    val version: String by lazy {
        val runtime = runCatching {
            org.videolan.libvlc.LibVLC.version()
        }.getOrNull()?.trim()?.substringBefore(' ')
            ?.takeIf { it.matches(Regex("\\d+\\.\\d+\\.\\d+.*")) }
            ?.substringBefore('-')
        runtime?.takeIf { it.isNotBlank() } ?: FALLBACK_VERSION
    }

    /** "VLC/<version> LibVLC/<version>" — identical for both engines. */
    val value: String get() = "VLC/$version LibVLC/$version"

    /**
     * P-021 — alternate User-Agent for the one-shot 401/403 retry:
     * a plain desktop/mobile browser string. Some providers refuse
     * the VLC UA on their manifest but accept a browser UA; the
     * retry happens ONCE per request, inside the engine, before
     * the coordinator ever sees the error.
     */
    const val FALLBACK_BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /**
     * OkHttp interceptor: stamps the VLC User-Agent on every request
     * that does not already carry one.
     *
     * Per-channel override (P3/P4, clarification 2026-11-30 17:01):
     * when a playlist channel requests its OWN User-Agent through
     * its headers, that UA is set on the request itself (HlsProbe,
     * ExoEngine's OkHttpDataSource) and the interceptor MUST leave
     * it alone — the old unconditional `.header("User-Agent", value)`
     * silently REPLACED the channel UA with the VLC UA on every
     * request, so a channel that requires its own UA (e.g. Chrome)
     * failed in ExoPlayer AND in the HLS probe, while VLC (which
     * sets :http-user-agent directly) worked. The default stays
     * VLC (rule 12-ب) — an override exists only when the channel
     * asked for it.
     */
    fun userAgentInterceptor(): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
        val request = chain.request()
        if (request.header("User-Agent") == null) {
            chain.proceed(
                request.newBuilder().header("User-Agent", value).build()
            )
        } else {
            chain.proceed(request)
        }
    }
}
