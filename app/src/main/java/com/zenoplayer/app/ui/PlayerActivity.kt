package com.zenoplayer.app.ui

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.R
import com.zenoplayer.app.ZenoPlayerApp
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.feature.GestureHandler
import com.zenoplayer.app.player.EngineId
import com.zenoplayer.app.player.EngineState
import com.zenoplayer.app.service.PlaybackService
import kotlinx.coroutines.launch

/**
 * Full player (prototype §2): SurfaceView, HUD (auto-hide 3 s),
 * chapters bar, speed, subtitles, audio tracks, engine switch,
 * lock, gestures (brightness / volume / seek / double-tap),
 * PiP + background play, forced landscape for horizontal videos,
 * portrait kept for vertical 9:16 videos.
 */
class PlayerActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_URI = "uri"
        const val EXTRA_IS_LIVE = "is_live"
        const val EXTRA_SERIES_ID = "series_id"

        private val SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 4f)
    }

    private val controller get() = ZenoPlayerApp.controller
    private val handler = Handler(Looper.getMainLooper())
    private var locked = false
    private var hudVisible = true
    private var currentItemId: String? = null
    private var currentSeriesId: String? = null
    private var seeking = false

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var lockOverlay: View
    private lateinit var seekBar: SeekBar
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var engineBadge: TextView
    private lateinit var playerTitle: TextView
    private lateinit var feedback: TextView
    private lateinit var chaptersBar: View

    private val hideHud = Runnable { setHudVisible(false) }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Two-way sync: the device buttons move the slider.
            val f = controller.currentVolumeFraction()
            volumeBar.progress = (f * 100).toInt()
            volumeLabel.text = "${(f * 100).toInt()}%"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        surfaceView = findViewById(R.id.surfaceView)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        lockOverlay = findViewById(R.id.lockOverlay)
        seekBar = findViewById(R.id.seekBar)
        volumeBar = findViewById(R.id.volumeBar)
        volumeLabel = findViewById(R.id.volumeLabel)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeTotal = findViewById(R.id.timeTotal)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        engineBadge = findViewById(R.id.engineBadge)
        playerTitle = findViewById(R.id.playerTitle)
        feedback = findViewById(R.id.gestureFeedback)
        chaptersBar = findViewById(R.id.chaptersBar)

        currentItemId = intent.getStringExtra(EXTRA_ITEM_ID)
        currentSeriesId = intent.getStringExtra(EXTRA_SERIES_ID)?.takeIf { it.isNotBlank() }
        playerTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        playerTitle.isSelected = true

        controller.attachSurface(surfaceView)
        // P-081: alternate-source failover — the controller tries
        // this once on GiveUp (same URL, another source). Set here:
        // the activity owns the DAO.
        controller.alternateLookup = { url ->
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val items = dao.itemsByUrl(url)
            val current = currentItemId
            val alt = items.firstOrNull { it.id != current }
            alt?.let { com.zenoplayer.app.player.PlaySourceFactory.fromLibraryItem(it) }
        }
        // P5 (1) / C-2: VLC must stop drawing the INSTANT the
        // surface dies — Android destroys the SurfaceView surface
        // before onDestroy() during back navigation, and VLC keeps
        // writing into it (native SIGSEGV). Detach on
        // surfaceDestroyed, re-attach on surfaceCreated (rotation /
        // PiP return).
        surfaceView.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                controller.attachSurface(surfaceView)
            }

            override fun surfaceChanged(
                holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int
            ) {
            }

            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                controller.attachSurface(null)
            }
        })
        PlaybackService.start(this)

        setupControls()
        setupGestures()
        observeState()
        observeEvents()
        scheduleHudHide()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                volumeReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            )
        }
    }

    /**
     * P-086: assignable remote shortcuts — a TV remote key mapped
     * to an action runs it here. Unassigned keys fall through to
     * the normal handling (nothing changes for the phone UI).
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val action = com.zenoplayer.app.ui.tv.TvRemote.dispatchShortcut(event)
        if (action != null) {
            when (action) {
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.PLAY_PAUSE ->
                    controller.togglePlayPause()
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.STOP ->
                    controller.stop()
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SEEK_FORWARD_10 ->
                    controller.seekBy(10_000)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SEEK_BACK_10 ->
                    controller.seekBy(-10_000)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SEEK_FORWARD_30 ->
                    controller.seekBy(30_000)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SEEK_BACK_30 ->
                    controller.seekBy(-30_000)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.NEXT_EPISODE ->
                    playNextEpisode()
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.PREV_EPISODE ->
                    controller.seekBy(-10_000)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.VOLUME_UP ->
                    controller.setVolumeFraction(
                        (controller.uiState.value.volume + 0.1f).coerceIn(0f, 2f)
                    )
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.VOLUME_DOWN ->
                    controller.setVolumeFraction(
                        (controller.uiState.value.volume - 0.1f).coerceIn(0f, 2f)
                    )
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.MUTE ->
                    controller.setVolumeFraction(0f)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SPEED_UP -> {
                    val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 4f)
                    val cur = controller.uiState.value.speed
                    val idx = speeds.indexOfFirst { it == cur }.let { if (it < 0) 3 else it }
                    controller.setSpeed(speeds[(idx + 1).coerceAtMost(speeds.size - 1)])
                }
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SPEED_DOWN -> {
                    val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 4f)
                    val cur = controller.uiState.value.speed
                    val idx = speeds.indexOfFirst { it == cur }.let { if (it < 0) 3 else it }
                    controller.setSpeed(speeds[(idx - 1).coerceAtLeast(0)])
                }
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.SPEED_RESET ->
                    controller.setSpeed(1f)
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.GO_LIVE ->
                    controller.goLive()
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.BACK -> {
                    if (!locked) finish()
                }
                com.zenoplayer.app.ui.tv.TvRemote.ShortcutAction.EXIT -> finish()
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun setupControls() {
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnPlayPause.setOnClickListener { controller.togglePlayPause() }
        findViewById<View>(R.id.btnPrev).setOnClickListener { controller.seekBy(-10_000) }
        findViewById<View>(R.id.btnNext).setOnClickListener { controller.seekBy(10_000) }
        findViewById<View>(R.id.btnSpeed).setOnClickListener { cycleSpeed() }
        findViewById<View>(R.id.btnSubtitles).setOnClickListener { showSubtitlesDialog() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showAudioDialog() }
        findViewById<View>(R.id.btnMore).setOnClickListener { showMoreDialog() }
        findViewById<View>(R.id.btnLock).setOnClickListener { setLocked(true) }
        findViewById<View>(R.id.btnUnlock).setOnClickListener { setLocked(false) }
        findViewById<View>(R.id.btnCast).setOnClickListener {
            Toast.makeText(this, R.string.cast, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.gestureOverlay).setOnClickListener { toggleHud() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val duration = controller.uiState.value.durationMs
                    if (duration > 0) {
                        timeCurrent.text = formatTime(p.toLong() * duration / 1000)
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                val duration = controller.uiState.value.durationMs
                if (duration > 0) {
                    controller.seekTo((sb?.progress ?: 0).toLong() * duration / 1000)
                }
            }
        })

        volumeBar.max = 200
        volumeBar.progress = (controller.uiState.value.volume * 100).toInt()
        volumeLabel.text = "${volumeBar.progress}%"
        volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    controller.setVolumeFraction(p / 100f)
                    volumeLabel.text = "$p%"
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun setupGestures() {
        val overlay = findViewById<View>(R.id.gestureOverlay)
        GestureHandler(overlay, object : GestureHandler.Callbacks {
            override fun onBrightnessChange(delta: Float) {
                val current = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                val next = GestureHandler.applyBrightness(window, current, delta)
                showFeedback("☀ ${(next * 100).toInt()}%")
            }

            override fun onVolumeChange(delta: Float) {
                val v = (controller.uiState.value.volume + delta * 2).coerceIn(0f, 2f)
                controller.setVolumeFraction(v)
                volumeBar.progress = (v * 100).toInt()
                volumeLabel.text = "${(v * 100).toInt()}%"
                showFeedback("♪ ${(v * 100).toInt()}%")
            }

            override fun onSeekPreview(positionMs: Long) {
                showFeedback(formatTime(positionMs))
            }

            override fun onSeekCommit(positionMs: Long) {
                controller.seekTo(positionMs)
                hideFeedback()
            }

            override fun onSeekBy(deltaMs: Long) {
                controller.seekBy(deltaMs)
                showFeedback(if (deltaMs > 0) "+10 s" else "−10 s")
            }

            override fun onTogglePlayPause() = controller.togglePlayPause()

            override fun onZoomCycle() {
                Toast.makeText(this@PlayerActivity, R.string.zoom, Toast.LENGTH_SHORT).show()
            }

            override fun currentPositionMs(): Long = controller.uiState.value.positionMs
            override fun durationMs(): Long = controller.uiState.value.durationMs
            override fun currentBrightness(): Float =
                window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
            override fun currentVolume(): Float = controller.uiState.value.volume
            override fun isLocked(): Boolean = locked
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            controller.uiState.collect { state ->
                val playing = state.engineState is EngineState.Playing
                btnPlayPause.setImageResource(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play
                )
                engineBadge.text = if (state.engine == EngineId.EXO) "ExoPlayer" else "VLC"
                if (!seeking && state.durationMs > 0) {
                    seekBar.progress = ((state.positionMs * 1000) / state.durationMs).toInt()
                }
                timeCurrent.text = formatTime(state.positionMs)
                timeTotal.text = formatTime(state.durationMs)
                // Orientation: forced landscape for horizontal videos,
                // portrait kept for vertical 9:16 videos.
                if (state.videoWidth > 0 && state.videoHeight > 0) {
                    val landscape = state.videoWidth >= state.videoHeight
                    val want = if (landscape) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }
                    if (requestedOrientation != want) requestedOrientation = want
                }
                if (state.engineState is EngineState.Ended) saveResume(0L)
            }
        }
    }

    private fun observeEvents() {
        controller.onRequestNextEpisode = { playNextEpisode() }
        lifecycleScope.launch {
            controller.events.collect { event ->
                when (event) {
                    is com.zenoplayer.app.player.PlayerController.UiEvent.Toast ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_SHORT).show()
                    is com.zenoplayer.app.player.PlayerController.UiEvent.Error ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_LONG).show()
                    is com.zenoplayer.app.player.PlayerController.UiEvent.SkipNotice ->
                        Toast.makeText(this@PlayerActivity, event.text, Toast.LENGTH_SHORT).show()
                    else -> {}
                }
            }
        }
    }

    private fun playNextEpisode() {
        val seriesId = currentSeriesId ?: return
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            // H14: targeted series query, not dao.byKind("EPISODE")
            // + in-memory filter.
            val episodes = dao.bySeries(seriesId)
            val current = episodes.firstOrNull { it.id == currentItemId }
            val next = episodes.getOrNull(
                (episodes.indexOf(current) + 1).coerceAtLeast(0)
            )
            if (next != null) {
                // C-5: mimeType + headers from the factory.
                val source =
                    com.zenoplayer.app.player.PlaySourceFactory.fromLibraryItem(next)
                controller.play(source)
                currentItemId = next.id
                playerTitle.text = next.title
                // P-038: zap preconnect — warm the socket of the
                // episode AFTER next, so the next zap starts warm.
                val afterNext = episodes.getOrNull(episodes.indexOf(next) + 1)
                if (afterNext != null) {
                    controller.prefetchNeighbors(listOf(afterNext.uri))
                }
            } else {
                Toast.makeText(
                    this@PlayerActivity, R.string.series_done, Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun cycleSpeed() {
        val current = controller.uiState.value.speed
        val idx = SPEEDS.indexOfFirst { it == current }.let { if (it < 0) 3 else it }
        val next = SPEEDS[(idx + 1) % SPEEDS.size]
        controller.setSpeed(next)
        Toast.makeText(
            this,
            getString(R.string.speed_format, next.toString()),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showSubtitlesDialog() {
        val tracks = controller.uiState.value.subtitleTracks
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.no_subtitles, Toast.LENGTH_SHORT).show()
            return
        }
        val names = arrayOf("Aucun") + tracks.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.subtitles)
            .setItems(names) { _, which ->
                controller.selectSubtitleTrack(
                    if (which == 0) null else tracks[which - 1].id
                )
            }
            .show()
    }

    private fun showAudioDialog() {
        val tracks = controller.uiState.value.audioTracks
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.no_audio_tracks, Toast.LENGTH_SHORT).show()
            return
        }
        val names = tracks.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.audio)
            .setItems(names) { _, which ->
                controller.selectAudioTrack(tracks[which].id)
            }
            .show()
    }

    private fun showMoreDialog() {
        val items = arrayOf(
            getString(R.string.engine_exo),
            getString(R.string.engine_vlc),
            getString(R.string.settings),
            getString(R.string.sleep_timer)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.more)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> controller.switchEngine(EngineId.EXO)
                    1 -> controller.switchEngine(EngineId.VLC)
                    2 -> startActivity(Intent(this, SettingsActivity::class.java))
                    3 -> showSleepTimerDialog()
                }
            }
            .show()
    }

    private fun showSleepTimerDialog() {
        val minutes = arrayOf("15", "30", "60", "90")
        AlertDialog.Builder(this)
            .setTitle(R.string.sleep_timer)
            .setItems(minutes) { _, which ->
                // P-070: the timer lives in the controller now (it
                // survives pause/resume and keeps its remaining
                // time) — the dialog only sets the pref + arms it.
                Prefs.sleepTimerMinutes = minutes[which].toInt()
                controller.armSleepTimer()
                Toast.makeText(
                    this,
                    getString(R.string.sleep_timer_set, minutes[which]),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    private fun setLocked(value: Boolean) {
        locked = value
        lockOverlay.visibility = if (value) View.VISIBLE else View.GONE
        topBar.visibility = if (value) View.GONE else View.VISIBLE
        bottomBar.visibility = if (value) View.GONE else View.VISIBLE
        hudVisible = !value
        if (!value) scheduleHudHide()
    }

    private fun toggleHud() {
        if (locked) return
        setHudVisible(!hudVisible)
    }

    private fun setHudVisible(visible: Boolean) {
        hudVisible = visible
        topBar.visibility = if (visible) View.VISIBLE else View.GONE
        bottomBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleHudHide()
    }

    private fun scheduleHudHide() {
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, 3000)
    }

    private fun showFeedback(text: String) {
        feedback.text = text
        feedback.visibility = View.VISIBLE
        handler.removeCallbacks(::hideFeedback)
        handler.postDelayed(::hideFeedback, 1200)
    }

    private fun hideFeedback() {
        feedback.visibility = View.GONE
    }

    private fun saveResume(positionMs: Long) {
        val id = currentItemId ?: return
        lifecycleScope.launch {
            val dao = AppDatabase.get(this@PlayerActivity).libraryDao()
            val item = dao.byId(id) ?: return@launch
            dao.setResume(
                id, positionMs,
                positionMs > 0 && item.durationMs > 0 &&
                    positionMs >= item.durationMs * 0.95
            )
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        bottomBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Auto-PiP (plan §31): shrink to a floating window on Home.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            controller.uiState.value.engineState is EngineState.Playing
        ) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onResume() {
        super.onResume()
        // C-2: re-attach the surface after onPause() detached it
        // (and after a surfaceDestroyed/re-created cycle).
        controller.attachSurface(surfaceView)
    }

    override fun onPause() {
        super.onPause()
        saveResume(controller.currentSnapshot().positionMs)
        controller.updatePlaybackState()
        // C-2: detach the surface when leaving (the engine keeps
        // playing audio in the background service). NOT in PiP —
        // the floating window still needs its surface.
        // isInPictureInPictureMode needs API 26 — guard it (G5).
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            isInPictureInPictureMode
        if (!inPip) {
            controller.attachSurface(null)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(volumeReceiver) } catch (_: Exception) {}
        controller.attachSurface(null)
        handler.removeCallbacks(hideHud)
        super.onDestroy()
    }

    private fun formatTime(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec)
        else "%02d:%02d".format(m, sec)
    }
}
