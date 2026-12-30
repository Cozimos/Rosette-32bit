package com.orbit.browser.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import com.orbit.browser.R
import com.orbit.browser.downloads.DownloadCenter
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * `OrbitBlob`: a `blob:` address only exists inside the page, so the page script (assets/orbit_blob.js)
 * reads the blob and hands it over in base64 pieces; it is then saved like any other download.
 */
class BlobBridge(private val context: Context) {
    private class Pending(val file: File, var size: Long = 0L)

    private val files = ConcurrentHashMap<String, Pending>()
    private val ui = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun begin(id: String?, name: String?, mime: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > 40 || files.size >= 6) return false
        files[id] = Pending(File(context.cacheDir, "blob-" + System.nanoTime() + ".tmp"))
        return true
    }

    @JavascriptInterface
    fun chunk(id: String?, base64: String?) {
        val key = id ?: return
        val p = files[key] ?: return
        if (base64.isNullOrEmpty()) return
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            p.size += bytes.size
            if (p.size > MAX_BYTES) {
                abort(key)
                return
            }
            FileOutputStream(p.file, true).use { it.write(bytes) }
        } catch (_: Exception) {
            abort(key)
        }
    }

    @JavascriptInterface
    fun end(id: String?, name: String?, mime: String?) {
        val p = files.remove(id ?: return) ?: return
        val ok = p.file.length() > 0 &&
            DownloadCenter.enqueueLocal(context.applicationContext, p.file, name.orEmpty(), mime)
        if (!ok) p.file.delete()
        ui.post {
            Toast.makeText(
                context.applicationContext,
                if (ok) R.string.download_started else R.string.download_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** Like [end], but the file is a picture to put in the gallery (Save image), not a download. */
    @JavascriptInterface
    fun endImage(id: String?, name: String?, mime: String?) {
        val p = files.remove(id ?: return) ?: return
        if (p.file.length() > 0) {
            ImageSaver.saveFile(context.applicationContext, p.file, name.orEmpty(), mime)
        } else {
            p.file.delete()
            ImageSaver.fail(null)
        }
    }

    /** Save image: the page could not find / read the picture itself. */
    @JavascriptInterface
    fun imageFail(reason: String?) {
        ImageSaver.pageCouldNot(context.applicationContext)
    }

    /** Save image, last resort: the picture's place on the screen (pixels, relative to the web view). */
    @JavascriptInterface
    fun imageCapture(left: Int, top: Int, width: Int, height: Int) {
        ImageSaver.capture(context.applicationContext, left, top, width, height)
    }

    @JavascriptInterface
    fun fail(message: String?) {
        ui.post { Toast.makeText(context.applicationContext, R.string.download_failed, Toast.LENGTH_SHORT).show() }
    }

    private fun abort(id: String) {
        files.remove(id)?.file?.delete()
    }

    private companion object {
        const val MAX_BYTES = 512L * 1024 * 1024
    }
}
