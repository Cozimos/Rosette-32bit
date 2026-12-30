package com.orbit.browser.newpipe

import android.webkit.CookieManager
import java.security.MessageDigest

/**
 * Lets the extractor use the YouTube account the person signed in to inside Orbit: the browser's cookies, and
 * the SAPISID authorization header (as the YouTube web page itself sends it). Only web-client requests get it;
 * phone / TV client requests and anonymous use stay exactly as the extractor built them.
 */
object YoutubeAuth {
    private fun cookieString(): String =
        try {
            CookieManager.getInstance().getCookie("https://www.youtube.com").orEmpty()
        } catch (_: Throwable) {
            ""
        }

    private fun values(cookie: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (part in cookie.split(";")) {
            val i = part.indexOf('=')
            if (i > 0) m[part.substring(0, i).trim()] = part.substring(i + 1).trim()
        }
        return m
    }

    /** True when the browser holds a signed-in YouTube session. */
    fun signedIn(): Boolean {
        val v = values(cookieString())
        return !v["SAPISID"].isNullOrEmpty() || !v["__Secure-3PAPISID"].isNullOrEmpty()
    }

    @JvmStatic
    fun apply(url: String, extractorHeaders: Map<String, List<String>>, b: okhttp3.Request.Builder) {
        val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().lowercase()
        if (host != "youtube.com" && !host.endsWith(".youtube.com")) return
        val cookie = cookieString()
        if (cookie.isEmpty()) return
        val v = values(cookie)
        val sapisid = v["SAPISID"] ?: v["__Secure-3PAPISID"]
        if (sapisid.isNullOrEmpty()) return // not signed in
        fun header(name: String) =
            extractorHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
        val ua = header("User-Agent").orEmpty()
        if (ua.contains("com.google.") || ua.contains("Cobalt") || ua.contains("SMART-TV")) return
        val client = header("X-YouTube-Client-Name")
        if (client != null && client != "1" && client != "2") return

        val own = extractorHeaders.entries.firstOrNull { it.key.equals("Cookie", true) }
            ?.value?.joinToString("; ").orEmpty()
        b.header("Cookie", if (own.isEmpty()) cookie else "$cookie; $own")
        if (client == null) return // a plain page fetch: the cookies are enough

        val origin = "https://$host"
        val ts = System.currentTimeMillis() / 1000
        val sids = listOf(
            "SAPISIDHASH" to sapisid,
            "SAPISID1PHASH" to v["__Secure-1PAPISID"],
            "SAPISID3PHASH" to v["__Secure-3PAPISID"]
        )
        val auth = StringBuilder()
        for ((scheme, sid) in sids) {
            if (sid.isNullOrEmpty()) continue
            if (auth.isNotEmpty()) auth.append(' ')
            auth.append(scheme).append(' ').append(ts).append('_').append(sha1("$ts $sid $origin"))
        }
        b.header("Authorization", auth.toString())
        b.header("X-Origin", origin)
        b.header("Origin", origin)
        b.header("X-Goog-AuthUser", "0")
        b.header("X-Youtube-Bootstrap-Logged-In", "true")
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
