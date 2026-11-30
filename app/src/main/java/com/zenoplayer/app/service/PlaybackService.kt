package com.zenoplayer.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.zenoplayer.app.R
import com.zenoplayer.app.ZenoPlayerApp
import com.zenoplayer.app.player.EngineState
import com.zenoplayer.app.report.ErrorReporter
import com.zenoplayer.app.ui.PlayerActivity

/**
 * Foreground playback service (plan §10): one MediaSession + one
 * notification, owned by the PlayerController. The service keeps
 * playback alive in the background and lets the user control it from
 * the notification (play/pause, ±10 s, close).
 */
class PlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "zeno_player_playback"
        const val NOTIF_ID = 1001
        const val ACTION_PLAY = "com.zenoplayer.app.PLAY"
        const val ACTION_PAUSE = "com.zenoplayer.app.PAUSE"
        const val ACTION_TOGGLE = "com.zenoplayer.app.TOGGLE"
        const val ACTION_FWD = "com.zenoplayer.app.FWD"
        const val ACTION_BACK = "com.zenoplayer.app.BACK"
        const val ACTION_CLOSE = "com.zenoplayer.app.CLOSE"
        const val EXTRA_START = "start_service"

        fun start(context: Context) {
            val intent = Intent(context, PlaybackService::class.java)
                .putExtra(EXTRA_START, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val controller
        get() = ZenoPlayerApp.controller

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        // §16a: playback-session marker — present at the next start
        // iff this session ends while playback is active (crash /
        // kill). Technical context only (engine, live/VOD). The
        // controller also marks on play() and clears on stop(); the
        // service mirrors it for its own lifecycle.
        val state = controller.uiState.value
        ErrorReporter.markPlaybackSessionActive(
            this, state.engine.name, state.isLive
        )
    }

    override fun onDestroy() {
        // Clean service stop — the session ended normally.
        ErrorReporter.clearPlaybackSessionMarker(this)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> controller?.togglePlayPause()
            ACTION_PLAY -> controller?.playResume()
            ACTION_PAUSE -> controller?.pause()
            ACTION_FWD -> controller?.seekBy(10_000)
            ACTION_BACK -> controller?.seekBy(-10_000)
            ACTION_CLOSE -> {
                controller?.stop()
                ErrorReporter.clearPlaybackSessionMarker(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        startForeground(NOTIF_ID, buildNotification())
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_desc) }
        nm.createNotificationChannel(channel)
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun buildNotification(): Notification {
        val c = ZenoPlayerApp.controller
        val state = c?.uiState?.value
        val playing = state?.engineState is EngineState.Playing
        val openIntent = Intent(this, PlayerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val content = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(state?.title ?: getString(R.string.app_name))
            .setContentText(
                if (state?.isLive == true) getString(R.string.live_badge)
                else getString(R.string.app_name)
            )
            .setContentIntent(content)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_rewind,
                getString(R.string.seek_back),
                actionIntent(ACTION_BACK)
            )
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) getString(R.string.pause) else getString(R.string.play),
                actionIntent(ACTION_TOGGLE)
            )
            .addAction(
                R.drawable.ic_forward,
                getString(R.string.seek_forward),
                actionIntent(ACTION_FWD)
            )
            .addAction(
                R.drawable.ic_close,
                getString(R.string.close),
                actionIntent(ACTION_CLOSE)
            )
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 2)
                    .setMediaSession(
                        c?.getMediaSession()?.sessionToken?.let {
                            android.support.v4.media.session.MediaSessionCompat.Token.fromToken(it)
                        }
                    )
            )
            .build()
    }
}

/** Notification action receiver (kept separate for manifest clarity). */
class PlaybackActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val serviceIntent = Intent(context, PlaybackService::class.java)
            .setAction(intent.action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }
}
