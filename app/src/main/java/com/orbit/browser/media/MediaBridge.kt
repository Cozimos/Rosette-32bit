package com.orbit.browser.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import com.orbit.browser.browser.Tab
import com.orbit.browser.data.Prefs
import com.orbit.browser.util.UrlUtils

/** `OrbitVideo`: reports videos found by assets/orbit_media.js and handles "open in player". */
class MediaBridge(
    private val context: Context,
    private val tab: Tab,
    private val prefs: Prefs
) {
    private val ui = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun found(url: String?, title: String?, page: String?) {
        if (!prefs.mediaDetect || url == null || url.length > 2048 || !UrlUtils.isHttp(url)) return
        MediaHub.add(tab, PageMedia(url, title.orEmpty(), page.orEmpty()))
    }

    @JavascriptInterface
    fun takeover(): Boolean = prefs.videoTakeover

    @JavascriptInterface
    fun play(url: String?, title: String?, page: String?, posSec: Double) {
        if (!prefs.videoTakeover || url == null || url.length > 2048 || !UrlUtils.isHttp(url)) return
        val ms = if (posSec.isNaN() || posSec < 0) 0L else (posSec * 1000).toLong()
        ui.post { MediaHub.open(context, tab, PageMedia(url, title.orEmpty(), page.orEmpty()), ms) }
    }
}
