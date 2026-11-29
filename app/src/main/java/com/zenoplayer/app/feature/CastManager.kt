package com.zenoplayer.app.feature

import android.content.Context
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import android.net.Uri

/**
 * Chromecast (plan §30, P0): cast the current video to a TV.
 * The Cast button appears only when a Cast device is on the network
 * (CastContext discovery); casting is off by default in Settings and
 * the user enables it explicitly.
 */
class CastManager(private val context: Context) {

    private var castContext: CastContext? = null
    private var session: CastSession? = null

    var onSessionChanged: ((Boolean) -> Unit)? = null

    fun init() {
        try {
            castContext = CastContext.getSharedInstance(context)
            castContext?.sessionManager?.addSessionManagerListener(
                object : SessionManagerListener<CastSession> {
                    override fun onSessionStarted(s: CastSession, id: String) {
                        session = s
                        onSessionChanged?.invoke(true)
                    }

                    override fun onSessionEnded(s: CastSession, error: Int) {
                        session = null
                        onSessionChanged?.invoke(false)
                    }

                    override fun onSessionResuming(s: CastSession, id: String) {
                        session = s
                        onSessionChanged?.invoke(true)
                    }

                    override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) {
                        session = s
                        onSessionChanged?.invoke(true)
                    }

                    override fun onSessionResumeFailed(s: CastSession, error: Int) {
                        session = null
                        onSessionChanged?.invoke(false)
                    }

                    override fun onSessionStarting(s: CastSession) {}
                    override fun onSessionStartFailed(s: CastSession, error: Int) {}
                    override fun onSessionEnding(s: CastSession) {}
                    override fun onSessionSuspended(s: CastSession, reason: Int) {}
                },
                CastSession::class.java
            )
        } catch (_: Exception) {
            castContext = null
        }
    }

    fun isCasting(): Boolean = session?.isConnected == true

    fun cast(url: String, title: String, posterUrl: String?, positionMs: Long) {
        val client: RemoteMediaClient = session?.remoteMediaClient ?: return
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, title)
            posterUrl?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val mediaInfo = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType("videos/mp4")
            .setMetadata(metadata)
            .build()
        client.load(
            MediaLoadRequestData.Builder()
                .setMediaInfo(mediaInfo)
                .setCurrentTime(positionMs)
                .setAutoplay(true)
                .build()
        )
    }

    fun stop() {
        session?.remoteMediaClient?.stop()
        castContext?.sessionManager?.endCurrentSession(true)
    }
}
