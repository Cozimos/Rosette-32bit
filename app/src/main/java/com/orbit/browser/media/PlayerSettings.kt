package com.orbit.browser.media

import android.content.Context
import android.content.SharedPreferences

/**
 * The player's remembered choices. Read from storage once (first use), then served from memory;
 * every change is written straight back, so the next start finds it without another read being needed.
 */
object PlayerSettings {
    private const val FILE = "orbit_player_settings"

    @Volatile private var loaded = false
    private var sp: SharedPreferences? = null

    @Volatile var videoHeight: Int = StreamResolver.DEFAULT_VIDEO_HEIGHT
        private set

    /** 0 = low, 1 = middle, 2 = high. */
    @Volatile var audioLevel: Int = 1
        private set

    @Volatile var speed: Float = 1f
        private set

    @Volatile var repeatOne: Boolean = false
        private set

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            videoHeight = p.getInt("vh", StreamResolver.DEFAULT_VIDEO_HEIGHT)
            audioLevel = p.getInt("al", 1).coerceIn(0, 2)
            speed = p.getFloat("sp", 1f)
            repeatOne = p.getBoolean("rp", false)
            sp = p
            loaded = true
        }
    }

    fun setVideoHeight(v: Int) {
        videoHeight = v
        sp?.edit()?.putInt("vh", v)?.apply()
    }

    fun setAudioLevel(v: Int) {
        audioLevel = v.coerceIn(0, 2)
        sp?.edit()?.putInt("al", audioLevel)?.apply()
    }

    fun setSpeed(v: Float) {
        if (v == speed) return
        speed = v
        sp?.edit()?.putFloat("sp", v)?.apply()
    }

    fun setRepeatOne(v: Boolean) {
        if (v == repeatOne) return
        repeatOne = v
        sp?.edit()?.putBoolean("rp", v)?.apply()
    }
}
