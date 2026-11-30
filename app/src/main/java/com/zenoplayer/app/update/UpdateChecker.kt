package com.zenoplayer.app.update

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * In-app updater (plan §20, mirrored from Zeno Play): checks the
 * GitHub releases of this repo, downloads the new APK and installs it
 * — no uninstall, no manual download.
 */
object UpdateChecker {

    private const val REPO = "mokni3009-prog/ZenoPlayer"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class UpdateInfo(
        val versionName: String,
        val apkUrl: String,
        val size: Long,
        /** P-074: URL of the release's `.sha256` asset, when present. */
        val sha256Url: String? = null
    )

    /** Returns an update if the latest release is newer than [currentVersion]. */
    suspend fun check(currentVersion: String): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(API_URL)
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val json = JSONObject(resp.body?.string().orEmpty())
                val tag = json.optString("tag_name").removePrefix("v")
                if (tag.isBlank() || tag == currentVersion) return@withContext null
                if (compareVersions(tag, currentVersion) <= 0) return@withContext null
                val assets = json.optJSONArray("assets") ?: return@withContext null
                var apkUrl: String? = null
                var apkSize = 0L
                var sha256Url: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (name.endsWith(".apk")) {
                        apkUrl = a.optString("browser_download_url")
                        apkSize = a.optLong("size")
                    }
                    // P-074: a `.sha256` asset next to the APK.
                    if (name.endsWith(".sha256")) {
                        sha256Url = a.optString("browser_download_url")
                    }
                }
                val url = apkUrl ?: return@withContext null
                UpdateInfo(
                    versionName = tag, apkUrl = url, size = apkSize,
                    sha256Url = sha256Url
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * P-074: periodic auto-check — at most once per 24 h from app
     * start. Returns the update when one is due and newer, null
     * otherwise (never throws). The caller shows the update prompt.
     */
    suspend fun checkIfDue(context: Context): UpdateInfo? {
        return try {
            val now = System.currentTimeMillis()
            val last = com.zenoplayer.app.Prefs.lastUpdateCheckMs
            if (now - last < 24 * 60 * 60 * 1000L) return null
            com.zenoplayer.app.Prefs.lastUpdateCheckMs = now
            check(currentVersion(context))
        } catch (_: Exception) {
            null
        }
    }

    /** P-074: delete the stale downloaded APK (after install + on check). */
    fun cleanupOldApk(context: Context) {
        try {
            File(context.cacheDir, "zeno-player-update.apk").delete()
        } catch (_: Exception) {
        }
    }

    /**
     * P-074: verify a downloaded APK — SHA-256 against the release's
     * `.sha256` asset when one exists, else the size check against
     * the release asset. Never throws; false means "do not install".
     */
    suspend fun verifyDownload(apk: File, info: UpdateInfo): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val shaUrl = info.sha256Url
                if (shaUrl != null) {
                    val req = Request.Builder().url(shaUrl).build()
                    val expected = http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext false
                        resp.body?.string()?.trim()
                            ?.split(Regex("\\s+"))?.firstOrNull()
                            ?.lowercase()
                    } ?: return@withContext false
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    apk.inputStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            digest.update(buf, 0, n)
                        }
                    }
                    val actual = digest.digest()
                        .joinToString("") { "%02x".format(it) }
                    return@withContext actual == expected
                }
                // No .sha256 asset: fall back to the size check.
                info.size <= 0L || apk.length() == info.size
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun download(context: Context, url: String, onProgress: (Int) -> Unit): File? =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val total = resp.body?.contentLength() ?: -1L
                    val file = File(context.cacheDir, "zeno-player-update.apk")
                    resp.body?.byteStream()?.use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read: Int
                            var done = 0L
                            while (input.read(buffer).also { read = it } != -1) {
                                output.write(buffer, 0, read)
                                done += read.toLong()
                                if (total > 0) onProgress(((done * 100) / total).toInt())
                            }
                        }
                    }
                    file
                }
            } catch (_: Exception) {
                null
            }
        }

    /**
     * M11: verify the downloaded APK is signed with the SAME key as
     * the running app before installing it. A mismatched signature
     * means a tampered / wrong-source APK — refuse it. Compares the
     * signing certificates (API 28+ signing info, legacy signatures
     * below). Never throws.
     */
    fun verifyApkSignature(context: Context, apk: File): Boolean {
        return try {
            val pm = context.packageManager
            val archiveInfo = if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
            } ?: return false
            val apkSigs: Array<out android.content.pm.Signature>? =
                if (Build.VERSION.SDK_INT >= 28) {
                    archiveInfo.signingInfo?.apkContentsSigners
                } else {
                    @Suppress("DEPRECATION")
                    archiveInfo.signatures
                }
            if (apkSigs.isNullOrEmpty()) return false
            val ownInfo = if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            val ownSigs: Array<out android.content.pm.Signature>? =
                if (Build.VERSION.SDK_INT >= 28) {
                    ownInfo.signingInfo?.apkContentsSigners
                } else {
                    @Suppress("DEPRECATION")
                    ownInfo.signatures
                }
            if (ownSigs.isNullOrEmpty()) return false
            val apkHashes = apkSigs.map { it.toByteArray().contentHashCode() }.toSet()
            val ownHashes = ownSigs.map { it.toByteArray().contentHashCode() }.toSet()
            apkHashes == ownHashes
        } catch (_: Exception) {
            false
        }
    }

    fun install(context: Context, apk: File) {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", apk
            )
        } else {
            Uri.fromFile(apk)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun currentVersion(context: Context): String {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (_: PackageManager.NameNotFoundException) {
            "1.0.0"
        }
    }
}

/** Receives the install-completed broadcast after an update. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // The app was updated — nothing to do; the new version runs.
            CoroutineScope(Dispatchers.IO).launch { }
        }
    }
}
