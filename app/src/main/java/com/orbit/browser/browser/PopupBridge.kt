package com.orbit.browser.browser

import android.webkit.JavascriptInterface
import com.orbit.browser.adblock.AdblockService
import com.orbit.browser.data.Prefs
import com.orbit.browser.util.UrlUtils

/** `OrbitPG`: the page-side popup guard (assets/orbit_popup_guard.js) asks it what to allow. */
class PopupBridge(
    private val tab: Tab,
    private val prefs: Prefs,
    private val adblock: AdblockService
) {
    private val guard = PopupGuard.shared

    @JavascriptInterface
    fun exempt(): Boolean = !prefs.popupBlock || tab.allowlisted

    /** true = block this window / link jump. */
    @JavascriptInterface
    fun popup(url: String?, flags: Int): Boolean {
        if (url == null || url.length > 4096 || exempt()) return false
        return try {
            val src = tab.pageUrl.takeIf { UrlUtils.isHttp(it) } ?: "https://local.invalid/"
            val listHit = guard.knownPopNetwork(url) ||
                (prefs.adBlockEnabled && adblock.engine.blocks(url, src, "popup"))
            val v = guard.assessOpen(url, UrlUtils.host(tab.pageUrl), flags, listHit, false)
            if (v.block) {
                        BlockedHub.report(tab, url)
            }
            v.block
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun clicked(href: String?) {
        if (href != null && href.length <= 4096) {
            guard.interactiveTap(tab.id)
            guard.click(tab.id, href)
        }
    }

    @JavascriptInterface
    fun tappedInteractive() = guard.interactiveTap(tab.id)

    @JavascriptInterface
    fun note(kind: Int) = Unit
}
