package com.zenoplayer.app

import android.app.Application
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.report.ErrorReporter

/**
 * Zeno Player — application class.
 * Installs the global crash handler (error reports go to the Zeno
 * crash-report server, same family endpoint as Zeno Play, with
 * app="zeno-player" so reports are separable), and warms the Room
 * database lazily on first use.
 */
class ZenoPlayerApp : Application() {

    override fun onCreate() {
        super.onCreate()
        ErrorReporter.init(BuildConfig.VERSION_NAME)
        Prefs.init(this)
    }

    companion object {
        val db: AppDatabase by lazy {
            AppDatabase.get(instance)
        }

        /** The single PlayerController — one engine, one surface, one
         *  MediaSession. Owned by the Application so the PlayerActivity
         *  and the PlaybackService share the same instance. */
        val controller: com.zenoplayer.app.player.PlayerController by lazy {
            com.zenoplayer.app.player.PlayerController(instance)
        }

        lateinit var instance: ZenoPlayerApp
            private set
    }

    init {
        instance = this
    }
}
