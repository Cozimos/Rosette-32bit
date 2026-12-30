package com.orbit.browser.downloads

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orbit's own downloader (no system DownloadManager): HTTP(S) with resume, pause/retry,
 * up to three at a time, kept alive by [DownloadService]. Data survives restarts.
 */
object DownloadCenter {

    interface Listener {
        /** Progress or state changed (main thread). */
        fun onChanged()

        /** [item] finished or failed (main thread). */
        fun onFinished(item: DownloadItem)
    }

    private const val MAX_PARALLEL = 1
    private const val TRIES = 4

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val items = ArrayList<DownloadItem>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()
    private val pool = Executors.newFixedThreadPool(MAX_PARALLEL) { r ->
        Thread(r, "downloads").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "downloads-io").apply { isDaemon = true } }
    private val saving = AtomicBoolean(false)
    private val running = HashSet<Long>()
    private var nextId = 1L
    private var started = false

    // ---------------------------------------------------------------- setup / queries

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        started = true
        try {
            val f = File(app.filesDir, "downloads.json")
            if (f.isFile) {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) DownloadItem.fromJson(arr.getJSONObject(i))?.let { items.add(it) }
            }
        } catch (_: Exception) {
        }
        nextId = (items.maxOfOrNull { it.id } ?: 0L) + 1
        pump()
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    @Synchronized
    fun snapshot(): List<DownloadItem> = items.sortedByDescending { it.id }

    @Synchronized
    fun get(id: Long): DownloadItem? = items.firstOrNull { it.id == id }

    @Synchronized
    fun activeCount(): Int = items.count { it.isActive }

    // ---------------------------------------------------------------- commands

    /**
     * Starts a download. [contentDisposition] and [mime] are what the page's response said; the
     * real name is read from the server's answer when it arrives.
     */
    fun enqueue(
        context: Context, url: String, userAgent: String?, referer: String?,
        contentDisposition: String?, mime: String?
    ): Boolean {
        init(context)
        if (url.startsWith("data:", ignoreCase = true)) return enqueueDataUrl(url, contentDisposition)
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        val item = synchronized(this) {
            // The WebView can report the same click twice (intercept + download listener).
            items.firstOrNull { it.url == url && it.isActive }?.let { return true }
            DownloadItem(
                nextId++, url, guessName(url, contentDisposition, mime),
                mime?.takeIf { it.isNotBlank() }, userAgent, referer
            ).also { items.add(it) }
        }
        save()
        changed()
        pump()
        return item.id > 0
    }

    private fun enqueueDataUrl(url: String, contentDisposition: String?): Boolean {
        val comma = url.indexOf(',')
        if (comma < 0) return false
        val meta = url.substring(5, comma).split(';')
        val mime = meta.firstOrNull()?.takeIf { it.contains('/') } ?: "application/octet-stream"
        val bytes = try {
            if (meta.any { it.equals("base64", true) }) Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
            else URLDecoder.decode(url.substring(comma + 1).replace("+", "%2B"), "UTF-8").toByteArray()
        } catch (_: Exception) {
            return false
        }
        val name = guessName("", contentDisposition, mime)
        val item = synchronized(this) {
            DownloadItem(nextId++, "", name, mime, null, null).also {
                it.state = DownloadItem.State.RUNNING
                it.total = bytes.size.toLong()
                items.add(it)
            }
        }
        io.execute {
            try {
                val part = partFile(item)
                part.writeBytes(bytes)
                item.done = bytes.size.toLong()
                publish(item, part)
                item.state = DownloadItem.State.DONE
            } catch (e: Exception) {
                item.state = DownloadItem.State.FAILED
                item.error = e.message.orEmpty()
            }
            finished(item)
        }
        return true
    }

    /** Saves a file the app already holds (a page's blob) as a finished download; [source] is consumed. */
    fun enqueueLocal(context: Context, source: File, fileName: String, mime: String?): Boolean {
        init(context)
        val safe = fileName.replace("\"", "").replace(Regex("""[\\/:*?<>|\u0000-\u001f]"""), "_").trim().take(150)
        val type = mime?.takeIf { it.isNotBlank() }
        val name = guessName("", if (safe.isEmpty()) null else "attachment; filename=\"$safe\"", type)
        val item = synchronized(this) {
            DownloadItem(nextId++, "", name, type, null, null).also {
                it.state = DownloadItem.State.RUNNING
                it.total = source.length()
                items.add(it)
            }
        }
        changed()
        io.execute {
            try {
                val part = partFile(item)
                source.copyTo(part, overwrite = true)
                item.done = part.length()
                publish(item, part)
                item.state = DownloadItem.State.DONE
            } catch (e: Exception) {
                item.state = DownloadItem.State.FAILED
                item.error = e.message.orEmpty()
            } finally {
                source.delete()
            }
            finished(item)
        }
        return true
    }

    /**
     * Registers a job run by [com.orbit.browser.media.StreamJobs] so the list shows its progress and the
     * person can pause, resume or remove it like any other download.
     */
    fun beginExternal(context: Context, fileName: String, mime: String?, request: String): DownloadItem {
        init(context)
        val name = guessName("", "attachment; filename=\"" + fileName.replace("\"", "") + "\"", mime)
        val item = synchronized(this) {
            DownloadItem(nextId++, "", name, mime, null, null).also {
                it.external = true
                it.extRequest = request
                it.state = DownloadItem.State.RUNNING
                items.add(it)
            }
        }
        DownloadService.start(app)
        changed()
        return item
    }

    /** The job is done: [source] (consumed) becomes the saved file. */
    fun finishExternal(item: DownloadItem, source: File) {
        try {
            val part = partFile(item)
            source.copyTo(part, overwrite = true)
            item.done = part.length()
            item.total = part.length()
            publish(item, part)
            item.state = DownloadItem.State.DONE
        } catch (e: Exception) {
            item.state = DownloadItem.State.FAILED
            item.error = e.message.orEmpty()
        } finally {
            source.delete()
        }
        finished(item)
    }

    fun failExternal(item: DownloadItem, message: String) {
        item.state = DownloadItem.State.FAILED
        item.error = message
        finished(item)
    }

    /** An external job was started again (from the list): keep the app's download service up. */
    internal fun keepAlive() {
        DownloadService.start(app)
        changed()
    }

    fun pause(id: Long) {
        get(id)?.let {
            if (it.isActive) it.state = DownloadItem.State.PAUSED
            it.calls.forEach { call -> call.cancel() }
        }
        save(); changed()
    }

    fun resume(id: Long) {
        get(id)?.let {
            if (it.external) {
                if (it.state == DownloadItem.State.PAUSED || it.state == DownloadItem.State.FAILED) {
                    it.error = ""
                    it.state = DownloadItem.State.RUNNING
                    // Still running (only waiting): it carries on by itself. Otherwise start it again.
                    if (!com.orbit.browser.media.StreamJobs.isAlive(it.id)) {
                        com.orbit.browser.media.StreamJobs.restart(app, it)
                    }
                }
            } else if (it.state == DownloadItem.State.PAUSED || it.state == DownloadItem.State.FAILED) {
                it.error = ""
                it.state = DownloadItem.State.QUEUED
            }
        }
        save(); changed(); pump()
    }

    /**
     * Empties the list. Saved files stay where they are. [finishedOnly]: only finished and failed entries go;
     * running and paused downloads are kept.
     */
    fun clear(finishedOnly: Boolean) {
        val ids = snapshot()
            .filter { !finishedOnly || it.state == DownloadItem.State.DONE || it.state == DownloadItem.State.FAILED }
            .map { it.id }
        for (id in ids) remove(id, false)
    }

    /** Removes the entry; [deleteFile] also removes the saved file. */
    fun remove(id: Long, deleteFile: Boolean) {
        val item = synchronized(this) { items.firstOrNull { it.id == id }?.also { items.remove(it) } } ?: return
        item.state = DownloadItem.State.PAUSED // stops a running worker
        item.calls.forEach { it.cancel() }
        partFile(item).delete()
        if (item.external) com.orbit.browser.media.StreamJobs.discard(app, id)
        if (deleteFile) item.savedUri?.let { deleteSaved(it) }
        save(); changed()
    }

    // ---------------------------------------------------------------- scheduling

    private fun pump() {
        val startable = synchronized(this) {
            items.filter { it.state == DownloadItem.State.QUEUED && !it.external && it.id !in running }
                .take(MAX_PARALLEL - running.size).onEach { running.add(it.id) }
        }
        if (startable.isEmpty()) {
            if (activeCount() == 0) DownloadService.stop(app)
            return
        }
        DownloadService.start(app)
        for (item in startable) {
            pool.execute {
                try {
                    download(item)
                } finally {
                    synchronized(this) { running.remove(item.id) }
                    pump()
                }
            }
        }
    }

    private fun download(item: DownloadItem) {
        item.state = DownloadItem.State.RUNNING
        changed()
        var tries = 0
        while (true) {
            try {
                DownloadEngine.run(item, partFile(item), settings())
                // Paused, removed, or paused and resumed again while this worker was stopping.
                if (item.state != DownloadItem.State.RUNNING) {
                    save(); changed(); return
                }
                publish(item, partFile(item))
                item.state = DownloadItem.State.DONE
                finished(item)
                return
            } catch (e: IOException) {
                if (item.state != DownloadItem.State.RUNNING) return
                tries++
                item.error = e.message.orEmpty()
                if (tries >= TRIES || e is PermanentError) {
                    item.state = DownloadItem.State.FAILED
                    finished(item)
                    return
                }
                try {
                    Thread.sleep(1500L * tries)
                } catch (_: InterruptedException) {
                    return
                }
            } catch (e: Exception) {
                item.state = DownloadItem.State.FAILED
                item.error = e.message.orEmpty()
                finished(item)
                return
            }
        }
    }

    /** Download settings as they are right now. */
    private fun settings(): DownloadEngine.Settings {
        val prefs = com.orbit.browser.data.Prefs(app)
        return DownloadEngine.Settings(prefs.parallelDownloads, prefs.downloadConnections)
    }

    /** Called by the transfer for every block: refreshes the screen at most every 400 ms. */
    internal fun tick(last: Long): Long {
        val now = System.currentTimeMillis()
        if (now - last < 400) return last
        changed()
        return now
    }

    internal fun nameFor(url: String, contentDisposition: String?, mime: String?): String =
        guessName(url, contentDisposition, mime)

    // ---------------------------------------------------------------- finishing

    private fun finished(item: DownloadItem) {
        save()
        main.post {
            listeners.forEach { it.onChanged(); it.onFinished(item) }
            DownloadNotifier.finished(app, item)
        }
        changed()
        if (activeCount() == 0) DownloadService.stop(app)
    }

    /** Moves the finished part file into the Downloads folder. */
    private fun publish(item: DownloadItem, part: File) {
        val name = item.fileName.ifBlank { "download" }
        val mime = item.mime ?: URLConnectionMime.of(name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = app.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("cannot create file")
            resolver.openOutputStream(uri)?.use { out -> part.inputStream().use { it.copyTo(out) } }
                ?: throw IOException("cannot write file")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            item.savedUri = uri.toString()
        } else {
            val publicOk = ContextCompat.checkSelfPermission(
                app, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val dir = if (publicOk) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            else app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir
            dir.mkdirs()
            val dest = uniqueFile(dir, name)
            if (!part.renameTo(dest)) {
                part.inputStream().use { i -> FileOutputStream(dest).use { i.copyTo(it) } }
            }
            item.savedUri = Uri.fromFile(dest).toString()
            if (publicOk) MediaScannerConnection.scanFile(app, arrayOf(dest.path), arrayOf(mime), null)
        }
        item.fileName = if (item.savedUri?.startsWith("file:") == true) File(Uri.parse(item.savedUri!!).path!!).name else name
        part.delete()
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (f.exists()) f = File(dir, "$base ($i)$ext").also { i++ }
        return f
    }

    private fun deleteSaved(saved: String) {
        try {
            if (saved.startsWith("content:")) app.contentResolver.delete(Uri.parse(saved), null, null)
            else Uri.parse(saved).path?.let { File(it).delete() }
        } catch (_: Exception) {
        }
    }

    /** An address that other apps may open (content, or a FileProvider address for a file). */
    fun shareUri(item: DownloadItem): Uri? {
        val saved = item.savedUri ?: return null
        return try {
            if (saved.startsWith("content:")) Uri.parse(saved)
            else FileProvider.getUriForFile(app, app.packageName + ".downloadfiles", File(Uri.parse(saved).path!!))
        } catch (_: Exception) {
            null
        }
    }

    private fun partFile(item: DownloadItem): File {
        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir
        dir.mkdirs()
        return File(dir, "${item.id}.part")
    }

    // ---------------------------------------------------------------- naming / persistence

    private fun guessName(url: String, contentDisposition: String?, mime: String?): String {
        val guess = URLUtil.guessFileName(url, contentDisposition, mime)
        // guessFileName turns "app-4.8.4.apk" into "app-4.bin" when no header names it.
        val name = if (guess.endsWith(".bin", true)) {
            val seg = url.substringBefore('?').substringAfterLast('/')
            if (seg.contains('.') && seg.length > 4) seg else guess
        } else guess
        return name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(150).ifBlank { "download" }
    }

    private fun changed() {
        main.post {
            listeners.forEach { it.onChanged() }
            DownloadNotifier.progress(app)
        }
        save()
    }

    private fun save() {
        if (!saving.compareAndSet(false, true)) return
        io.execute {
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
            }
            saving.set(false)
            try {
                val arr = JSONArray()
                synchronized(this) { items.forEach { arr.put(it.toJson()) } }
                File(app.filesDir, "downloads.json").writeText(arr.toString())
            } catch (_: Exception) {
            }
        }
    }
}

/** MIME type from a file name. */
internal object URLConnectionMime {
    fun of(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }
}
