package com.orbit.browser.browser

import android.net.Uri

/** HTTPS-only helper: upgrades top-level http:// navigations. Local/LAN addresses are left alone. */
object HttpsOnly {
    /** The URL WebView should load; the input itself when no upgrade applies. */
    fun navigationTarget(rawUrl: String, enabled: Boolean): String? {
        if (!enabled) return rawUrl
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() != "http") return rawUrl
        if (isLocal(uri.host.orEmpty().lowercase())) return rawUrl
        return runCatching { uri.buildUpon().scheme("https").build().toString() }.getOrNull()
    }

    private fun isLocal(h: String): Boolean =
        h.isEmpty() || h == "localhost" || h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".localhost") || h.contains(':') || h.all { it.isDigit() || it == '.' }
}
