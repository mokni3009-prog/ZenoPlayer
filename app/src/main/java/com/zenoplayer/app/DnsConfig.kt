package com.zenoplayer.app

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Configurable DNS (plan rule 12-ج, user decision 2026-11-29).
 *
 * Two providers: Cloudflare (1.1.1.1 / 1.0.0.1, DEFAULT) and
 * Google (8.8.8.8 / 8.8.4.4). The user switches between them in
 * Settings ("DNS"); the choice persists and applies to the next
 * request without a restart.
 *
 * STRICT RULE (user's own words): the app NEVER uses the network's
 * default DNS (the DNS of the user's internet connection) for its
 * own requests. It ALWAYS uses the selected DNS. Resolution is
 * done over HTTPS (DNS-over-HTTPS, DoH) to the selected provider:
 *  - the DoH server's own hostname is resolved from HARDCODED IPs
 *    (bootstrap DNS below) — never from the system resolver;
 *  - if the selected provider cannot resolve, the OTHER approved
 *    provider is tried (Google if Cloudflare fails, and vice versa)
 *    — never the network DNS;
 *  - if BOTH providers fail, lookup() throws UnknownHostException
 *    with an honest message (the caller shows an honest error).
 *
 * Scope: the app's own HTTP client (m3u/m3u8 lists, EPG, Stalker,
 * subtitles, TMDb, updater, error reports, LAN/WebDAV, self-test)
 * and ExoPlayer's HTTP data source (via OkHttpDataSource + this
 * Dns). HONEST LIMIT: the VLC engine resolves hostnames through
 * the system DNS (libVLC has no app-level DNS override) — the
 * selected DNS does not change the VLC engine's resolution.
 * ExoPlayer stays the default engine, so the selected DNS covers
 * the normal playback path and VLC is fallback-only.
 */
object DnsConfig {

    enum class Provider(
        val key: String,
        val label: String,
        val dohHost: String,
        val dohUrl: String,
        val ips: List<String>
    ) {
        CLOUDFLARE(
            "cloudflare", "Cloudflare",
            "cloudflare-dns.com", "https://cloudflare-dns.com/dns-query",
            listOf("1.1.1.1", "1.0.0.1")
        ),
        GOOGLE(
            "google", "Google",
            "dns.google", "https://dns.google/dns-query",
            listOf("8.8.8.8", "8.8.4.4")
        );

        companion object {
            fun fromKey(key: String): Provider =
                values().firstOrNull { it.key == key } ?: CLOUDFLARE
        }
    }

    /** The provider currently selected in Settings (default Cloudflare). */
    fun selectedProvider(): Provider = Provider.fromKey(Prefs.dnsProvider)

    /** The provider that answered the last successful lookup (self-test). */
    @Volatile
    var lastAnsweringProvider: Provider? = null
        private set

    /**
     * Bootstrap DNS: resolves ONLY the DoH server's hostname, to its
     * hardcoded IPs. Any other hostname throws — the system/network
     * resolver is never consulted, not even to bootstrap DoH.
     */
    private class BootstrapDns(private val provider: Provider) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!hostname.equals(provider.dohHost, ignoreCase = true)) {
                throw UnknownHostException(
                    "DNS : résolution système interdite ($hostname)"
                )
            }
            return provider.ips.map { ip ->
                val bytes = ip.split('.').map { it.toInt().toByte() }.toByteArray()
                InetAddress.getByAddress(hostname, bytes)
            }
        }
    }

    /** One DoH client per provider, built once and reused. */
    private val dohByProvider: Map<Provider, DnsOverHttps> by lazy {
        Provider.values().associateWith { provider ->
            val bootstrapClient = OkHttpClient.Builder()
                .dns(BootstrapDns(provider))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url(provider.dohUrl.toHttpUrl())
                .build()
        }
    }

    /**
     * The DNS every HTTP client in the app uses. Reads the selected
     * provider from Prefs on EVERY lookup, so a switch in Settings
     * applies to the next request without a restart (plan 12-ج
     * acceptance). Tries the selected provider first, then the other
     * approved provider. NEVER the system/network DNS.
     *
     * P-077: a 5-minute TTL cache sits in front of DoH — a channel
     * zap that re-resolves the same host does not pay a DoH round
     * trip every time. The cache is in-memory only (a restart
     * clears it) and keyed by hostname + provider.
     *
     * DECISION (v1.0.2, rule 12-ج exception): a LITERAL IP address
     * (`http://192.168.1.10:8080/...`) needs no DNS lookup at all —
     * it bypasses DoH entirely and is returned directly. This is
     * not a system-DNS fallback: no resolver is consulted, the
     * address IS the answer. Hostnames always go through DoH.
     */
    val currentDns: Dns = object : Dns {
        private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()

        override fun lookup(hostname: String): List<InetAddress> {
            // Literal IP: no lookup needed — bypass DoH (decision).
            parseLiteralIp(hostname)?.let { return listOf(it) }
            val selected = selectedProvider()
            // P-077: 5-minute TTL cache (hostname + provider).
            val cacheKey = "${selected.key}:$hostname"
            val cached = cache[cacheKey]
            if (cached != null &&
                System.currentTimeMillis() - cached.second < DNS_CACHE_TTL_MS
            ) {
                return cached.first
            }
            val ordered = listOf(selected) + Provider.values().filter { it != selected }
            var lastError: Exception? = null
            for (provider in ordered) {
                try {
                    val addresses = dohByProvider.getValue(provider).lookup(hostname)
                    if (addresses.isNotEmpty()) {
                        lastAnsweringProvider = provider
                        cache[cacheKey] =
                            addresses to System.currentTimeMillis()
                        return addresses
                    }
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw UnknownHostException(
                "DNS : les deux fournisseurs (Cloudflare et Google) " +
                    "n'ont pas répondu pour $hostname — vérifiez la connexion. " +
                    "Cause : ${lastError?.message}"
            )
        }
    }

    /** P-077: DoH answer TTL (5 minutes). */
    const val DNS_CACHE_TTL_MS = 5 * 60 * 1000L

    /** Parses a literal IPv4/IPv6 address, or null for hostnames.
     *  Uses only string checks + InetAddress.getByAddress — never
     *  the system resolver. */
    fun parseLiteralIp(hostname: String): InetAddress? {
        val host = hostname.trim().removeSurrounding("[", "]")
        val isV4 = host.split('.').let { parts ->
            parts.size == 4 && parts.all { p ->
                p.isNotEmpty() && p.all { it.isDigit() } &&
                    p.toIntOrNull()?.let { it in 0..255 } == true
            }
        }
        val isV6 = host.contains(':') && host.all {
            it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':'
        } && host.count { it == ':' } >= 2
        if (!isV4 && !isV6) return null
        return try {
            if (isV4) {
                val bytes = host.split('.').map { it.toInt().toByte() }.toByteArray()
                InetAddress.getByAddress(host, bytes)
            } else {
                InetAddress.getByName(host)
            }
        } catch (_: Exception) {
            null
        }
    }
}
