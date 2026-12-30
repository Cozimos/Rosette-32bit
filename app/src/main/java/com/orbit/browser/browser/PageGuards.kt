package com.orbit.browser.browser

import android.content.Context
import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import com.orbit.browser.R
import com.orbit.browser.data.Prefs

/**
 * Applies the settings that depend on the popup / HTTPS-only / media options to a live WebView:
 * mixed-content mode, window.open policy and the document-start scripts. Safe to call repeatedly.
 */
object PageGuards {
    private const val TAG = "OrbitGuards"
    private val cache = HashMap<String, String>()

    fun apply(context: Context, web: WebView, prefs: Prefs) {
        val s = web.settings
        s.mixedContentMode =
            if (prefs.httpsOnly) WebSettings.MIXED_CONTENT_NEVER_ALLOW
            else WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.javaScriptCanOpenWindowsAutomatically = !prefs.popupBlock
        if (!WebViewFactory.Features.documentStartScript) return
        sync(web, R.id.orbit_blob_script, asset(context, "orbit_blob.js"))
        sync(web, R.id.orbit_popup_script, if (prefs.popupBlock) asset(context, "orbit_popup_guard.js") else "")
        sync(web, R.id.orbit_media_script, if (prefs.mediaDetect) asset(context, "orbit_media.js") else "")
    }

    /** For WebViews without document-start support: scripts run from onPageStarted instead. */
    fun legacyScript(context: Context, prefs: Prefs): String = buildString {
        append(asset(context, "orbit_blob.js")).append("\n;")
        if (prefs.popupBlock) append(asset(context, "orbit_popup_guard.js")).append("\n;")
        if (prefs.mediaDetect) append(asset(context, "orbit_media.js"))
    }

    private fun sync(web: WebView, tagId: Int, script: String) {
        val existing = web.getTag(tagId) as? ScriptHandler
        if (script.isEmpty()) {
            if (existing != null) {
                runCatching { existing.remove() }
                web.setTag(tagId, null)
            }
            return
        }
        if (existing != null) return
        try {
            web.setTag(tagId, WebViewCompat.addDocumentStartJavaScript(web, script, setOf("*")))
        } catch (t: Throwable) {
            Log.w(TAG, "document-start script failed: ${t.message}")
        }
    }

    @Synchronized
    private fun asset(context: Context, name: String): String =
        cache.getOrPut(name) {
            runCatching {
                context.applicationContext.assets.open(name).bufferedReader().use { it.readText() }
            }.getOrDefault("")
        }
}
