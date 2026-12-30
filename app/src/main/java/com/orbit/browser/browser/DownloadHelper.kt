package com.orbit.browser.browser

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.orbit.browser.downloads.DownloadCenter

/** One entry point for downloads of the browser and of the webapp mode. */
object DownloadHelper {

    private var lastUrl: String? = null
    private var lastTs: Long = 0

    fun enqueue(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        size: Long,
        referer: String? = null
    ): Boolean {
        // The intercept in shouldInterceptRequest and the WebView's DownloadListener can both
        // fire for one click; only one real download starts.
        val now = System.currentTimeMillis()
        if (url == lastUrl && now - lastTs < 1500) return true
        lastUrl = url
        lastTs = now
        return DownloadCenter.enqueue(context, url, userAgent, referer, contentDisposition, mimeType)
    }

    /** True on Android 6-9 while WRITE_EXTERNAL_STORAGE has not been granted. */
    fun needsStoragePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
}
