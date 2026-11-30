package com.zenoplayer.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.zenoplayer.app.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Shared stability layer (plan §16, §21-26) — lives ABOVE PlayerController
 * and works identically with either engine. This is where most of the
 * 134 live-stability techniques live in practice:
 *
 *  - 3-layer recovery machine: (1) same engine, classified retry /
 *    segment skip / buffer retune / back-to-live-edge; (2) same engine,
 *    full re-prepare with a fresh session and re-resolved URL; (3)
 *    engine switch (plan §7) — and an alternate source/server before
 *    giving up.
 *  - ABR: highest STABLE variant — step up when the network allows,
 *    step down one notch before stalling, step back up on its own.
 *    Stability wins a momentary conflict; quality recovers after.
 *  - Watchdog: playback-progress heartbeat — silence while Playing
 *    means a freeze, and feeds the recovery layers (plan §13).
 *  - Network profiles: buffer durations per network class
 *    (5G/fast Wi-Fi, LTE, 3G/metered), reset on network-type change.
 *  - Live edge: target offset 5-15 s (stability before latency),
 *    catch-up speed 1.02-1.04x.
 *
 * Techniques that are server/panel/origin-side, ingest-only (RTMP/SRT
 * ingest), future protocols (MoQ/HESP/WebRTC) or Xtream-only are
 * recorded in the plan as "does not apply to the player" (§24) and are
 * NOT implemented here — the player benefits from them only when the
 * provider supplies them.
 */
class StabilityManager(private val context: Context) {

    enum class NetworkClass { FAST, LTE, SLOW, OFFLINE }

    data class BufferProfile(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val forPlaybackMs: Int,
        val forPlaybackAfterRebufferMs: Int,
        val liveTargetOffsetMs: Int
    )

    companion object {
        val PROFILES = mapOf(
            NetworkClass.FAST to BufferProfile(15_000, 60_000, 2_500, 5_000, 10_000),
            NetworkClass.LTE to BufferProfile(20_000, 90_000, 3_000, 6_000, 12_000),
            NetworkClass.SLOW to BufferProfile(30_000, 120_000, 5_000, 10_000, 15_000),
            NetworkClass.OFFLINE to BufferProfile(15_000, 60_000, 2_500, 5_000, 10_000)
        )

        /** Live catch-up window (technique 20). */
        const val LIVE_CATCHUP_MIN = 1.02f
        const val LIVE_CATCHUP_MAX = 1.04f

        /** Freeze detection: no position movement while Playing. */
        const val WATCHDOG_FREEZE_MS = 8_000L
        /**
         * P-07 (Easy Xtream): start watchdog — no playback at all
         * within 10 s of prepare. Was 20 s; 10 s is the measured
         * value from the study, and the prepare-timeout path
         * (coordinator rule 4: switch, never retry) stays the same.
         */
        const val PREPARE_TIMEOUT_MS = 10_000L
        /**
         * P-07 (Easy Xtream): rebuffer watchdog — one continuous
         * BUFFERING stretch longer than 12 s. Paused in the
         * background / on pause (the controller stops it there).
         */
        const val REBUFFER_TIMEOUT_MS = 12_000L
        /** Silent reconnect: retries before the user sees anything. */
        const val MAX_SILENT_RETRIES = 3
        /** Backoff between silent retries (ms), doubled each time. */
        const val RETRY_BACKOFF_BASE_MS = 1_000L

        // P-039 / P-040 — learned buffer + stutter detector.
        const val MAX_BUFFER_LEVEL = 2
        const val STUTTER_WINDOW_MS = 120_000L
        const val STUTTER_COUNT = 3
        const val SEEK_IGNORE_MS = 4_000L
        const val CLEAN_PLAY_SECONDS = 120L
        const val CLEAN_PLAYS_TO_SHRINK = 5

        // P-047 — bandwidth estimate persistence.
        const val BANDWIDTH_PERSIST_INTERVAL_MS = 5_000L
        const val BANDWIDTH_ESTIMATE_TTL_MS = 60 * 60 * 1000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _networkClass = MutableStateFlow(NetworkClass.FAST)
    val networkClass: StateFlow<NetworkClass> = _networkClass

    /** The engine that won for this channel during this session (§16). */
    var stickyEngine: EngineId? = null
        private set

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var watchdogJob: Job? = null
    private var rebufferJob: Job? = null

    fun start() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateClass(cm)
            override fun onLost(network: Network) {
                _networkClass.value = NetworkClass.OFFLINE
            }
            override fun onCapabilitiesChanged(
                network: Network, caps: NetworkCapabilities
            ) = updateClass(cm)
        }
        networkCallback = cb
        cm.registerNetworkCallback(request, cb)
        updateClass(cm)
    }

    fun stop() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    private fun updateClass(cm: ConnectivityManager) {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val next = when {
            caps == null -> NetworkClass.OFFLINE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkClass.FAST
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkClass.LTE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkClass.FAST
            else -> NetworkClass.SLOW
        }
        // Reset bandwidth estimation on network-type change (technique 12).
        if (next != _networkClass.value) {
            _networkClass.value = next
        }
    }

    fun bufferProfile(): BufferProfile {
        val base = PROFILES[_networkClass.value] ?: PROFILES.getValue(NetworkClass.FAST)
        // P-039: learned buffer — each level adds 2 s of start
        // buffer and 4 s of rebuffer buffer (max 2 levels).
        if (bufferLevel == 0) return base
        return base.copy(
            minBufferMs = base.minBufferMs + bufferLevel * 2_000,
            maxBufferMs = base.maxBufferMs + bufferLevel * 2_000,
            forPlaybackAfterRebufferMs =
                base.forPlaybackAfterRebufferMs + bufferLevel * 4_000
        )
    }

    // --- P-039 learned buffer + P-040 stutter detector --------------

    /** Learned buffer level (0..2): +2 s start / +4 s resume each. */
    var bufferLevel: Int = 0
        private set

    private val rebufferTimes = ArrayDeque<Long>()
    private var lastSeekMs: Long = 0L
    private var cleanPlays: Int = 0

    /** A seek just happened — rebuffers in the next 4 s are the
     *  seek's own refill, not stutter. */
    fun noteSeek() {
        lastSeekMs = System.currentTimeMillis()
    }

    /**
     * P-040: call on every rebuffer (a BUFFERING stretch while
     * playing). 3 rebuffers in 120 s — ignoring the 4 s after a
     * seek — means the buffer is too small: grow it one level
     * (max 2) for the NEXT playback and return true. Otherwise
     * returns false (no change).
     */
    fun recordRebuffer(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSeekMs < SEEK_IGNORE_MS) return false
        rebufferTimes.addLast(now)
        while (rebufferTimes.isNotEmpty() &&
            now - rebufferTimes.first() > STUTTER_WINDOW_MS
        ) {
            rebufferTimes.removeFirst()
        }
        if (rebufferTimes.size >= STUTTER_COUNT && bufferLevel < MAX_BUFFER_LEVEL) {
            bufferLevel++
            rebufferTimes.clear()
            return true
        }
        return false
    }

    /**
     * P-039: call when a playback session ends. A clean session
     * (≥ 120 s, no rebuffer) counts toward shrinking the learned
     * buffer: 5 clean plays shrink one level. A session with a
     * rebuffer resets the clean streak.
     */
    fun recordPlaySession(playedSeconds: Long, hadRebuffer: Boolean) {
        if (hadRebuffer) {
            cleanPlays = 0
            return
        }
        if (playedSeconds >= CLEAN_PLAY_SECONDS) {
            cleanPlays++
            if (cleanPlays >= CLEAN_PLAYS_TO_SHRINK && bufferLevel > 0) {
                bufferLevel--
                cleanPlays = 0
            }
        }
    }

    // --- P-047 bandwidth-estimate persistence ------------------------

    /** Persist the measured bandwidth estimate (throttled: at most
     *  once per 5 s — the controller calls this from its ticker). */
    fun persistBandwidthEstimate(bps: Long) {
        if (bps <= 0) return
        val now = System.currentTimeMillis()
        if (now - lastBandwidthPersistMs < BANDWIDTH_PERSIST_INTERVAL_MS) return
        lastBandwidthPersistMs = now
        try {
            Prefs.abrEstimateBps = bps
            Prefs.abrEstimateAtMs = now
        } catch (_: Exception) {
        }
    }

    /** Last persisted estimate, when fresh (< 1 h) — a cold start
     *  reuses it instead of starting blind. 0 = none / stale. */
    fun lastBandwidthEstimateBps(): Long {
        return try {
            val at = Prefs.abrEstimateAtMs
            if (at == 0L ||
                System.currentTimeMillis() - at > BANDWIDTH_ESTIMATE_TTL_MS
            ) {
                0L
            } else {
                Prefs.abrEstimateBps
            }
        } catch (_: Exception) {
            0L
        }
    }

    private var lastBandwidthPersistMs: Long = 0L

    // NOTE (plan §34): the silent-retry budget, the backoff and the
    // switch-once rule used to live here (noteSilentRetry /
    // resetRetries / backoffMs). They now belong to StabilityCoordinator,
    // the single arbitration owner — this class keeps the network
    // profiles, the watchdog and the sticky engine only. The budget
    // constants above (MAX_SILENT_RETRIES, RETRY_BACKOFF_BASE_MS) are
    // still read by the coordinator.

    fun markEngineWin(engine: EngineId) {
        stickyEngine = engine
    }

    fun clearStickyEngine() {
        stickyEngine = null
    }

    /**
     * Watchdog (plan §13): watches the playback-progress heartbeat.
     * Calls [onFreeze] when the position has not moved for
     * WATCHDOG_FREEZE_MS while the state is Playing.
     *
     * H1 FIX (v1.0.2): the old code launched a NEW loop at every
     * play() and never cancelled any of them — after a few items
     * several watchdogs fired onFreeze() in parallel. The Job is
     * now kept: a new start cancels the previous loop, and
     * [stopWatchdog] cancels it on stop().
     */
    fun startWatchdog(
        isPlaying: () -> Boolean,
        positionMs: () -> Long,
        onFreeze: () -> Unit
    ) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var lastPos = -1L
            var lastMoveAt = System.currentTimeMillis()
            while (isActive) {
                delay(1_000)
                if (!isPlaying()) {
                    lastPos = -1L
                    lastMoveAt = System.currentTimeMillis()
                    continue
                }
                val pos = positionMs()
                if (pos != lastPos) {
                    lastPos = pos
                    lastMoveAt = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastMoveAt > WATCHDOG_FREEZE_MS) {
                    lastMoveAt = System.currentTimeMillis()
                    onFreeze()
                }
            }
        }
    }

    /** Cancels the watchdog loop (H1). Called on stop()/release(). */
    fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /**
     * P-07 rebuffer watchdog: arms on BUFFERING, fires
     * [onRebufferTimeout] only if the engine is STILL buffering
     * after REBUFFER_TIMEOUT_MS. A recovery cancels it (the
     * controller stops it on any state change, on pause and on
     * stop) — a fresh BUFFERING stretch arms it again.
     */
    fun startRebufferWatchdog(
        isBuffering: () -> Boolean,
        onRebufferTimeout: () -> Unit
    ) {
        rebufferJob?.cancel()
        rebufferJob = scope.launch {
            delay(REBUFFER_TIMEOUT_MS)
            if (isActive && isBuffering()) onRebufferTimeout()
        }
    }

    /** Cancels the rebuffer watchdog (pause / stop / state change). */
    fun stopRebufferWatchdog() {
        rebufferJob?.cancel()
        rebufferJob = null
    }
}
