package com.orbit.browser.newpipe

import android.app.Application
import android.content.Context
import com.orbit.browser.media.StreamResolver
import com.orbit.browser.potoken.PoTokenProviderImpl
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.extractor.MediaFormat
import com.orbit.browser.net.RequestPolicy
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube through NewPipeExtractor (the engine of NewPipe / PipePipe). Bot checks are met with the
 * same web-client proof-of-origin token NewPipe makes in a hidden WebView (see [PoTokenProviderImpl]).
 */
class NewPipeBackend(private val app: Application) : StreamResolver.Backend {

    @Volatile private var ready = false

    /**
     * One extraction (and token generation) at a time. The token generator lives in a WebView that is closed
     * and rebuilt when it expires; a second thread using it at that moment can crash the app.
     */
    private val extractLock = Any()
    private val cache = ConcurrentHashMap<String, Pair<Long, StreamResolver.Resolved>>()

    @Synchronized
    private fun ensure() {
        if (ready) return
        NewPipeEnv.app = app
        NewPipe.init(DownloaderImpl.init(null), Localization.DEFAULT, ContentCountry.DEFAULT)
        YoutubeStreamExtractor.setPoTokenProvider(PoTokenProviderImpl)
        ready = true
    }

    /**
     * Priority one for a page: a YouTube link the extractor reads. This runs on the UI thread for every address, so
     * it only looks at the address (no service tables are touched); the extractor itself decides in resolve().
     */
    override fun isResolvable(url: String): Boolean {
        // Other sites are covered by the page's own video files (assets/orbit_media.js).
        return videoId(url) != null
    }

    /** Primes the extractor and the token generator while the person is still looking at the page. */
    override fun warmUp(ctx: Context, pageUrl: String) {
        val id = videoId(pageUrl) ?: return // only YouTube has slow first-time work (the token)
        if (warmed.put(id, true) != null) return
        Thread {
            try {
                synchronized(extractLock) {
                    ensure()
                    PoTokenProviderImpl.getWebClientPoToken(id)
                }
            } catch (_: Throwable) {
            }
        }.apply { name = "orbit-ytwarm"; isDaemon = true }.start()
    }

    override fun resolve(ctx: Context, pageUrl: String, tier: Int): StreamResolver.Resolved {
        val id = videoId(pageUrl)
        val url = if (id != null) "https://www.youtube.com/watch?v=$id" else pageUrl
        // The request's fingerprint: which attempt, which address, signed in or not (a login changes the answer).
        val key = "$tier|$url|" + if (id != null && YoutubeAuth.signedIn()) "in" else "anon"
        cache[key]?.let { if (System.currentTimeMillis() - it.first < TTL_MS) return it.second }
        // Failed a moment ago: do not ask YouTube again yet (repeated asking only gets the client flagged).
        val wait = RequestPolicy.pages.waitMs(key)
        if (wait > 0) {
            throw IOException(RequestPolicy.pages.note(key).ifEmpty { "failed a moment ago" } + " (again in " + (wait / 1000 + 1) + " s)")
        }
        try {
            val r = synchronized(extractLock) {
                ensure()
                val service = if (id != null) ServiceList.YouTube else NewPipe.getServiceByUrl(url)
                val info = StreamInfo.getInfo(service, url)
                map(info, service.serviceId == ServiceList.YouTube.serviceId, id)
            }
            if (cache.size > 24) cache.clear()
            cache[key] = System.currentTimeMillis() to r
            RequestPolicy.pages.ok(key)
            return r
        } catch (t: Throwable) {
            // Only "the site said no" is remembered; a missing connection is not held against the page.
            if (t is org.schabi.newpipe.extractor.exceptions.ExtractionException) {
                RequestPolicy.pages.fail(key, t.message.orEmpty().lines().firstOrNull { it.isNotBlank() }.orEmpty().take(120))
            }
            throw t
        }
    }

    private fun heightOf(v: VideoStream): Int {
        if (v.height > 0) return v.height
        // The extractor did not parse the size: read it from the label ("720p", "1080p60").
        return Regex("(\\d{3,4})p").find(v.resolution.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun isAv1(v: VideoStream) = v.codec.orEmpty().startsWith("av01")

    /** A timedtext link as WebVTT (the player reads it everywhere), with the token YouTube asks for. */
    private fun vttLink(url: String, pot: String?): String {
        val base = url.substringBefore('#')
        val q = base.substringAfter('?', "").split('&').filter { it.isNotEmpty() && it.substringBefore('=') != "fmt" }.toMutableList()
        q.add("fmt=vtt")
        if (pot != null && q.none { it.startsWith("pot=") }) q.add("pot=" + android.net.Uri.encode(pot))
        if (pot != null && q.none { it.startsWith("c=") }) q.add("c=WEB")
        return base.substringBefore('?') + "?" + q.joinToString("&")
    }

    private fun map(info: StreamInfo, youtube: Boolean, videoId: String?): StreamResolver.Resolved {
        val title = info.name.orEmpty()
        val dur = info.duration
        val live = info.streamType == StreamType.LIVE_STREAM
        val hls = info.hlsUrl?.takeIf { it.isNotBlank() }
        if (live && hls != null) {
            return StreamResolver.Resolved(
                title, StreamResolver.Stream(hls, hls = true, extra = NpStream(null, hls, dur, youtube)), null, true, true
            )
        }

        val max = StreamResolver.MAX_HEIGHT
        val audios = info.audioStreams.filter { it.content.isNotBlank() }
        val audioCmp = compareBy<AudioStream>({ rank(it) }, { it.averageBitrate })

        fun st(s: org.schabi.newpipe.extractor.stream.Stream, h: Int = 0, kbps: Int = 0, sound: Boolean = false) =
            StreamResolver.Stream(
                s.content,
                if (youtube) emptyMap() else mapOf("User-Agent" to DownloaderImpl.USER_AGENT),
                h,
                s.deliveryMethod == DeliveryMethod.HLS,
                s.format?.suffix.orEmpty(),
                NpStream(s, null, dur, youtube),
                kbps,
                sound
            )

        // Sound: the original track, one entry per bitrate, lowest first.
        val topRank = audios.maxOfOrNull { rank(it) } ?: 0
        val audioOptions = audios.filter { rank(it) == topRank }
            .distinctBy { (it.format?.suffix ?: "") + it.averageBitrate }
            .sortedBy { it.averageBitrate }
            .map { st(it, 0, it.averageBitrate) }
        val audioAny = audios.filter { rank(it) == topRank }.let { top -> top.filter { it.format == MediaFormat.M4A }.ifEmpty { top } }.maxWithOrNull(audioCmp)

        // Video: every height on offer, whichever kind of stream carries it. Video-only (with a sound stream
        // to join) first, a stream that already has sound for the heights that are missing. AV1 is left out
        // when anything else exists (many phones cannot decode it).
        val adaptiveAll = info.videoOnlyStreams.filter { it.content.isNotBlank() }
        val adaptive = adaptiveAll.filter { !isAv1(it) }.ifEmpty { adaptiveAll }
        val adaptiveByHeight = adaptive.groupBy { heightOf(it) }.filterKeys { it in 1..max }.mapValues { (_, same) ->
            same.maxWith(
                compareBy<VideoStream>(
                    { if (it.format == MediaFormat.MPEG_4) 1 else 0 },
                    { if (it.codec.orEmpty().startsWith("avc1")) 1 else 0 },
                    { it.bitrate }
                )
            )
        }
        val muxedByHeight = info.videoStreams.filter { it.content.isNotBlank() }
            .groupBy { heightOf(it) }.filterKeys { it in 1..max }
            .mapValues { (_, same) -> same.maxBy { it.bitrate } }
        val options = ArrayList<StreamResolver.Stream>()
        for (h in (adaptiveByHeight.keys + muxedByHeight.keys).toSortedSet()) {
            val adaptiveStream = adaptiveByHeight[h]
            val hasCompatibleAudio = adaptiveStream != null && audios.any { rank(it) == topRank &&
                StreamResolver.sameFamily(adaptiveStream.format?.suffix.orEmpty(), it.format?.suffix.orEmpty())
            }
            // Do not offer an adaptive video/audio pair that the player cannot merge.
            // Prefer a muxed stream at the same resolution as a reliable fallback.
            if (adaptiveStream != null && hasCompatibleAudio) {
                options.add(st(adaptiveStream, h))
            } else {
                muxedByHeight[h]?.let { options.add(st(it, h, 0, true)) }
            }
        }

        val subPot = if (youtube && videoId != null) {
            runCatching { PoTokenProviderImpl.getWebClientPoToken(videoId)?.playerRequestPoToken }.getOrNull()
        } else null
        val subs = info.subtitles.orEmpty().mapNotNull { sub ->
            if (sub.content.isBlank() || !sub.isUrl) return@mapNotNull null
            val timedtext = youtube && sub.content.contains("/api/timedtext")
            val mime = if (timedtext) "text/vtt" else when (sub.format) {
                MediaFormat.VTT -> "text/vtt"
                MediaFormat.SRT -> "application/x-subrip"
                MediaFormat.TTML -> "application/ttml+xml"
                else -> null
            } ?: return@mapNotNull null
            val name = sub.displayLanguageName.orEmpty().ifEmpty { sub.languageTag.orEmpty() }
            StreamResolver.Subtitle(
                if (timedtext) vttLink(sub.content, subPot) else sub.content,
                sub.languageTag.orEmpty(),
                if (sub.isAutoGenerated) "$name (auto)" else name, mime
            )
        }.sortedBy { it.label.endsWith("(auto)") }.take(30)

        return when {
            options.isNotEmpty() -> {
                val best = options.last()
                val sound = if (best.hasAudio) audioAny?.let { st(it, 0, it.averageBitrate) }
                else (audioOptions.filter { StreamResolver.sameFamily(best.ext, it.ext) }.ifEmpty { audioOptions }).lastOrNull()
                StreamResolver.Resolved(title, best, sound, best.hasAudio, false, options, audioOptions, subs)
            }
            // The list could not be read: an adaptive playlist, whose levels the player lists itself.
            hls != null -> StreamResolver.Resolved(
                title,
                StreamResolver.Stream(
                    hls, if (youtube) emptyMap() else mapOf("User-Agent" to DownloaderImpl.USER_AGENT),
                    0, true, "", NpStream(null, hls, dur, youtube)
                ),
                audioOptions.lastOrNull(), true, false, emptyList(), audioOptions, subs
            )
            audioAny != null -> StreamResolver.Resolved(
                title, null, st(audioAny, 0, audioAny.averageBitrate), false, false, emptyList(), audioOptions, subs
            )
            else -> throw IOException("no playable stream")
        }
    }

    /**
     * Original track first, auto dubs last. The link's xtags and the track id (".4" original,
     * ".10" auto dub) are read too, for answers where the track type is missing.
     */
    private fun rank(s: AudioStream): Int {
        val tag = ACONT.find(android.net.Uri.decode(s.content))?.groupValues?.get(1)?.lowercase()
        val id = s.audioTrackId.orEmpty()
        return when {
            tag == "original" -> 5
            tag == "dubbed-auto" || id.endsWith(".10") -> 0
            tag != null -> 1
            s.audioTrackType == AudioTrackType.ORIGINAL || id.endsWith(".4") ||
                s.audioTrackName.orEmpty().contains("original", true) -> 4
            s.audioTrackType == null -> 3
            s.audioTrackType == AudioTrackType.DUBBED -> 2
            else -> 1
        }
    }

    companion object {
        private const val TTL_MS = 20 * 60 * 1000L
        private val warmed = ConcurrentHashMap<String, Boolean>()
        private val ACONT = Regex("acont=([a-z-]+)", RegexOption.IGNORE_CASE)
        private val ID = Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/live/|/embed/)([A-Za-z0-9_-]{11})")
        private val HOST = Regex(
            "^https?://([a-z0-9-]+\\.)*(youtube\\.com|youtu\\.be|youtube-nocookie\\.com)/", RegexOption.IGNORE_CASE
        )

        fun videoId(url: String): String? =
            if (HOST.containsMatchIn(url)) ID.find(url)?.groupValues?.get(1) else null
    }
}
