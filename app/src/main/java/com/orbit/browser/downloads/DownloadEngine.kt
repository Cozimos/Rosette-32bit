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
 * goes down by itself and climbs back once parts succeed. Stalled or crawling connections are reopened.
 */
internal object DownloadEngine {

    class Settings(val parallel: Boolean, val connections: Int)

    private const val MIN_PARALLEL_SIZE = 2L * 1024 * 1024
    private const val MIN_CHUNK = 512L * 1024
    private const val MAX_CHUNK = 8L * 1024 * 1024
    private const val SEGMENT_TRIES = 6

    // Rescue of bad connections (idea from the Minis/SDM downloader, MIT, (c) 2026 Wumbo-11),
    // with gentler limits for old phones.
    private const val GRACE_MS = 8_000L
    private const val STALL_MS = 5_000L
    private const val SLOW_RATIO = 0.22
    private const val SLOW_MIN_USUAL = 20_000.0
    private const val SLOW_MIN_LEFT = 256L * 1024
    private const val MAX_RESCUES = 3
    private const val LOWER_GAP_MS = 5_000L
    private const val RAISE_AFTER = 4

    /** One part being fetched right now, watched by [rescue]. */
    private class Live(val seg: DownloadItem.Segment) {
        val started = System.currentTimeMillis()
        @Volatile var lastData = started
        @Volatile var call: Call? = null
        @Volatile var rescued = false
        var seen = seg.done
        var seenAt = started
        var rate = 0.0
    }

    /** Shared by the connections of one run. */
    private class Run(val wanted: Int) {
        val live = java.util.concurrent.CopyOnWriteArrayList<Live>()
        val failure = java.util.concurrent.atomic.AtomicReference<IOException?>(null)
        val rescues = java.util.concurrent.ConcurrentHashMap<Long, Int>()
        var loweredAt = 0L
        var good = 0
        /** Speed of one healthy connection, from finished parts (bytes per second). */
        @Volatile var usual = 0.0
    }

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

    private fun <T> execute(item: DownloadItem, req: Request, live: Live? = null, block: (Response) -> T): T {
        val call: Call = client.newCall(req)
        item.calls.add(call)
        live?.call = call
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
        item.segments.forEach { it.tries = 0 }
        val queue = ConcurrentLinkedQueue(item.segments.filter { it.remaining > 0 })
        if (queue.isEmpty()) return
        // Every run starts at full strength; a step down is not carried over pause and resume.
        val wanted = if (settings.parallel && item.segments.size > 1) settings.connections.coerceIn(2, 16) else 1
        item.connections = wanted
        val run = Run(wanted)
        val workers = ArrayList<Thread>()
        for (index in 0 until minOf(wanted, queue.size)) {
            workers.add(Thread({ worker(item, part, queue, index, run) }, "download-${item.id}-$index").apply {
                isDaemon = true
                start()
            })
        }
        while (true) {
            val alive = workers.firstOrNull { it.isAlive } ?: break
            try {
                alive.join(1_000)
                rescue(run)
            } catch (_: InterruptedException) {
            }
        }
        run.failure.get()?.let { throw it }
        if (item.state == DownloadItem.State.RUNNING && item.segments.any { it.remaining > 0 }) {
            throw IOException("parts missing")
        }
    }

    /**
     * Cuts a connection that stopped, or crawls far below the others, so its part is asked for
     * again from the same byte.
     */
    private fun rescue(run: Run) {
        val now = System.currentTimeMillis()
        val live = run.live.toList()
        for (l in live) {
            val ms = now - l.seenAt
            if (ms < 500) continue
            val done = l.seg.done
            val speed = (done - l.seen) * 1000.0 / ms
            l.rate = if (l.seenAt == l.started) speed else l.rate * 0.7 + speed * 0.3
            l.seen = done
            l.seenAt = now
        }
        val old = live.filter { now - it.started > GRACE_MS }
        // Judge against the others, or against earlier parts when only one is left.
        val together = if (old.size > 1) old.sumOf { it.rate } / old.size else 0.0
        val expected = maxOf(together, run.usual)
        for (l in old) {
            val stalled = now - l.lastData > STALL_MS
            val slow = expected > SLOW_MIN_USUAL && l.seg.remaining > SLOW_MIN_LEFT &&
                l.rate < expected * SLOW_RATIO
            if (l.rescued || !(stalled || slow)) continue
            val used = run.rescues[l.seg.start] ?: 0
            if (used >= MAX_RESCUES) continue
            run.rescues[l.seg.start] = used + 1
            l.rescued = true
            l.call?.cancel()
        }
    }

    private fun worker(
        item: DownloadItem, part: File, queue: ConcurrentLinkedQueue<DownloadItem.Segment>,
        index: Int, run: Run
    ) {
        while (run.failure.get() == null && item.state == DownloadItem.State.RUNNING) {
            var live: Live? = null
            // Taking a part and marking it busy is one step, so no worker leaves too early.
            val finished = synchronized(run) {
                if (index < item.connections) {
                    queue.poll()?.let { seg -> live = Live(seg).also { run.live.add(it) } }
                }
                live == null && queue.isEmpty() && run.live.isEmpty()
            }
            if (finished) return
            val now = live
            if (now == null) {
                // Over the current limit, or nothing to take yet.
                if (!pause(300)) return
                continue
            }
            val seg = now.seg
            var wait = 0L
            val before = seg.done
            try {
                fetch(item, part, now)
                val ms = System.currentTimeMillis() - now.started
                if (ms > 500 && seg.remaining == 0L) {
                    val speed = (seg.done - before) * 1000.0 / ms
                    synchronized(run) { run.usual = if (run.usual == 0.0) speed else run.usual * 0.7 + speed * 0.3 }
                }
                raise(item, run)
            } catch (e: PermanentError) {
                run.failure.compareAndSet(null, e)
            } catch (e: IOException) {
                if (item.state == DownloadItem.State.RUNNING) {
                    // A rescue is our own doing: it costs no retry and no connection.
                    if (!now.rescued && ++seg.tries > SEGMENT_TRIES) {
                        run.failure.compareAndSet(null, e)
                    } else {
                        // Only an answer from the server lowers the count, not a weak network.
                        if (!now.rescued && e is Throttled) lower(item, run)
                        if (!now.rescued) wait = 700L * seg.tries
                    }
                }
            } finally {
                synchronized(run) {
                    if (seg.remaining > 0) queue.add(seg)
                    run.live.remove(now)
                }
            }
            if (wait > 0 && !pause(wait)) return
        }
    }

    private fun pause(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        false
    }

    private fun lower(item: DownloadItem, run: Run) = synchronized(run) {
        val now = System.currentTimeMillis()
        run.good = 0
        // Several connections refused at once count as one step.
        if (now - run.loweredAt >= LOWER_GAP_MS && item.connections > 1) {
            item.connections--
            run.loweredAt = now
        }
    }

    private fun raise(item: DownloadItem, run: Run) = synchronized(run) {
        if (item.connections < run.wanted && ++run.good >= RAISE_AFTER) {
            item.connections++
            run.good = 0
        }
    }

    /** One part, from where it stopped. */
    private fun fetch(item: DownloadItem, part: File, live: Live) {
        val seg = live.seg
        val from = seg.start + seg.done
        if (from > seg.end) return
        execute(item, request(item, "bytes=$from-${seg.end}"), live) { r ->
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
                        live.lastData = System.currentTimeMillis()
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
