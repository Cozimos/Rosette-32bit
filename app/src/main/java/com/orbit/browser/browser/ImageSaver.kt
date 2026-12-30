package com.orbit.browser.browser

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebView
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "Save image" (Pia's second image action, next to Download image): the picture's bytes are fetched once
 * (blob: from the page, data: from the address, http from the net with the page's cookies and referer) and
 * written straight to the gallery (Pictures/Orbit). It does not go through the Downloads list.
 */
object ImageSaver {
    /** The picture was saved: [uri] opens it (null when the gallery gave none), [mime] is its type. */
    @Volatile var onSaved: ((Uri?, String) -> Unit)? = null
    @Volatile var onFailed: ((String?) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "image-saver").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private class SaveRequest(
        val web: java.lang.ref.WeakReference<WebView>, val url: String, val referer: String,
        val userAgent: String, val incognito: Boolean
    )

    @Volatile private var current: SaveRequest? = null

    /**
     * Save image: the picture the page has already decoded and shows is taken from the page itself (drawn
     * from the <img> in memory, or failing that cut from the screen) and written to the gallery. Nothing is
     * downloaded. Only when the page cannot supply it (no such <img>, e.g. a CSS background) does it fall back
     * to fetching [url]. The answer comes through [onSaved] / [onFailed]. Call on the UI thread.
     */
    fun save(context: Context, web: WebView?, url: String, referer: String, userAgent: String, incognito: Boolean) {
        val app = context.applicationContext
        val req = SaveRequest(java.lang.ref.WeakReference(web), url, referer, userAgent, incognito)
        current = req
        if (web == null) {
            fetchInstead(app, req)
            return
        }
        web.evaluateJavascript("typeof window.__orbitSaveRendered") { type ->
            if (type == "\"function\"") {
                web.evaluateJavascript("window.__orbitSaveRendered(" + JSONObject.quote(url) + ")", null)
            } else {
                fetchInstead(app, req)
            }
        }
    }

    /** The page could not give the picture: fetch it as the last resort. */
    fun pageCouldNot(context: Context) {
        val req = current ?: return fail(null)
        fetchInstead(context.applicationContext, req)
    }

    /** The page gave the picture's place on screen: cut that out of what the web view shows. */
    fun capture(context: Context, left: Int, top: Int, width: Int, height: Int) {
        val app = context.applicationContext
        main.post {
            val web = current?.web?.get()
            if (web == null || web.width <= 0 || web.height <= 0) {
                fail(null)
                return@post
            }
            try {
                val shot = android.graphics.Bitmap.createBitmap(web.width, web.height, android.graphics.Bitmap.Config.ARGB_8888)
                web.draw(android.graphics.Canvas(shot))
                val r = android.graphics.Rect(left, top, left + width, top + height)
                if (!r.intersect(0, 0, shot.width, shot.height) || r.width() < 8 || r.height() < 8) {
                    shot.recycle()
                    fail(null)
                    return@post
                }
                val cut = android.graphics.Bitmap.createBitmap(shot, r.left, r.top, r.width(), r.height())
                shot.recycle()
                worker.execute {
                    val out = java.io.ByteArrayOutputStream()
                    cut.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    cut.recycle()
                    store(app, out.toByteArray(), "image/png", "image")
                }
            } catch (e: Throwable) {
                fail(e.message)
            }
        }
    }

    private fun fetchInstead(app: Context, req: SaveRequest) {
        val url = req.url
        when {
            url.startsWith("data:", true) -> worker.execute {
                val decoded = decodeData(url)
                if (decoded == null) fail(null) else store(app, decoded.first, decoded.second, "image")
            }
            url.startsWith("http", true) -> worker.execute {
                try {
                    val b = Request.Builder().url(url).header("Accept", "image/*,*/*;q=0.8")
                    if (req.userAgent.isNotEmpty()) b.header("User-Agent", req.userAgent)
                    if (req.referer.startsWith("http", true)) b.header("Referer", req.referer)
                    if (!req.incognito) {
                        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.let { b.header("Cookie", it) }
                    }
                    client.newCall(b.build()).execute().use { r ->
                        if (!r.isSuccessful) throw IllegalStateException("http " + r.code)
                        val bytes = r.body?.bytes() ?: throw IllegalStateException("empty")
                        val path = Uri.decode(url).substringBefore('?').substringBefore('#')
                        val name = path.substringAfterLast('/')
                        var mime = r.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                        if (!mime.startsWith("image/")) {
                            mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                                ?: ""
                        }
                        if (!mime.startsWith("image/")) throw IllegalStateException("not a picture")
                        store(app, bytes, mime, name)
                    }
                } catch (e: Exception) {
                    fail(e.message)
                }
            }
            else -> fail(null)
        }
    }

    /** A blob picture the page handed over as a file; consumed. */
    fun saveFile(context: Context, file: File, name: String, mime: String?) {
        val app = context.applicationContext
        worker.execute {
            try {
                val bytes = file.readBytes()
                file.delete()
                store(app, bytes, mime?.takeIf { it.startsWith("image/") } ?: "image/png", name)
            } catch (e: Exception) {
                fail(e.message)
            }
        }
    }

    fun fail(reason: String?) {
        main.post { onFailed?.invoke(reason) }
    }

    private fun decodeData(url: String): Pair<ByteArray, String>? = try {
        val comma = url.indexOf(',')
        val meta = url.substring(5, comma).split(';')
        val mime = meta.firstOrNull()?.takeIf { it.startsWith("image/") } ?: "image/png"
        val payload = url.substring(comma + 1)
        val bytes = if (meta.any { it.equals("base64", true) }) Base64.decode(payload, Base64.DEFAULT)
        else URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.ISO_8859_1)
        bytes to mime
    } catch (_: Exception) {
        null
    }

    private fun store(app: Context, bytes: ByteArray, mime: String, nameHint: String) {
        try {
            val ext = (MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "png").let { if (it == "jpeg") "jpg" else it }
            var base = nameHint.substringBeforeLast('.', nameHint)
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().take(80)
            if (base.isEmpty()) base = "image"
            val display = "$base.$ext"
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = app.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, display)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Orbit")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("gallery refused")
                try {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException("cannot write")
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                main.post { onSaved?.invoke(uri, mime) }
            } else {
                val publicOk = ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
                val dir = if (publicOk) File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Orbit")
                else app.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: app.filesDir
                dir.mkdirs()
                var file = File(dir, display)
                var n = 1
                while (file.exists()) file = File(dir, "$base ($n).$ext").also { n++ }
                file.writeBytes(bytes)
                if (publicOk) {
                    MediaScannerConnection.scanFile(app, arrayOf(file.path), arrayOf(mime)) { _, uri ->
                        main.post { onSaved?.invoke(uri, mime) }
                    }
                } else {
                    main.post { onSaved?.invoke(null, mime) }
                }
            }
        } catch (e: Exception) {
            fail(e.message)
        }
    }
}
