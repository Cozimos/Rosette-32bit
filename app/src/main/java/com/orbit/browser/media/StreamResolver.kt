package com.orbit.browser.media

import android.content.Context
import com.orbit.browser.R

/**
 * Turns a page URL (YouTube and similar) into playable stream links. The extractor itself
 * (PipePipeExtractor) plugs in through [Backend]; without one, only direct video files work.
 */
object StreamResolver {
    const val MAX_HEIGHT = 1080
    const val DEFAULT_VIDEO_HEIGHT = 360

    /** The stream for [height]: the best one not above it, else the lowest on offer. */
    fun pickVideo(r: Resolved, height: Int): Stream? =
        r.videos.lastOrNull { it.height <= height } ?: r.videos.firstOrNull() ?: r.video

    /** [level] 0 = lowest, 1 = middle, 2 = highest bitrate; for a video-only stream, one that can join it. */
    fun pickAudio(r: Resolved, level: Int, forVideo: Stream? = null): Stream? {
        var list = r.audios
        if (forVideo != null && !r.muxed && !forVideo.hasAudio) {
            list = list.filter { sameFamily(forVideo.ext, it.ext) }
        }
        if (list.isEmpty()) return if (forVideo == null) r.audio else null
        return when (level) {
            0 -> list.first()
            2 -> list.last()
            else -> list[list.size / 2]
        }
    }

    /** mp4 video joins m4a sound; WebM joins WebM. */
    fun sameFamily(video: String, audio: String): Boolean =
        if (video == "mp4") audio == "m4a" || audio == "mp4" else audio == "webm" || audio == "opus"

    /** Which of 0 / 1 / 2 an audio stream is among [list] (list sorted low to high). */
    fun audioLevelOf(list: List<Stream>, s: Stream): Int {
        val i = list.indexOf(s)
        return when {
            i <= 0 -> 0
            i == list.size - 1 -> 2
            else -> 1
        }
    }

    class Stream(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val height: Int = 0,
        val hls: Boolean = false,
        /** File suffix without dot (m4a, mp4, webm ...), used to name downloads. */
        val ext: String = "",
        /** The extractor's own stream object (see NpStream); the player and the saver use it. */
        val extra: Any? = null,
        /** Audio bitrate in kbit/s (0 = unknown). */
        val bitrate: Int = 0,
        /** A video that already carries its sound (plays alone). */
        val hasAudio: Boolean = false
    )

    /** A subtitle track the page offers. [mime] is a text MIME type the player can read. */
    class Subtitle(val url: String, val lang: String, val label: String, val mime: String)

    /** [video] is video-only, or a muxed stream when [muxed]; [audio] is the best audio-only stream. */
    class Resolved(
        val title: String,
        val video: Stream?,
        val audio: Stream?,
        val muxed: Boolean,
        val live: Boolean,
        /** One stream per quality, lowest first (empty when the site offers no choice). */
        val videos: List<Stream> = emptyList(),
        val audios: List<Stream> = emptyList(),
        val subtitles: List<Subtitle> = emptyList()
    )

    interface Backend {
        fun isResolvable(url: String): Boolean

        /** Blocks: runs on a background thread. [tier] 0 = normal, higher = another client after a 403. */
        fun resolve(ctx: Context, pageUrl: String, tier: Int): Resolved

        /** Gets slow first-time work done in the background while the page is on screen. */
        fun warmUp(ctx: Context, pageUrl: String) {}
    }

    @Volatile
    var backend: Backend? = null

    fun isResolvable(url: String?): Boolean = !url.isNullOrEmpty() && backend?.isResolvable(url) == true

    fun warmUp(ctx: Context, pageUrl: String) {
        backend?.warmUp(ctx.applicationContext, pageUrl)
    }

    fun resolve(ctx: Context, pageUrl: String, tier: Int = 0): Resolved {
        val b = backend ?: throw IllegalStateException(ctx.getString(R.string.media_no_extractor))
        return b.resolve(ctx.applicationContext, pageUrl, tier)
    }
}
