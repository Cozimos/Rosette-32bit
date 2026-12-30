package com.orbit.browser.downloads

import com.orbit.browser.browser.PopupGuard
import okhttp3.Interceptor

/** Tag on a request whose hand-attached Cookie header belongs to one site only. */
internal class CookieHome(val host: String) {
    companion object {
        fun of(url: String): CookieHome =
            CookieHome(runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase())
    }
}

/** Drops a hand-attached Cookie header once a redirect hop leaves the site it was meant for. */
internal object CookieGuard {
    private fun sameSite(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val g = PopupGuard.shared
        val ra = g.registrable(a)
        return ra.isNotEmpty() && ra == g.registrable(b)
    }

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val home = req.tag(CookieHome::class.java)
        if (home != null && req.header("Cookie") != null && !sameSite(req.url.host.lowercase(), home.host)) {
            chain.proceed(req.newBuilder().removeHeader("Cookie").build())
        } else chain.proceed(req)
    }
}
