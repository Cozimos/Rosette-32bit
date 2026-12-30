package com.orbit.browser.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.widget.Toast
import com.orbit.browser.R
import com.orbit.browser.browser.Tab
import java.util.concurrent.Executors

/** A video found on a page: a <video> source, a sniffed .mp4/.webm/.m3u8/.mpd request, or the page itself. */
class PageMedia(val url: String, val title: String, val page: String) {
    private val path: String get() = runCatching { Uri.parse(url).path }.getOrNull().orEmpty().lowercase()

    /** The page of a video that yt-dlp has to look up (YouTube and similar). */
    val resolve: Boolean get() = StreamResolver.isResolvable(url)

    /** HLS / DASH manifests play fine but cannot be saved as a single file. */
    val isStream: Boolean get() = path.endsWith(".m3u8") || path.endsWith(".mpd")

    fun label(): String {
        val name = runCatching { Uri.parse(url).lastPathSegment }.getOrNull().orEmpty()
        val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
        return name.ifEmpty { host }.ifEmpty { url }.let { if (it.length > 60) it.take(57) + "…" else it }
    }
}

object MediaHub {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "orbit-resolve").apply { isDaemon = true } }
    private const val PAUSE_JS =
        "document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}})"

    /** Set by the browser activity; called (any thread) when a tab found a new video. */
    @Volatile
    var onChanged: ((Tab) -> Unit)? = null

    fun add(tab: Tab, item: PageMedia) {
        val list = tab.mediaItems
        if (list.any { it.url == item.url }) return
        if (list.size >= 12) list.removeAt(0)
        list.add(item)
        onChanged?.invoke(tab)
    }

    /**
     * Plays [item]: video in Orbit Player, or sound only in the background ([audioOnly]).
     * Pages that need yt-dlp are looked up first. Must run on the UI thread.
     */
    fun open(context: Context, tab: Tab, item: PageMedia, startMs: Long = 0L, audioOnly: Boolean = false) {
        val app = context.applicationContext
        PlayerSettings.init(app)
        val web = tab.webView
        // The page must not keep playing under the player.
        web?.evaluateJavascript(PAUSE_JS, null)
        if (item.resolve) {
            Toast.makeText(app, R.string.media_preparing, Toast.LENGTH_SHORT).show()
            val page = item.url
            val title = item.title
            pool.execute {
                try {
                    val res = StreamResolver.resolve(app, page, 0)
                    main.post {
                        try {
                            launch(app, PlayRequest.of(res, title, page, audioOnly, 0, startMs))
                        } catch (t: Throwable) {
                            toastResolveFailed(app, t)
                        }
                    }
                } catch (t: Throwable) {
                    // The extractor is the first choice; a video file the page itself showed is the second.
                    val fallback = tab.mediaItems.firstOrNull { !it.resolve }
                    main.post {
                        if (fallback != null) {
                            try {
                                openDirect(app, tab, fallback, startMs, audioOnly)
                            } catch (t2: Throwable) {
                                toastResolveFailed(app, t2)
                            }
                        } else {
                            toastResolveFailed(app, t)
                        }
                    }
                }
            }
            return
        }
        openDirect(app, tab, item, startMs, audioOnly)
    }

    /** Looks [page] up in the background; [onDone] runs on the UI thread. Shows the reason when it fails. */
    fun resolve(context: Context, page: String, onDone: (StreamResolver.Resolved) -> Unit) {
        val app = context.applicationContext
        pool.execute {
            val res = try {
                StreamResolver.resolve(app, page, 0)
            } catch (t: Throwable) {
                main.post { toastResolveFailed(app, t) }
                null
            }
            if (res != null) {
                main.post {
                    try {
                        onDone(res)
                    } catch (t: Throwable) {
                        // The callback builds the quality dialog on the UI thread. A dead activity
                        // (BadTokenException) or any other failure here must not take the whole app down.
                        toastResolveFailed(app, t)
                    }
                }
            }
        }
    }

    /** The "could not get the video" toast; application context, runs on the UI thread. */
    private fun toastResolveFailed(app: Context, t: Throwable) {
        val msg = t.message.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty().take(140)
        Toast.makeText(app, app.getString(R.string.media_resolve_failed, msg), Toast.LENGTH_LONG).show()
    }

    private fun openDirect(app: Context, tab: Tab, item: PageMedia, startMs: Long, audioOnly: Boolean) {
        val headers = HashMap<String, String>()
        if (item.page.isNotEmpty()) headers["Referer"] = item.page
        if (!tab.incognito) {
            runCatching { CookieManager.getInstance().getCookie(item.url) }.getOrNull()?.let { headers["Cookie"] = it }
        }
        tab.webView?.settings?.userAgentString?.let { headers["User-Agent"] = it }
        val stream = StreamResolver.Stream(item.url, headers, 0, item.url.substringBefore('?').endsWith(".m3u8", true))
        launch(app, PlayRequest(item.title, stream, null, true, audioOnly, "p_" + item.url.hashCode(), startMs = startMs))
    }

    private fun launch(app: Context, r: PlayRequest) {
        try {
            PlaybackService.play(app, r)
        } catch (t: Throwable) {
            Toast.makeText(app, R.string.player_error, Toast.LENGTH_LONG).show()
            return
        }
        if (r.audioOnly) {
            Toast.makeText(app, R.string.media_bg, Toast.LENGTH_SHORT).show()
        } else {
            try {
                app.startActivity(Intent(app, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {
            }
        }
    }
}
