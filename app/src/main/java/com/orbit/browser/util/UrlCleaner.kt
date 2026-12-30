package com.orbit.browser.util

import java.net.URLDecoder
import java.util.Locale

/**
 * Removes known click / analytics identifiers (utm_*, fbclid, gclid ...) from a link. The rest of the address
 * keeps its bytes and order. Ported from Pia's UrlCleaner; the generic `ref` is left alone (it is a real
 * parameter on some sites, e.g. a branch name).
 */
object UrlCleaner {
    private val exactNames = setOf(
        "fbclid", "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "msclkid", "yclid",
        "twclid", "ttclid", "li_fat_id", "igshid", "si", "feature", "ref_src",
        "ref_url", "mc_eid", "mc_cid", "_ga", "_gl", "_hsenc", "_hsmi", "vero_id",
        "srsltid", "rb_clickid", "oly_enc_id", "oly_anon_id", "mkt_tok"
    )

    fun clean(rawUrl: String): String {
        val schemeEnd = rawUrl.indexOf("://")
        if (schemeEnd <= 0) return rawUrl
        val scheme = rawUrl.substring(0, schemeEnd).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return rawUrl
        val queryStart = rawUrl.indexOf('?')
        if (queryStart < 0) return rawUrl
        val firstFragment = rawUrl.indexOf('#')
        if (firstFragment >= 0 && queryStart > firstFragment) return rawUrl
        val fragmentStart = rawUrl.indexOf('#', queryStart)
        val queryEnd = if (fragmentStart >= 0) fragmentStart else rawUrl.length
        val query = rawUrl.substring(queryStart + 1, queryEnd)
        if (query.isEmpty()) return rawUrl

        var changed = false
        val kept = query.split('&').filter { part ->
            val rawName = part.substringBefore('=')
            val name = runCatching {
                URLDecoder.decode(rawName.replace("+", "%2B"), "UTF-8").lowercase(Locale.ROOT)
            }.getOrDefault(rawName.lowercase(Locale.ROOT))
            val tracker = name.startsWith("utm_") || name in exactNames
            if (tracker) changed = true
            !tracker
        }
        if (!changed) return rawUrl

        val prefix = rawUrl.substring(0, queryStart)
        val suffix = if (fragmentStart >= 0) rawUrl.substring(fragmentStart) else ""
        val cleanQuery = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        return prefix + cleanQuery + suffix
    }
}
