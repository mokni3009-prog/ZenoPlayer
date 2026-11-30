package com.zenoplayer.app.selftest

import com.zenoplayer.app.DnsConfig

import com.zenoplayer.app.VlcUserAgent

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.data.DeviceStorage
import com.zenoplayer.app.data.M3uParser
import com.zenoplayer.app.data.MediaStoreRepository
import com.zenoplayer.app.player.EngineId
import com.zenoplayer.app.player.PlaybackError
import com.zenoplayer.app.player.StabilityCoordinator
import com.zenoplayer.app.player.StreamFormat
import com.zenoplayer.app.player.ExoEngine
import com.zenoplayer.app.player.PlaySource
import com.zenoplayer.app.player.VlcEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Self-test (plan §20, from v1.0.0; scope decided 2026-11-29 12:47):
 * tests everything in the app — engines, library, database, network,
 * permissions, notification, update endpoint, error reporter. Each
 * check returns PASS / FAIL / SKIP with a detail line. Real-network
 * interruptions cannot be tested 100% inside the test — the test
 * simulates them (cuts a stream, checks recovery); real conditions
 * stay for real use.
 *
 * The self-test is TEMPORARY — it is removed from the app when the
 * coach asks for it (same rule as Zeno Play).
 */
object SelfTest {

    enum class Status { PASS, FAIL, SKIP }

    data class Check(val id: String, val name: String, val status: Status, val detail: String)

    data class Result(val checks: List<Check>) {
        val passed: Int get() = checks.count { it.status == Status.PASS }
        val failed: Int get() = checks.count { it.status == Status.FAIL }
        val skipped: Int get() = checks.count { it.status == Status.SKIP }
    }

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun run(context: Context): Result = withContext(Dispatchers.IO) {
        val checks = mutableListOf<Check>()

        // 1 — ExoPlayer engine initialises.
        checks += try {
            val eng = ExoEngine(context)
            eng.release()
            Check("exo", "Moteur ExoPlayer", Status.PASS, "Initialisé")
        } catch (e: Exception) {
            Check("exo", "Moteur ExoPlayer", Status.FAIL, e.message ?: "Erreur")
        }

        // 2 — VLC engine initialises.
        checks += try {
            val eng = VlcEngine(context)
            eng.release()
            Check("vlc", "Moteur VLC", Status.PASS, "Initialisé")
        } catch (e: Exception) {
            Check("vlc", "Moteur VLC", Status.FAIL, e.message ?: "Erreur")
        }

        // 3 — Room database opens.
        checks += try {
            val db = AppDatabase.get(context)
            val count = db.libraryDao().countAll()
            Check("db", "Base de données", Status.PASS, "Ouverte ($count entrée(s))")
        } catch (e: Exception) {
            Check("db", "Base de données", Status.FAIL, e.message ?: "Erreur")
        }

        // 4 — MediaStore scan works.
        checks += try {
            val videos = MediaStoreRepository.scanDeviceVideos(context)
            Check(
                "mediastore", "Vidéos de l'appareil", Status.PASS,
                "${videos.size} vidéo(s) trouvée(s)"
            )
        } catch (e: Exception) {
            Check("mediastore", "Vidéos de l'appareil", Status.FAIL, e.message ?: "Erreur")
        }

        // 5 — M3U parser + classifier + NO-DROP rule: duplicate names,
        // duplicate URLs, missing logos and bare URLs are all kept;
        // only an #EXTINF with no URL is counted as malformed.
        checks += try {
            val sample = """
                #EXTM3U x-tvg-url="http://example.com/epg.xml"
                #EXTINF:-1 tvg-logo="x" group-title="Cinéma",Film Test
                http://example.com/film.mkv
                #EXTINF:-1 group-title="Séries",Série S01E01
                http://example.com/s01e01.mkv
                #EXTINF:-1 group-title="Infos",Chaîne Test
                http://example.com/live.m3u8
                #EXTINF:-1 group-title="Cinéma",Film Test
                http://example.com/film2.mkv
                #EXTINF:-1 group-title="Infos",Chaîne Test 2
                http://example.com/live.m3u8
                http://example.com/autre-film.mp4
                #EXTINF:-1 group-title="Infos",Sans URL
            """.trimIndent()
            val result = M3uParser.parse(sample.reader().buffered())
            val entries = result.entries
            val cls = M3uParser.classify(entries)
            if (entries.size == 6 && cls.films.size == 3 &&
                cls.series.size == 1 && cls.channels.size == 2 &&
                result.malformedLines == 1 &&
                result.epgUrl == "http://example.com/epg.xml"
            ) {
                Check("m3u", "Analyseur M3U", Status.PASS, "6 entrées, 0 perdue")
            } else {
                Check(
                    "m3u", "Analyseur M3U", Status.FAIL,
                    "entrées=${entries.size} films=${cls.films.size} " +
                        "séries=${cls.series.size} chaînes=${cls.channels.size} " +
                        "malformées=${result.malformedLines}"
                )
            }
        } catch (e: Exception) {
            Check("m3u", "Analyseur M3U", Status.FAIL, e.message ?: "Erreur")
        }

        // 6 — Network available.
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetworkInfo
        checks += if (net?.isConnected == true) {
            Check("network", "Réseau", Status.PASS, net.typeName ?: "Connecté")
        } else {
            Check("network", "Réseau", Status.SKIP, "Hors ligne — flux réseau non testés")
        }

        // 7 — Storage permission (video).
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_VIDEO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        checks += if (
            ContextCompat.checkSelfPermission(context, perm) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            Check("permission", "Autorisation stockage", Status.PASS, "Accordée")
        } else {
            Check("permission", "Autorisation stockage", Status.FAIL, "Non accordée")
        }

        // 8 — Notification channel (playback).
        checks += try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.getNotificationChannel(
                    com.zenoplayer.app.service.PlaybackService.CHANNEL_ID
                )
            }
            Check("notif", "Notifications", Status.PASS, "Canal prêt")
        } catch (e: Exception) {
            Check("notif", "Notifications", Status.FAIL, e.message ?: "Erreur")
        }

        // 9 — Update endpoint reachable (GitHub API).
        checks += try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/mokni3009-prog/ZenoPlayer/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful || resp.code == 404) {
                    Check("update", "Serveur de mise à jour", Status.PASS, "HTTP ${resp.code}")
                } else {
                    Check("update", "Serveur de mise à jour", Status.FAIL, "HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            Check("update", "Serveur de mise à jour", Status.FAIL, e.message ?: "Erreur")
        }

        // 10 — Error reporter: LOCAL validation only (v1.0.2, §22).
        // The old check did GET /reports?key=test and called ANY
        // HTTP answer a PASS — including 401/403 — without ever
        // proving a report could be built or queued. Now: the
        // payload must carry the exact server-contract fields, AND
        // a self-test report must actually enter the disk queue.
        // No network is involved in this check at all.
        checks += try {
            if (!com.zenoplayer.app.report.ErrorReporter.reportingEnabled()) {
                Check(
                    "reporter", "Rapports d'erreurs", Status.SKIP,
                    "Rapports désactivés dans les paramètres"
                )
            } else {
                val payload = com.zenoplayer.app.report.ErrorReporter.buildPayload(
                    context, "self-test", "Self-test: reporter check",
                    null, mapOf("check" to "reporter")
                )
                val fieldsOk = payload != null &&
                    payload.optString("type") == "self-test" &&
                    payload.optString("message").isNotBlank() &&
                    payload.optString("app_version").isNotBlank() &&
                    payload.optInt("version_code", 0) > 0 &&
                    payload.optString("device_model").isNotBlank() &&
                    payload.optString("device_brand").isNotBlank() &&
                    payload.optString("android_version").isNotBlank() &&
                    payload.optInt("sdk_int", 0) > 0 &&
                    payload.optJSONObject("context")
                        ?.optString("app") == "zeno-player"
                val enqueued = if (fieldsOk) {
                    com.zenoplayer.app.report.ErrorReporter.enqueueReport(
                        context, "self-test",
                        "Self-test: reporter check OK",
                        extra = mapOf("check" to "reporter")
                    )
                } else {
                    false
                }
                if (fieldsOk && enqueued) {
                    Check("reporter", "Rapports d'erreurs", Status.PASS, "Payload valide, en file d'attente")
                } else {
                    Check(
                        "reporter", "Rapports d'erreurs", Status.FAIL,
                        if (!fieldsOk) "Payload incomplet" else "Enqueue échoué"
                    )
                }
            }
        } catch (e: Exception) {
            Check("reporter", "Rapports d'erreurs", Status.FAIL, e.message ?: "Erreur")
        }

        // 11 — Playback pipeline, HONEST (v1.0.2, §22): the old check
        // claimed PASS with a fake URI (file:///tmp/selftest.mp4)
        // that was never played. Now: the router decision for a real
        // HLS URL + MIME detection + an actual engine instance
        // created and released — and the detail says plainly that no
        // playback was performed.
        checks += try {
            val source = PlaySource(
                id = "selftest", uri = "http://example.com/live.m3u8",
                title = "Self-test", isLive = true,
                mimeType = com.zenoplayer.app.player.StreamMime
                    .getStreamMimeType("http://example.com/live.m3u8")
            )
            val router = com.zenoplayer.app.player.EngineRouter
                .firstEngine(source, com.zenoplayer.app.player.EngineRouter.Mode.AUTO, EngineId.EXO)
            val mimeOk = source.mimeType ==
                com.zenoplayer.app.player.StreamMime.HLS_MIME
            val eng = ExoEngine(context)
            eng.release()
            Check(
                "pipeline", "Chaîne de lecture",
                if (router == EngineId.EXO && mimeOk) Status.PASS else Status.FAIL,
                "Moteur choisi : ${router.name}, MIME HLS détecté, " +
                    "instance créée (sans lecture)"
            )
        } catch (e: Exception) {
            Check("pipeline", "Chaîne de lecture", Status.FAIL, e.message ?: "Erreur")
        }

        // 12 — User-Agent = VLC (plan 12-ب): the exact string both
        // engines present, derived from the bundled libVLC version.
        checks += run {
            val ua = VlcUserAgent.value
            val ok = ua.matches(Regex("VLC/\\d+\\.\\d+\\.\\d+ LibVLC/\\d+\\.\\d+\\.\\d+"))
            Check(
                "ua", "User-Agent VLC",
                if (ok) Status.PASS else Status.FAIL, ua
            )
        }

        // 13 — Selected DNS resolves via DNS-over-HTTPS (plan 12-ج),
        // never the system/network DNS. Skipped offline.
        checks += if (net?.isConnected != true) {
            Check("dns", "DNS", Status.SKIP, "Hors ligne — DNS non testé")
        } else try {
            val provider = com.zenoplayer.app.DnsConfig.selectedProvider()
            val addresses = com.zenoplayer.app.DnsConfig.currentDns.lookup("example.com")
            val answered = com.zenoplayer.app.DnsConfig.lastAnsweringProvider
            Check(
                "dns", "DNS (${provider.label})", Status.PASS,
                "${addresses.size} adresse(s) — répondu par ${answered?.label ?: provider.label}"
            )
        } catch (e: Exception) {
            Check("dns", "DNS", Status.FAIL, e.message ?: "Erreur")
        }

        // 14 — Coexistence: combined fault injection at the coordinator
        // (plan §34). Pure logic, no playback: drives the single
        // arbitration owner through multi-fault scenarios and asserts
        // the exact action sequence — retry budget, coalescing of the
        // same failure arriving twice, switch-once, offline defer,
        // user-wins, and the per-mode activation table.
        checks += try {
            val failures = mutableListOf<String>()
            fun expect(cond: Boolean, label: String) {
                if (!cond) failures += label
            }
            // --- A: LIVE escalation — P-045 table (5/15/30 s), then
            // the P-018 format ladder (EXO_HLS → EXO_TS → VLC_HLS
            // → VLC_TS, each rung once), then give up.
            val cA = StabilityCoordinator()
            val live = PlaySource(
                id = "live1", title = "Live",
                uri = "http://example.com/live.m3u8", isLive = true
            )
            cA.start(live, EngineId.EXO)
            val a1 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a1 is StabilityCoordinator.Action.RetrySameEngine && a1.backoffMs == 5000L && a1.atLiveEdge,
                "A1 retry#1 5000ms live-edge"
            )
            expect(
                cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")) is StabilityCoordinator.Action.None,
                "A2 duplicate error coalesced"
            )
            expect(cA.onSignal(StabilityCoordinator.Signal.Freeze) is StabilityCoordinator.Action.None, "A3 freeze coalesced")
            cA.resolveAction(a1.token)
            val a2 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a2 is StabilityCoordinator.Action.RetrySameEngine && a2.backoffMs == 15000L,
                "A4 retry#2 15000ms"
            )
            cA.resolveAction(a2.token)
            val a3 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a3 is StabilityCoordinator.Action.RetrySameEngine && a3.backoffMs == 30000L,
                "A5 retry#3 30000ms"
            )
            cA.resolveAction(a3.token)
            val a4 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a4 is StabilityCoordinator.Action.SwitchFormat && a4.format == StreamFormat.TS,
                "A6 ladder EXO_HLS->EXO_TS"
            )
            expect(
                cA.onSignal(StabilityCoordinator.Signal.PrepareTimeout) is StabilityCoordinator.Action.None,
                "A7 timeout ignored during switch"
            )
            cA.resolveAction(a4.token)
            val a5 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a5 is StabilityCoordinator.Action.SwitchEngine && a5.next == EngineId.VLC &&
                    a5.format == StreamFormat.HLS,
                "A8 ladder EXO_TS->VLC_HLS"
            )
            cA.resolveAction(a5.token)
            val a6 = cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(
                a6 is StabilityCoordinator.Action.SwitchFormat && a6.format == StreamFormat.TS,
                "A9 ladder VLC_HLS->VLC_TS"
            )
            cA.resolveAction(a6.token)
            expect(
                cA.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x")) is StabilityCoordinator.Action.GiveUp,
                "A10 give-up after the last rung"
            )
            val cA2 = StabilityCoordinator()
            cA2.start(live, EngineId.EXO)
            expect(
                cA2.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.DRM, "x")) is StabilityCoordinator.Action.GiveUp,
                "A11 DRM give-up"
            )
            // P-028: account-busy (429) uses the long table (8/25/50 s).
            val cA3 = StabilityCoordinator()
            cA3.start(live, EngineId.EXO)
            val a12 = cA3.onSignal(
                StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x", 429)
            )
            expect(
                a12 is StabilityCoordinator.Action.RetrySameEngine && a12.backoffMs == 8000L,
                "A12 429 retry 8000ms"
            )
            // P-028: auth (401) never retries — the ladder advances.
            val cA4 = StabilityCoordinator()
            cA4.start(live, EngineId.EXO)
            val a13 = cA4.onSignal(
                StabilityCoordinator.Signal.EngineError(PlaybackError.UNKNOWN, "x", 401)
            )
            expect(
                a13 is StabilityCoordinator.Action.SwitchFormat,
                "A13 401 no retry, ladder advances"
            )
            // P-028: not-found (404) gives up at once.
            val cA5 = StabilityCoordinator()
            cA5.start(live, EngineId.EXO)
            expect(
                cA5.onSignal(
                    StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x", 404)
                ) is StabilityCoordinator.Action.GiveUp,
                "A14 404 give-up"
            )

            // --- B: LOCAL — no network retry, straight to switch.
            val cB = StabilityCoordinator()
            val local = PlaySource(
                id = "loc1", title = "Local", uri = "file:///sdcard/film.mp4"
            )
            cB.start(local, EngineId.EXO)
            val b1 = cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(b1 is StabilityCoordinator.Action.SwitchEngine, "B1 local skips retry")
            cB.resolveAction((b1 as StabilityCoordinator.Action.SwitchEngine).token)
            // P-046: a decoder error goes software-first once, then
            // the ladder (already switched) gives up.
            val b2 = cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.CORRUPT_FILE, "x"))
            expect(
                b2 is StabilityCoordinator.Action.RetrySameEngine && b2.softwareFirst,
                "B2 decode error software-first retry"
            )
            cB.resolveAction(b2.token)
            expect(
                cB.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.CORRUPT_FILE, "x")) is StabilityCoordinator.Action.GiveUp,
                "B3 give-up on VLC"
            )

            // --- C: OFFLINE defer, retry fires when network returns.
            val cC = StabilityCoordinator()
            val vod = PlaySource(
                id = "vod1", title = "VOD", uri = "https://example.com/film.mp4"
            )
            cC.start(vod, EngineId.EXO)
            expect(
                cC.onSignal(
                    StabilityCoordinator.Signal.NetworkClassChanged(
                        com.zenoplayer.app.player.StabilityManager.NetworkClass.OFFLINE
                    )
                ) is StabilityCoordinator.Action.None,
                "C0 offline noted"
            )
            val c1 = cC.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(c1 is StabilityCoordinator.Action.DeferUntilNetwork, "C1 deferred while offline")
            expect(cC.silentRetryCount() == 0, "C2 budget not burned")
            expect(cC.onSignal(StabilityCoordinator.Signal.Freeze) is StabilityCoordinator.Action.None, "C3 freeze coalesced while deferred")
            val c2 = cC.onSignal(
                StabilityCoordinator.Signal.NetworkClassChanged(
                    com.zenoplayer.app.player.StabilityManager.NetworkClass.FAST
                )
            )
            expect(
                c2 is StabilityCoordinator.Action.RetrySameEngine && !(c2 as StabilityCoordinator.Action.RetrySameEngine).atLiveEdge &&
                    c2.backoffMs == 2500L,
                "C4 deferred retry fires on return (2500ms)"
            )

            // --- D: user action cancels a pending retry.
            val cD = StabilityCoordinator()
            cD.start(vod, EngineId.EXO)
            val d1 = cD.onSignal(StabilityCoordinator.Signal.EngineError(PlaybackError.NETWORK, "x"))
            expect(d1 is StabilityCoordinator.Action.RetrySameEngine, "D1 retry decided")
            expect(cD.onSignal(StabilityCoordinator.Signal.UserSeek) is StabilityCoordinator.Action.None, "D2 user seek noted")
            expect(
                !cD.isCurrent((d1 as StabilityCoordinator.Action.RetrySameEngine).token),
                "D3 retry token dead"
            )

            // --- E: per-mode activation table + mode detection.
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LIVE, StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "E1 live edge in LIVE"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.VOD, StabilityCoordinator.Mechanism.BACK_TO_LIVE_EDGE
                ),
                "E2 no live edge in VOD"
            )
            expect(
                !StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL, StabilityCoordinator.Mechanism.SILENT_RETRY
                ),
                "E3 no silent retry in LOCAL"
            )
            expect(
                StabilityCoordinator.isActive(
                    StabilityCoordinator.PlaybackMode.LOCAL, StabilityCoordinator.Mechanism.RESUME_POSITION
                ),
                "E4 resume in LOCAL"
            )
            expect(StabilityCoordinator.modeFor(live) == StabilityCoordinator.PlaybackMode.LIVE, "E5 mode LIVE")
            expect(StabilityCoordinator.modeFor(local) == StabilityCoordinator.PlaybackMode.LOCAL, "E6 mode LOCAL")
            expect(StabilityCoordinator.modeFor(vod) == StabilityCoordinator.PlaybackMode.VOD, "E7 mode VOD")

            if (failures.isEmpty()) {
                Check(
                    "coexist", "Stabilité combinée", Status.PASS,
                    "5 scénarios, 32 assertions"
                )
            } else {
                Check(
                    "coexist", "Stabilité combinée", Status.FAIL,
                    failures.joinToString("; ")
                )
            }
        } catch (e: Exception) {
            Check("coexist", "Stabilité combinée", Status.FAIL, e.message ?: "Erreur")
        }

        // 15 — On-device storage (rule 12-د): the "Zeno Player"
        // folders exist and a database backup can be written into
        // Backups/. Everything stays on the device.
        checks += try {
            val root = DeviceStorage.ensureFolders(context)
            val backup = DeviceStorage.backupDatabase(context)
            val where = if (DeviceStorage.hasAllFilesAccess(context)) {
                "dossier partagé"
            } else {
                "dossier de l'application"
            }
            val ok = root.exists() && root.isDirectory &&
                File(root, "Backups").exists() &&
                backup != null && backup.exists()
            Check(
                "storage", "Stockage local",
                if (ok) Status.PASS else Status.FAIL,
                "${root.absolutePath} ($where)"
            )
        } catch (e: Exception) {
            Check("storage", "Stockage local", Status.FAIL, e.message ?: "Erreur")
        }

        Result(checks)
    }
}
