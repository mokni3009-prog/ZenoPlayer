package com.zenoplayer.app.feature.download

import android.content.Context
import com.zenoplayer.app.DnsConfig
import com.zenoplayer.app.VlcUserAgent
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.data.DownloadEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * P-083 — offline downloads (VOD only, never live).
 *
 * OkHttp streaming download into the app's downloads folder, with
 * pause / resume via HTTP Range and a Room `downloads` table as
 * the state machine (QUEUED / DOWNLOADING / PAUSED / DONE /
 * FAILED). No WorkManager — it is not in the dependency list, and
 * a foreground download inside the app is enough for the first
 * version. The file is written to a `.part` file and renamed to
 * its final name only when complete (a partial file never looks
 * like a finished download).
 *
 * Trigger: pending a UI decision (no download button exists in
 * the UI today — the UI is frozen). The manager is complete and
 * callable; the trigger is recorded in the CHECKLIST.
 *
 * Only the URL the user asked to download is fetched — nothing
 * else. The downloaded file stays on the device.
 */
class DownloadManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    private val db: AppDatabase by lazy { AppDatabase.get(context) }

    private val http = OkHttpClient.Builder()
        .dns(DnsConfig.currentDns)
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Queue a download for [url] (VOD). Returns the download id. */
    suspend fun enqueue(url: String, itemId: String? = null, title: String? = null): String {
        val id = UUID.randomUUID().toString()
        val safeName = (title ?: url.substringAfterLast('/').substringBefore('?'))
            .replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .ifBlank { "video" }
        val dir = File(context.filesDir, "downloads").apply { mkdirs() }
        val target = File(dir, "$safeName-$id.mp4")
        db.libraryDao().upsertDownload(
            DownloadEntity(
                id = id, itemId = itemId, url = url,
                filePath = target.absolutePath
            )
        )
        start(id)
        return id
    }

    /** Start (or resume) a queued / paused download. */
    fun start(id: String) {
        if (jobs[id]?.isActive == true) return
        jobs[id] = scope.launch {
            runDownload(id)
        }
    }

    /** Pause a running download (the .part file keeps its bytes). */
    suspend fun pause(id: String) {
        jobs[id]?.cancel()
        jobs.remove(id)
        db.libraryDao().downloadById(id)?.let { row ->
            if (row.state == "DOWNLOADING") {
                db.libraryDao().upsertDownload(
                    row.copy(state = "PAUSED", updatedAt = System.currentTimeMillis())
                )
            }
        }
    }

    /** Cancel + delete a download (row and file). */
    suspend fun cancel(id: String) {
        jobs[id]?.cancel()
        jobs.remove(id)
        val row = db.libraryDao().downloadById(id)
        row?.filePath?.let { File(it).delete() }
        row?.filePath?.let { File("$it.part").delete() }
        db.libraryDao().deleteDownload(id)
    }

    /** All downloads, newest first. */
    suspend fun all(): List<DownloadEntity> =
        db.libraryDao().allDownloads()

    private suspend fun runDownload(id: String) {
        val dao = db.libraryDao()
        val row = dao.downloadById(id) ?: return
        val target = File(row.filePath ?: return)
        val part = File("${target.absolutePath}.part")
        var done = row.bytesDone
        try {
            dao.upsertDownload(
                row.copy(state = "DOWNLOADING", updatedAt = System.currentTimeMillis())
            )
            val reqBuilder = Request.Builder().url(row.url)
            if (done > 0 && part.exists()) {
                reqBuilder.header("Range", "bytes=$done-")
            }
            val total = withContext(Dispatchers.IO) {
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("empty body")
                    val contentLength = body.contentLength()
                    val totalBytes = if (resp.code == 206) done + contentLength
                    else contentLength
                    if (resp.code == 200 && done > 0) {
                        // Server ignored Range: restart from scratch.
                        done = 0
                        part.delete()
                    }
                    body.byteStream().use { input ->
                        RandomAccessFile(part, "rw").use { out ->
                            out.seek(done)
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                out.write(buf, 0, n)
                                done += n
                            }
                        }
                    }
                    totalBytes
                }
            }
            if (!part.renameTo(target)) {
                throw IllegalStateException("rename failed")
            }
            dao.upsertDownload(
                row.copy(
                    bytesDone = done, bytesTotal = total,
                    state = "DONE", updatedAt = System.currentTimeMillis()
                )
            )
        } catch (e: Exception) {
            // A cancellation (pause) is not a failure — pause()
            // already wrote PAUSED above.
            if (e is kotlinx.coroutines.CancellationException) return
            dao.upsertDownload(
                row.copy(
                    bytesDone = done, state = "FAILED",
                    updatedAt = System.currentTimeMillis()
                )
            )
        } finally {
            jobs.remove(id)
        }
    }
}
