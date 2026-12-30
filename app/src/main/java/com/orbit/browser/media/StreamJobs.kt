package com.orbit.browser.media

import android.content.Context
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicInteger
import java.io.RandomAccessFile
import com.orbit.browser.data.Prefs
import android.net.ConnectivityManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.orbit.browser.newpipe.YoutubeHttpDataSource
import org.schabi.newpipe.extractor.stream.AudioStream
import com.orbit.browser.downloads.DownloadCenter
import com.orbit.browser.downloads.DownloadItem
import com.orbit.browser.downloads.DownloadService
import com.orbit.browser.newpipe.NpStream
import com.orbit.browser.streams.Mp4FromDashWriter
import com.orbit.browser.streams.OggFromWebMWriter
import com.orbit.browser.streams.WebMReader
import com.orbit.browser.streams.WebMWriter
import com.orbit.browser.streams.io.FileStream
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Saves a resolved page: fetches the stream(s) in ranges, then repairs / joins them with NewPipe's own
 * muxers (no ffmpeg): DASH m4a -> m4a, WebM opus -> Ogg opus, mp4 + m4a -> mp4, WebM + WebM -> WebM.
 * The job lives in the Downloads list (progress, pause, resume, remove); the app's download service keeps it alive.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object StreamJobs {
    @Volatile private lateinit var app: Context

    private class Cancelled : RuntimeException()

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "stream-jobs").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    private val alive = ConcurrentHashMap.newKeySet<Long>()
    private const val CHUNK = 2L * 1024 * 1024

    fun isAlive(id: Long): Boolean = id in alive

    /** [height] picks the video quality, [bitrate] + [ext] the audio quality (0 / "" = the remembered default). */
    fun start(context: Context, page: String, title: String, audio: Boolean, height: Int, bitrate: Int, ext: String) {
        val app = context.applicationContext
        val req = JSONObject().put("page", page).put("title", title).put("audio", audio)
            .put("vh", height).put("ab", bitrate).put("ae", ext)
        val safe = title.ifEmpty { "video" }.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().take(80)
        val item = DownloadCenter.beginExternal(
            app, safe + if (audio) ".m4a" else ".mp4", if (audio) "audio/mp4" else "video/mp4", req.toString()
        )
        launch(app, item)
    }

    /** Where a job keeps its half-fetched files until it finishes or is removed. */
    private fun workDir(app: Context, id: Long) = File(app.getExternalFilesDir(null) ?: app.filesDir, "sdl/$id")

    fun discard(context: Context, id: Long) {
        workDir(context.applicationContext, id).deleteRecursively()
    }

    /** From the list: a job that is not running any more (app restarted, or it failed) starts again. */
    fun restart(context: Context, item: DownloadItem) {
        val app = context.applicationContext
        DownloadCenter.keepAlive()
        launch(app, item)
    }

    private fun launch(app: Context, item: DownloadItem) {
        this.app = app
        if (!alive.add(item.id)) return
        exec.execute {
            try {
                job(app, item)
            } catch (_: Cancelled) {
            } catch (t: Throwable) {
                // Whatever goes wrong here ends this download, never the app.
                runCatching { DownloadCenter.failExternal(item, t.message.orEmpty().take(140)) }
            } finally {
                alive.remove(item.id)
                // Resumed while the paused run was still stopping: run it again.
                if (DownloadCenter.get(item.id)?.state == DownloadItem.State.RUNNING) launch(app, item)
                else if (DownloadCenter.activeCount() == 0) DownloadService.stop(app)
            }
        }
    }

    /** Ends the run on pause or removal; the files stay, so resume continues from them. */
    private fun awaitRunning(item: DownloadItem) {
        if (DownloadCenter.get(item.id) == null || item.state != DownloadItem.State.RUNNING) throw Cancelled()
    }

    private fun job(app: Context, item: DownloadItem) {
        val dir = workDir(app, item.id).apply { mkdirs() }
        try {
            val req = JSONObject(item.extRequest)
            val page = req.getString("page")
            val audioOnly = req.getBoolean("audio")
            val vh = req.optInt("vh", 0)
            val ab = req.optInt("ab", 0)
            val ae = req.optString("ae")
            awaitRunning(item)
            PlayerSettings.init(app)
            val r = StreamResolver.resolve(app, page)
            awaitRunning(item)
            val vs: StreamResolver.Stream?
            val asr: StreamResolver.Stream?
            if (audioOnly) {
                vs = null
                asr = r.audios.firstOrNull { it.bitrate == ab && it.ext == ae }
                    ?: StreamResolver.pickAudio(r, PlayerSettings.audioLevel) ?: r.audio ?: r.video
            } else {
                vs = (if (vh > 0) r.videos.firstOrNull { it.height == vh } else null)
                    ?: StreamResolver.pickVideo(r, PlayerSettings.videoHeight)
                asr = if (r.muxed || vs?.hasAudio == true) null else StreamResolver.pickAudio(r, PlayerSettings.audioLevel, vs)
            }
            val v = (vs?.extra as? NpStream)?.stream
            val a = (asr?.extra as? NpStream)?.stream
            val safe = (req.optString("title").ifEmpty { r.title }.ifEmpty { "video" })
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().take(80)

            // Sizes first, so the list can show a real progress bar.
            val sizes = listOfNotNull(if (audioOnly) null else v, a ?: (if (audioOnly) v else null)).map { probe(it) }
            item.total = if (sizes.all { it > 0 }) sizes.sum() else -1L

            // Remember what was picked, so a resume asks for the same quality.
            req.put("vh", vs?.height ?: vh)
            if (audioOnly) asr?.let { req.put("ab", it.bitrate).put("ae", it.ext) }
            item.extRequest = req.toString()

            val result: Pair<File, String> = if (audioOnly) {
                val s = a ?: v ?: throw IOException("no audio stream")
                saveAudio(item, s, dir, safe)
            } else {
                val s = v ?: throw IOException("no video stream")
                if (r.muxed || vs?.hasAudio == true || a == null) {
                    val f = File(dir, "v.bin")
                    fetch(item, s, f, 0L)
                    f to "$safe.${s.format?.suffix ?: "mp4"}"
                } else saveVideo(item, s, a, dir, safe, sizes.firstOrNull() ?: 0L)
            }
            awaitRunning(item)
            val n = result.second
            item.fileName = n
            item.mime = when {
                n.endsWith("opus") -> "audio/ogg"
                n.endsWith("m4a") -> "audio/mp4"
                n.endsWith("webm") -> "video/webm"
                else -> "video/mp4"
            }
            DownloadCenter.finishExternal(item, result.first)
            if (item.state == DownloadItem.State.DONE) dir.deleteRecursively()
        } catch (c: Cancelled) {
            throw c
        } catch (t: Throwable) {
            if (DownloadCenter.get(item.id) != null) {
                DownloadCenter.failExternal(item, t.message.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty().take(140))
            }
        }
    }

    // ------------------------------------------------------------------ conversion

    private fun saveAudio(item: DownloadItem, s: Stream, dir: File, name: String): Pair<File, String> {
        val raw = File(dir, "a.bin")
        fetch(item, s, raw, 0L)
        return when (s.format) {
            MediaFormat.M4A -> {
                val out = File(dir, "a.m4a").apply { delete() }
                val src = FileStream(raw)
                val dst = FileStream(out)
                try {
                    val w = Mp4FromDashWriter(src)
                    w.setMainBrand(0x4D344120) // "M4A "
                    w.parseSources()
                    w.selectTracks(0)
                    w.build(dst)
                } finally {
                    src.close(); dst.close()
                }
                out to "$name.m4a"
            }
            MediaFormat.WEBMA_OPUS, MediaFormat.WEBMA -> {
                val out = File(dir, "a.opus").apply { delete() }
                val src = FileStream(raw)
                val dst = FileStream(out)
                try {
                    val w = OggFromWebMWriter(src, dst, null)
                    w.parseSource()
                    w.selectTrack(0)
                    w.build()
                } finally {
                    src.close(); dst.close()
                }
                out to "$name.opus"
            }
            else -> raw to "$name.${s.format?.suffix ?: "m4a"}"
        }
    }

    private fun saveVideo(item: DownloadItem, v: Stream, a: Stream, dir: File, name: String, videoSize: Long): Pair<File, String> {
        val vf = File(dir, "v.bin")
        val af = File(dir, "a.bin")
        fetch(item, v, vf, 0L)
        fetch(item, a, af, vf.length())
        val out = File(dir, "out.bin").apply { delete() }
        val vsrc = FileStream(vf)
        val asrc = FileStream(af)
        val dst = FileStream(out)
        try {
            if (v.format == MediaFormat.MPEG_4 && a.format == MediaFormat.M4A) {
                val w = Mp4FromDashWriter(vsrc, asrc)
                w.parseSources()
                w.selectTracks(0, 0)
                w.build(dst)
                return out to "$name.mp4"
            }
            if (v.format == MediaFormat.WEBM && (a.format == MediaFormat.WEBMA || a.format == MediaFormat.WEBMA_OPUS)) {
                val w = WebMWriter(vsrc, asrc)
                w.parseSources()
                val idx = IntArray(2)
                var i = 0
                while (i < 2) {
                    val tracks = w.getTracksFromSource(i)
                    for (j in tracks.indices) {
                        if (tracks[j].kind == WebMReader.TrackKind.Audio) {
                            idx[i] = j
                            i = 2
                            break
                        }
                    }
                    i++
                }
                w.selectTracks(*idx)
                w.build(dst)
                return out to "$name.webm"
            }
            throw IOException("video and audio formats cannot be joined")
        } finally {
            vsrc.close(); asrc.close(); dst.close()
        }
    }

    // ------------------------------------------------------------------ fetching

    /** Size the link itself states (-1 when it does not). */
    private fun probe(s: Stream): Long =
        android.net.Uri.parse(s.content).getQueryParameter("clen")?.toLongOrNull() ?: -1L

    /** The same quality and sound track from a fresh lookup, after a link was refused. */
    private fun renew(item: DownloadItem, old: Stream, tier: Int, size: Long): Stream {
        val page = JSONObject(item.extRequest).getString("page")
        val r = StreamResolver.resolve(app, page, tier)
        return (r.videos + r.audios + listOfNotNull(r.video, r.audio))
            .mapNotNull { (it.extra as? NpStream)?.stream }
            .firstOrNull {
                it.itagItem?.id == old.itagItem?.id &&
                    (it as? AudioStream)?.audioTrackId == (old as? AudioStream)?.audioTrackId &&
                    (size <= 0 || probe(it) == size)
            } ?: throw IOException("http_403")
    }

    /** Fresh cache key for every renewal, so an expired answer is never handed back. */
    private val fresh = AtomicInteger(100)

    private fun online(): Boolean =
        (app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
            .activeNetworkInfo?.isConnected == true

    /**
     * Fetches [s] into [into] as 2 MB blocks over several connections, with the request the player itself
     * makes. Each block's progress is saved beside the file, so a later run fetches only what is missing.
     * Counts [base] + its own bytes into the item's progress.
     */
    private fun fetch(item: DownloadItem, s: Stream, into: File, base: Long) {
        if (s.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) {
            throw IOException("this kind of stream (live / HLS / DASH) cannot be saved")
        }
        val total = probe(s).takeIf { it > 0 } ?: s.itagItem?.contentLength?.takeIf { it > 0 }
            ?: throw IOException("size unknown, cannot be saved")
        val blocks = ((total + CHUNK - 1) / CHUNK).toInt()
        val done = AtomicLongArray(blocks)

        // Saved progress counts only for the same stream of the same size.
        val state = File(into.path + ".state")
        val id = "${s.itagItem?.id}|${(s as? AudioStream)?.audioTrackId}|$total"
        val saved = if (state.isFile && into.length() == total) state.readText().split('\n') else emptyList()
        if (saved.size == 2 && saved[0] == id) {
            saved[1].split(',').forEachIndexed { i, v -> if (i < blocks) done.set(i, v.toLongOrNull() ?: 0L) }
        } else {
            state.delete()
            into.delete()
        }
        RandomAccessFile(into, "rw").use { it.setLength(total) }

        fun sum(): Long = (0 until blocks).sumOf { done.get(it) }
        fun save() {
            runCatching {
                val tmp = File(state.path + ".tmp")
                tmp.writeText(id + "\n" + (0 until blocks).joinToString(",") { done.get(it).toString() })
                tmp.renameTo(state)
            }
        }
        if ((into.parentFile?.usableSpace ?: Long.MAX_VALUE) < total - sum()) throw IOException("not enough storage")

        val next = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val link = AtomicReference(s)
        val renews = AtomicInteger()
        fun going() = failure.get() == null && item.state == DownloadItem.State.RUNNING

        fun renewLink(used: Stream) = synchronized(link) {
            // Another connection may have renewed it already.
            if (link.get() === used) {
                if (renews.incrementAndGet() > 3) throw IOException("http_403")
                link.set(renew(item, used, fresh.incrementAndGet(), total))
            }
        }

        fun work() {
            val source = YoutubeHttpDataSource.Factory()
                .setRangeParameterEnabled(true).setRnParameterEnabled(true).createDataSource()
            val buf = ByteArray(32 * 1024)
            RandomAccessFile(into, "rw").use { out ->
                while (going()) {
                    val i = next.getAndIncrement()
                    if (i >= blocks) break
                    val start = i * CHUNK
                    val size = minOf(CHUNK, total - start)
                    var errors = 0
                    while (done.get(i) < size && going()) {
                        val used = link.get()
                        val from = start + done.get(i)
                        try {
                            source.open(
                                DataSpec.Builder().setUri(used.content).setPosition(from)
                                    .setLength(size - done.get(i)).build()
                            )
                            out.seek(from)
                            var got = 0L
                            while (done.get(i) < size && going()) {
                                val n = source.read(buf, 0, minOf(buf.size.toLong(), size - done.get(i)).toInt())
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done.addAndGet(i, n.toLong())
                                got += n
                                errors = 0
                                renews.set(0)
                            }
                            if (got == 0L && going()) throw IOException("connection ended early")
                        } catch (e: HttpDataSource.InvalidResponseCodeException) {
                            val code = e.responseCode
                            if (code == 401 || code == 403) renewLink(used)
                            else if ((code != 429 && code < 500) || ++errors > 8) throw IOException("http_$code")
                            else Thread.sleep(1_500L * errors)
                        } catch (e: IOException) {
                            // Without a network, wait for it instead of using up the retries.
                            if (!online()) Thread.sleep(2_000L)
                            else if (++errors > 8) throw e
                            else Thread.sleep(1_500L * errors)
                        } finally {
                            source.close()
                        }
                    }
                }
            }
        }

        val connections = Prefs(app).downloadConnections.coerceIn(1, 4)
        val workers = List(connections) {
            thread(name = "stream-part") {
                try {
                    work()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        var last = 0L
        var savedAt = 0L
        while (workers.any { it.isAlive }) {
            workers.firstOrNull { it.isAlive }?.join(400)
            item.done = base + sum()
            last = DownloadCenter.tick(last)
            if (System.currentTimeMillis() - savedAt > 1_000) {
                save()
                savedAt = System.currentTimeMillis()
            }
        }
        item.done = base + sum()
        save()
        awaitRunning(item)
        failure.get()?.let { throw it }
    }
}
