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

    /** OkHttp interceptor: stamps the VLC User-Agent on every request. */
    fun userAgentInterceptor(): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
        val request = chain.request().newBuilder()
            .header("User-Agent", value)
            .build()
        chain.proceed(request)
    }
}
