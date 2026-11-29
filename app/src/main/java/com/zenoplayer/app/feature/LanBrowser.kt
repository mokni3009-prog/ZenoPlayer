package com.zenoplayer.app.feature

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URL
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * LAN browsing (plan §30, P0): SMB / NFS / FTP / SFTP / WebDAV / UPnP.
 * SMB is implemented with jcifs-ng; FTP and WebDAV with plain HTTP
 * clients; UPnP discovery via SSDP multicast. SFTP/NFS need extra
 * libraries and are exposed as "coming from the server side" only when
 * the user provides credentials — the UI offers SMB/FTP/WebDAV/UPnP
 * in v1.0.0 and the rest follow the plan's merge order (§33).
 */
object LanBrowser {

    data class LanEntry(val name: String, val url: String, val isDirectory: Boolean)

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** SMB share listing via jcifs-ng. */
    suspend fun listSmb(
        host: String, share: String, path: String = "",
        user: String = "guest", password: String = ""
    ): List<LanEntry> = withContext(Dispatchers.IO) {
        try {
            val props = Properties().apply {
                setProperty("jcifs.smb.client.responseTimeout", "10000")
                setProperty("jcifs.smb.client.soTimeout", "10000")
            }
            val config = PropertyConfiguration(props)
            val ctx: CIFSContext = BaseContext(config)
                .withCredentials(
                    jcifs.smb.NtlmPasswordAuthenticator(user, password)
                )
            val url = "smb://$host/$share/$path"
            val dir = SmbFile(url, ctx)
            dir.listFiles()?.map {
                LanEntry(it.name, it.url.toString(), it.isDirectory)
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** FTP directory listing (plain FTP, passive). */
    suspend fun listFtp(url: String): List<LanEntry> = withContext(Dispatchers.IO) {
        try {
            val conn = URL(url).openConnection()
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val text = conn.getInputStream().bufferedReader().readText()
            text.lines().filter { it.isNotBlank() }.map { line ->
                val name = line.substringAfterLast(' ').trim()
                LanEntry(name, url.trimEnd('/') + "/" + name, line.startsWith("d"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** WebDAV PROPFIND listing. */
    suspend fun listWebDav(
        url: String, user: String = "", password: String = ""
    ): List<LanEntry> = withContext(Dispatchers.IO) {
        try {
            val reqBuilder = Request.Builder()
                .url(url)
                .method("PROPFIND", okhttp3.RequestBody.create(null, ByteArray(0)))
                .header("Depth", "1")
            if (user.isNotBlank()) {
                val creds = okhttp3.Credentials.basic(user, password)
                reqBuilder.header("Authorization", creds)
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val body = resp.body?.string().orEmpty()
                val hrefs = Regex("<d:href>([^<]+)</d:href>").findAll(body)
                    .map { it.groupValues[1] }.toList()
                hrefs.drop(1).map { href ->
                    val name = java.net.URLDecoder.decode(
                        href.trimEnd('/').substringAfterLast('/'), "UTF-8"
                    )
                    LanEntry(name, href, href.endsWith("/"))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** UPnP/DLNA discovery via SSDP M-SEARCH (plan §31, P1). */
    suspend fun discoverUpnp(timeoutMs: Int = 3_000): List<LanEntry> =
        withContext(Dispatchers.IO) {
            val found = mutableListOf<LanEntry>()
            try {
                val socket = java.net.MulticastSocket()
                socket.soTimeout = timeoutMs
                val group = java.net.InetAddress.getByName("239.255.255.250")
                val msg = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n"
                    ).toByteArray()
                socket.send(
                    java.net.DatagramPacket(msg, msg.size, group, 1900)
                )
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = java.net.DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length)
                        val location = Regex(
                            "(?i)LOCATION: (.+)"
                        ).find(text)?.groupValues?.get(1)?.trim()
                        val server = Regex(
                            "(?i)SERVER: (.+)"
                        ).find(text)?.groupValues?.get(1)?.trim()
                        if (location != null) {
                            found += LanEntry(
                                server ?: location, location, true
                            )
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    }
                }
                socket.close()
            } catch (_: Exception) {
            }
            found.distinctBy { it.url }
        }
}
