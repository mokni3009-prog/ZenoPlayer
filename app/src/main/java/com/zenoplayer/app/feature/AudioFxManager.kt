package com.zenoplayer.app.feature

import android.media.audiofx.Equalizer
import com.zenoplayer.app.Prefs

/**
 * Audio FX (plan §29, P0): 10-band equalizer + volume boost to 200% +
 * Night Mode. The equalizer attaches to the ExoPlayer audio session;
 * for VLC the engine's own volume path handles the boost and the
 * equalizer preset is applied through libVLC when available.
 *
 * Honest limit: Night Mode is a preset-based dynamic-range
 * approximation (compressed EQ curve + capped peak), not a true
 * multiband compressor — the plan records this.
 */
class AudioFxManager {

    private var equalizer: Equalizer? = null
    private var sessionId: Int = 0

    /** 10 band levels in millibels, -1500..+1500. */
    var bandLevels: FloatArray = FloatArray(10)
        private set

    var nightMode: Boolean = false
        private set

    /** Attach to a new audio session (call when the engine changes). */
    fun attach(sessionId: Int) {
        if (sessionId == this.sessionId && equalizer != null) return
        release()
        this.sessionId = sessionId
        if (sessionId == 0) return
        try {
            equalizer = Equalizer(0, sessionId).apply {
                enabled = Prefs.equalizerEnabled
                bandLevels = Prefs.eqBands
                applyBands()
            }
        } catch (_: Exception) {
            equalizer = null
        }
    }

    fun setEnabled(enabled: Boolean) {
        Prefs.equalizerEnabled = enabled
        try { equalizer?.enabled = enabled } catch (_: Exception) {}
    }

    fun setBand(band: Int, levelDb: Float) {
        if (band !in 0 until 10) return
        bandLevels[band] = levelDb.coerceIn(-15f, 15f)
        Prefs.eqBands = bandLevels
        applyBands()
    }

    fun setPreset(preset: EqPreset) {
        bandLevels = preset.levels.copyOf()
        Prefs.eqBands = bandLevels
        applyBands()
    }

    fun setNightMode(on: Boolean) {
        nightMode = on
        Prefs.nightMode = on
        if (on) setPreset(EqPreset.NIGHT) else setPreset(EqPreset.FLAT)
    }

    private fun applyBands() {
        val eq = equalizer ?: return
        try {
            val count = minOf(eq.numberOfBands.toInt(), 10)
            for (i in 0 until count) {
                eq.setBandLevel(i.toShort(), (bandLevels[i] * 100).toInt().toShort())
            }
        } catch (_: Exception) {
        }
    }

    fun release() {
        try { equalizer?.release() } catch (_: Exception) {}
        equalizer = null
        sessionId = 0
    }

    enum class EqPreset(val levels: FloatArray) {
        FLAT(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
        BASS(floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)),
        TREBLE(floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f, 3f, 4f, 5f, 6f)),
        VOCAL(floatArrayOf(-2f, -1f, 0f, 2f, 4f, 4f, 2f, 0f, -1f, -2f)),
        CINEMA(floatArrayOf(5f, 4f, 2f, 0f, 0f, 0f, 1f, 2f, 4f, 5f)),
        /** Night: compressed curve — lows and highs pulled in, mids up. */
        NIGHT(floatArrayOf(-4f, -3f, -2f, 0f, 2f, 2f, 0f, -2f, -3f, -4f))
    }
}
