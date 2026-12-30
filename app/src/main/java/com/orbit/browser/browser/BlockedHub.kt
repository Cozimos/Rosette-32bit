package com.orbit.browser.browser

/** Lets the page-side popup guard tell the browser screen what it blocked (so it can offer "Open"). */
object BlockedHub {
    @Volatile
    var listener: ((Tab, String) -> Unit)? = null

    fun report(tab: Tab, url: String) {
        listener?.invoke(tab, url)
    }
}
