package com.orbit.browser.downloads

import com.orbit.browser.net.Doh
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** An error that retrying cannot fix (404, bad range, ...). */
internal class PermanentError(message: String) : IOException(message)

/** The server refuses more connections or is slowing us down (429, 503, resets). */
private class Throttled(message: String) : IOException(message)

/**
 * The transfer itself, on OkHttp. A file whose size is known and whose server accepts `Range`
 * is fetched in parts by several connections at once (HTTP/1.1, so every part really is its own
 * connection) and can resume exactly. When the server throttles, the number of connections
 * goes down by itself, down to one, and the parts left are fetched with the fewer ones.
 */
internal object DownloadEngine {

    class Settings(val parallel: Boolean, val connections: Int)

    private const val MIN_PARALLEL_SIZE = 2L * 1024 * 1024
    private const val MIN_CHUNK = 512L * 1024
    private const val MAX_CHUNK = 8L * 1024 * 1024
    private const val SEGMENT_TRIES = 6

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Doh)
            .protocols(listOf(Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor(CookieGuard.interceptor)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Runs until the file is complete in [part], or until the item is paused or removed. */
    fun run(item: DownloadItem, part: File, settings: Settings) {
        if (!item.probed) probe(item)
        if (item.state != DownloadItem.State.RUNNING) return
        if (item.ranges && item.total > 0) {
            segmented(item, part, settings)
        } else {
            stream(item, part)
        }
    }

    // ---------------------------------------------------------------- requests

    private fun request(item: DownloadItem, range: String?): Request {
        val b = Request.Builder().url(item.url).header("Accept-Encoding", "identity")
        item.userAgent?.let { b.header("User-Agent", it) }
        item.referer?.let { b.header("Referer", it) }
        try {
            android.webkit.CookieManager.getInstance().getCookie(item.url)?.let {
                b.header("Cookie", it)
                b.tag(CookieHome::class.java, CookieHome.of(item.url))
            }
        } catch (_: Throwable) {
        }
        if (range != null) b.header("Range", range)
        return b.build()
    }

    private fun <T> execute(item: DownloadItem, req: Request, block: (Response) -> T): T {
        val call: Call = client.newCall(req)
        item.calls.add(call)
        try {
            return call.execute().use(block)
        } finally {
            item.calls.remove(call)
        }
    }

    private fun check(code: Int, connections: Int) {
        when {
            code in 200..299 -> Unit
            code == 429 || code == 503 || code == 408 -> throw Throttled("HTTP $code")
            // Some servers answer 403 to the extra connections only.
            code == 403 && connections > 1 -> throw Throttled("HTTP 403")
            code in 400..499 -> throw PermanentError("HTTP $code")
            else -> throw IOException("HTTP $code")
        }
    }

    /** First request: size, range support, name and type. Costs one byte of body. */
    private fun probe(item: DownloadItem) {
        execute(item, request(item, "bytes=0-0")) { r ->
            check(r.code, 1)
            if (r.code == 206) {
                item.ranges = true
                item.total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            } else {
                item.ranges = false
                item.total = r.body?.contentLength() ?: -1L
            }
            val type = r.header("Content-Type")?.substringBefore(';')?.trim()
            if (item.mime.isNullOrBlank() || item.mime == "application/octet-stream") {
                if (!type.isNullOrBlank()) item.mime = type
            }
            r.header("Content-Disposition")?.let { cd ->
                if (cd.contains("filename", true)) item.fileName = DownloadCenter.nameFor(item.url, cd, item.mime)
            }
            item.probed = true
        }
    }

    // ---------------------------------------------------------------- one stream

    /** Size or range support unknown: one connection, from the start every time. */
    private fun stream(item: DownloadItem, part: File) {
        item.done = 0
        execute(item, request(item, null)) { r ->
            check(r.code, 1)
            val body = r.body ?: throw IOException("empty response")
            item.total = body.contentLength()
            var last = 0L
            body.byteStream().use { input ->
                FileOutputStream(part, false).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (item.state != DownloadItem.State.RUNNING) return@execute
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        synchronized(item) { item.done += n }
                        last = DownloadCenter.tick(last)
                    }
                }
            }
            if (item.total > 0 && item.done < item.total) throw IOException("connection closed early")
        }
    }

    // ---------------------------------------------------------------- parts

    private fun plan(item: DownloadItem, part: File, settings: Settings) {
        val total = item.total
        val usable = item.segments.isNotEmpty() && part.isFile && part.length() == total &&
            item.segments.last().end == total - 1
        if (usable) return
        val parallel = settings.parallel && total >= MIN_PARALLEL_SIZE
        val count = if (parallel) settings.connections.coerceIn(2, 16) else 1
        val chunk = if (!parallel) total else (total / (count * 3L)).coerceIn(MIN_CHUNK, MAX_CHUNK)
        val list = ArrayList<DownloadItem.Segment>()
        var start = 0L
        while (start < total) {
            val end = minOf(start + chunk, total) - 1
            list.add(DownloadItem.Segment(start, end))
            start = end + 1
        }
        item.segments = list
        item.connections = if (parallel) count else 1
        item.done = 0
        RandomAccessFile(part, "rw").use { it.setLength(total) }
    }

    private fun segmented(item: DownloadItem, part: File, settings: Settings) {
        plan(item, part, settings)
        if (!settings.parallel) item.connections = 1
        item.done = item.segments.sumOf { it.done }
        val queue = ConcurrentLinkedQueue(item.segments.filter { it.remaining > 0 })
        if (queue.isEmpty()) return
        val failure = java.util.concurrent.atomic.AtomicReference<IOException?>(null)
        val workers = ArrayList<Thread>()
        val count = minOf(item.connections, queue.size)
        for (index in 0 until count) {
            workers.add(Thread({ worker(item, part, queue, index, failure) }, "download-${item.id}-$index").apply {
                isDaemon = true
                start()
            })
        }
        workers.forEach {
            try {
                it.join()
            } catch (_: InterruptedException) {
            }
        }
        failure.get()?.let { throw it }
        if (item.state == DownloadItem.State.RUNNING && item.segments.any { it.remaining > 0 }) {
            throw IOException("parts missing")
        }
    }

    private fun worker(
        item: DownloadItem, part: File, queue: ConcurrentLinkedQueue<DownloadItem.Segment>,
        index: Int, failure: java.util.concurrent.atomic.AtomicReference<IOException?>
    ) {
        while (failure.get() == null && item.state == DownloadItem.State.RUNNING) {
            // A worker beyond the current limit leaves; the others finish the queue.
            if (index >= item.connections) return
            val seg = queue.poll() ?: return
            try {
                fetch(item, part, seg)
            } catch (e: PermanentError) {
                failure.compareAndSet(null, e)
                return
            } catch (e: IOException) {
                if (item.state != DownloadItem.State.RUNNING) return
                seg.tries++
                if (seg.tries > SEGMENT_TRIES) {
                    failure.compareAndSet(null, e)
                    return
                }
                queue.add(seg)
                // The server is unhappy with this many connections: use fewer, for good.
                if (e is Throttled || e is SocketTimeoutException) lower(item)
                try {
                    Thread.sleep(700L * seg.tries)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    @Synchronized
    private fun lower(item: DownloadItem) {
        if (item.connections > 1) item.connections = maxOf(1, item.connections - 1)
    }

    /** One part, from where it stopped. */
    private fun fetch(item: DownloadItem, part: File, seg: DownloadItem.Segment) {
        val from = seg.start + seg.done
        if (from > seg.end) return
        execute(item, request(item, "bytes=$from-${seg.end}")) { r ->
            check(r.code, item.connections)
            if (r.code != 206) throw PermanentError("range not honoured (HTTP ${r.code})")
            val startsAt = r.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
            if (startsAt != null && startsAt != from) throw IOException("wrong range")
            val body = r.body ?: throw IOException("empty response")
            var last = 0L
            RandomAccessFile(part, "rw").use { file ->
                file.seek(from)
                val buf = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    while (seg.remaining > 0) {
                        if (item.state != DownloadItem.State.RUNNING) return@execute
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), seg.remaining).toInt())
                        if (n < 0) break
                        file.write(buf, 0, n)
                        seg.done += n
                        synchronized(item) { item.done += n }
                        last = DownloadCenter.tick(last)
                    }
                }
            }
            if (seg.remaining > 0) throw IOException("connection closed early")
        }
    }
}
