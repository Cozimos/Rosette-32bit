package com.orbit.browser.tools

import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.lang.ref.WeakReference

/**
 * The page-side end of the ad marker (`OrbitMarker`). The object exists in every page, so
 * each call has to carry the one-time token that [AdMarker] hands to its own script only;
 * calls without it are dropped there.
 */
class MarkerBridge(web: WebView) {

    private val target = WeakReference(web)

    @JavascriptInterface
    fun select(token: String, selector: String, count: Int) {
        AdMarker.current?.onSelect(target.get(), token, selector, count)
    }

    @JavascriptInterface
    fun confirm(token: String, host: String, selector: String) {
        AdMarker.current?.onConfirm(target.get(), token, host, selector)
    }
}
