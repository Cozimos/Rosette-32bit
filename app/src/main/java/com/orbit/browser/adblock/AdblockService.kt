package com.orbit.browser.adblock

import com.orbit.browser.net.DohController
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.orbit.browser.data.Prefs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * Downloading and compiling filter lists, and the engine lifecycle.
 *
 * Re-parsing 3 MB of text on a cold start takes seconds on weak devices,
 * so the compiled engine is serialized to disk; on subsequent
 * starts only this binary file is read.
 */
class AdblockService private constructor(context: Context) {

    private val app = context.applicationContext
    private val prefs = Prefs(app)

    /**
     * Download and build. Runs at background priority: on a cold start
     * parsing a 4 MB list at the same priority as the UI thread
     * meant a delayed first frame on a weak device.
     */
    private val io = background("adblock", Process.THREAD_PRIORITY_BACKGROUND)

    /**
     * Engine queries made while a page is running (generic cosmetic selectors).
     * Kept separate so it does not queue behind downloads; since it is a single thread
     * queries are processed in order without piling up. The page waits for
     * the result, so it has slightly higher priority than downloads.
     */
    private val queries = background("adblock-query", Process.THREAD_PRIORITY_DEFAULT + 2)

    private val main = Handler(Looper.getMainLooper())

    /** Cache of per-request decisions; cleared when the engine changes. */
    val decisions = DecisionCache()

    private val filtersDir = File(app.filesDir, "filters")
    private val engineFile = File(app.filesDir, "engine.bin")
    private val hostsFile = File(app.filesDir, "hosts.bin")

    @Volatile
    var engine: AdblockEngine = AdblockEngine.empty()
        private set

    /**
     * Fast path for pure host rules. Installed **before** the engine:
     * the ~670 KB table is read in milliseconds while the full engine takes
     * ~900 ms on this device class. That way blocking also works while the
     * engine is being prepared.
     */
    @Volatile
    var hosts: HostBlocklist = HostBlocklist.EMPTY
        private set

    @Volatile
    var state: State = State.IDLE

    /** Increases whenever a new engine is installed; page-level caches are tied to it. */
    @Volatile
    var generation = 0

    /** Short reason of the last failure, for the Settings screen. */
    @Volatile
    var lastError: String = ""
        private set

    private val listeners = ArrayList<(State) -> Unit>()

    enum class State { IDLE, LOADING, READY, FAILED }

    /**
     * Moves an engine query made while a page is running to the background.
     * Returning the result to the main thread is the caller's job ([postMain]).
     */
    fun query(block: () -> Unit) {
        queries.execute(block)
    }

    fun postMain(block: () -> Unit) {
        main.post(block)
    }

    fun addListener(l: (State) -> Unit) {
        listeners.add(l)
        l(state)
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    private fun publish(s: State) {
        state = s
        main.post { for (l in ArrayList(listeners)) l(s) }
    }

    /** Called on app start; the fast path is the compiled engine on disk. */
    fun start() {
        if (state == State.LOADING) return
        publish(State.LOADING)
        lastError = ""
        if (!NativeAdblock.available) lastError = "native library not loaded: " + NativeAdblock.loadError
        io.execute {
            try {
                val stamp = currentStamp()
                // The fast path is installed before the full engine.
                loadHostsCache(stamp)
                if (stamp == prefs.engineStamp && engineFile.isFile) {
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    // The file is read on the native side: a 12 MB byte array
                    // does not pass through the Java heap on every cold start.
                    val cached = AdblockEngine.fromCacheFile(engineFile)
                    if (cached != null) {
                        val tDone = android.os.SystemClock.elapsedRealtime()
                        Log.i(
                            TAG,
                            "engine restored from cache: ${engineFile.length() / 1024} KB, " +
                                "toplam ${tDone - t0} ms"
                        )
                        install(cached)
                        releaseFreeMemory()
                        publish(State.READY)
                        // When the engine comes from the cache the rebuild path
                        // never runs; if the fast-path table is missing (version
                        // upgrade) it is generated once here.
                        ensureHosts(stamp)
                        maybeAutoUpdate()
                        return@execute
                    }
                    lastError = "engine cache unreadable"
                    Log.w(TAG, "Cache unreadable, rebuilding lists")
                }
                // The process died before the last build with the same input finished
                // (mostly OOM). Retrying on startup meant the same crash on every
                // start. The fast-path table still blocks; the build is retried when the list
                // selection or content changes (the stamp changes) or when
                // the user updates manually.
                if (prefs.pendingBuildStamp == stamp) {
                    lastError = "previous build was killed (out of memory?)"
                    Log.w(TAG, "Previous build did not complete; automatic retry skipped")
                    buildHosts(ruleSources())
                    publish(State.FAILED)
                    return@execute
                }
                if (!rebuildFromDisk(stamp)) {
                    // No lists at all: first run. Download and build.
                    refreshNow(force = true)
                } else {
                    maybeAutoUpdate()
                }
            } catch (t: Throwable) {
                lastError = t.javaClass.simpleName + ": " + (t.message ?: "").take(120)
                Log.e(TAG, "Could not set up engine", t)
                publish(State.FAILED)
            }
        }
    }

    /** Downloads the lists and rebuilds the engine. */
    fun refresh(onDone: ((Boolean) -> Unit)? = null) {
        io.execute {
            val ok = try {
                refreshNow(force = true)
            } catch (t: Throwable) {
                Log.e(TAG, "Update failed", t)
                false
            }
            onDone?.let { cb -> main.post { cb(ok) } }
        }
    }

    /** Rebuilds without downloading after a settings change. */
    fun rebuild() {
        io.execute {
            try {
                rebuildFromDisk(currentStamp())
            } catch (t: Throwable) {
                Log.e(TAG, "Rebuild failed", t)
            }
        }
    }

    // ------------------------------------------------------------------ internals

    private fun maybeAutoUpdate() {
        val age = System.currentTimeMillis() - prefs.lastListUpdate
        if (age > UPDATE_INTERVAL_MS) {
            io.execute {
                try {
                    refreshNow(force = false)
                } catch (t: Throwable) {
                    Log.w(TAG, "Automatic update skipped: ${t.message}")
                }
            }
        }
    }

    private fun refreshNow(force: Boolean): Boolean {
        publish(State.LOADING)
        filtersDir.mkdirs()
        var downloaded = 0
        for (id in prefs.enabledLists) {
            val list = FilterLists.byId(id) ?: continue
            val target = File(filtersDir, "$id.txt")
            if (!force && target.isFile &&
                System.currentTimeMillis() - target.lastModified() < UPDATE_INTERVAL_MS
            ) continue
            try {
                if (download(list.url, target)) downloaded++
            } catch (t: Throwable) {
                Log.w(TAG, "${list.id} indirilemedi: ${t.message}")
            }
        }
        for (url in prefs.customFilterUrls) {
            if (url.isBlank()) continue
            val id = "custom_" + url.hashCode().toUInt().toString(16)
            val target = File(filtersDir, "$id.txt")
            if (!force && target.isFile &&
                System.currentTimeMillis() - target.lastModified() < UPDATE_INTERVAL_MS
            ) continue
            try {
                if (download(url, target)) downloaded++
            } catch (t: Throwable) {
                Log.w(TAG, "Custom list $url could not be downloaded: ${t.message}")
            }
        }
        if (downloaded > 0) prefs.lastListUpdate = System.currentTimeMillis()
        return rebuildFromDisk(currentStamp())
    }

    /**
     * Builds the engine from the lists on disk.
     * @return true if a usable engine was installed
     */
    private fun rebuildFromDisk(stamp: String): Boolean {
        val sources = ruleSources()
        // The fast path is produced before the engine so blocking works
        // even while the build takes a long time.
        buildHosts(sources)

        // If the process dies during the build the marker stays; [start] sees it and
        // does not retry with the same input. As long as the process lives (including
        // exceptions) the marker is cleared.
        prefs.pendingBuildStamp = stamp
        try {
            val built = AdblockEngine.fromFiles(sources.paths, sources.extra)
            if (built == null) {
                lastError = "engine build returned nothing"
                publish(State.FAILED)
                return false
            }

            // Serialization must happen BEFORE installation: [install] hands ownership of the handle
            // to the running engine and [built] becomes invalid.
            // Save the compiled engine: the next start takes milliseconds instead of seconds.
            // If we cannot write, the stamp is cleared; otherwise a stale cache
            // would be loaded at startup as if it were current.
            val saved = try {
                built.serializeTo(engineFile)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not write engine to cache: ${t.message}")
                false
            }
            prefs.engineStamp = if (saved) stamp else ""

            // If the cache was written, the engine is set up again from it, from the mapped file,
            // and the built copy is dropped. Otherwise, for the whole session in which the build ran,
            // the engine carried its own 12 MB copy and the fragmentation
            // left over from the build (SM-T320: native heap 56 MB;
            // 15 MB after a restart). The list update runs every 3 days and on every
            // list setting change, going through this path.
            val mapped = if (saved) AdblockEngine.fromCacheFile(engineFile) else null
            if (mapped != null) {
                built.close()
                install(mapped)
            } else {
                install(built)
            }
            publish(State.READY)
            return sources.used > 0
        } finally {
            prefs.pendingBuildStamp = ""
            // The build's temporary structures and (if any) the old engine have been freed;
            // the allocator does not return those pages by itself.
            releaseFreeMemory()
        }
    }

    /**
     * Returns free pages held by the native allocator to the system. Called after a build and
     * after a cache restore, and also when the system asks for memory.
     */
    fun releaseFreeMemory() {
        if (!NativeAdblock.available) return
        try {
            NativeAdblock.nativeReleaseFreeMemory()
        } catch (_: Throwable) {
            // Old .so: symbol missing, the release is skipped.
        }
    }

    /**
     * Engine input: paths of the list files on disk and a small extra text
     * (the bundled starter list, rules the user wrote by hand).
     *
     * List texts are not read here; the native side reads the files itself.
     * Previously ~8 MB of text was multiplied several times on the Java heap.
     */
    private class RuleSources(val paths: Array<String>, val extra: String, val used: Int)

    private fun ruleSources(): RuleSources {
        val paths = ArrayList<String>()
        for (id in prefs.enabledLists) {
            val f = File(filtersDir, "$id.txt")
            if (f.isFile) paths.add(f.absolutePath)
        }
        for (url in prefs.customFilterUrls) {
            val id = "custom_" + url.hashCode().toUInt().toString(16)
            val f = File(filtersDir, "$id.txt")
            if (f.isFile) paths.add(f.absolutePath)
        }
        val extra = StringBuilder()
        // Bundled starter list (2.5 KB): protects on first start without waiting for the network.
        if (paths.isEmpty()) {
            extra.append(app.assets.open(BUNDLED_LIST).bufferedReader().use { it.readText() })
        }
        prefs.customRules.takeIf { it.isNotBlank() }?.let { extra.append('\n').append(it) }
        return RuleSources(paths.toTypedArray(), extra.toString(), paths.size)
    }

    /**
     * Builds the fast-path table from the lists once if it is missing. The engine is already
     * installed so there is no hurry; it is queued behind the
     * other pending jobs.
     */
    private fun ensureHosts(stamp: String) {
        if (hosts.size > 0 || stamp != prefs.engineStamp) return
        io.execute {
            try {
                val t0 = android.os.SystemClock.elapsedRealtime()
                buildHosts(ruleSources())
                Log.i(
                    TAG,
                    "fast path built from lists: ${hosts.size} hosts, " +
                        "${android.os.SystemClock.elapsedRealtime() - t0} ms"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Could not build fast path: ${t.message}")
            }
        }
    }

    /**
     * Sets up the fast-path table from disk. If the stamp does not match, nothing
     * is done: the table will be regenerated in [rebuildFromDisk] shortly.
     */
    private fun loadHostsCache(stamp: String) {
        if (stamp != prefs.engineStamp || !hostsFile.isFile) return
        try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val table = HostBlocklist.fromBytes(hostsFile.readBytes())
            hosts = table
            Log.i(
                TAG,
                "fast path installed: ${table.size} hosts, " +
                    "${android.os.SystemClock.elapsedRealtime() - t0} ms"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Could not read fast path: ${t.message}")
        }
    }

    /** Builds the fast-path table from the lists, writes it to disk, then sets it up from disk. */
    private fun buildHosts(sources: RuleSources) {
        val ok = try {
            NativeAdblock.available &&
                NativeAdblock.nativeHostsToFile(sources.paths, sources.extra, hostsFile.absolutePath)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not build fast path: ${t.message}")
            false
        }
        if (!ok) return
        try {
            // ~700 KB; the lookup table is already held on the Java side.
            hosts = HostBlocklist.fromBytes(hostsFile.readBytes())
        } catch (t: Throwable) {
            Log.w(TAG, "Could not read fast path: ${t.message}")
        }
    }

    private fun install(built: AdblockEngine) {
        built.loadBundledResources()
        val current = engine
        if (current.isValid()) current.swap(built) else engine = built
        // Decisions of the old engine may no longer be valid.
        decisions.clear()
        generation++
    }

    /**
     * Downloads the list and writes it to [target]. The body streams line by line straight to the file;
     * previously it was first read entirely into a String and, with `!#include`, copied again into a
     * double-capacity `StringBuilder` (for the largest list
     * ~10 MB on the Java heap). It is written to a temporary file first; if the download
     * is interrupted or the list is absurdly short, the old file is kept.
     *
     * @return true if the new list was put in place
     */
    private fun download(url: String, target: File): Boolean {
        val tmp = File(target.path + ".part")
        try {
            tmp.bufferedWriter().use { out -> fetchInto(url, out, 0) }
            if (tmp.length() <= MIN_LIST_BYTES) return false
            return tmp.renameTo(target)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Resolves `!#include <file>` directives and writes the list to [out].
     * uBlock Origin's main list splits most of its content into parts
     * this way, so if they are not resolved almost the whole list is lost.
     */
    private fun fetchInto(url: String, out: java.io.Writer, depth: Int) {
        val base = url.substringBeforeLast('/', "")
        httpGet(url) { reader ->
            reader.lineSequence().forEach { line ->
                if (line.startsWith("!#include ") && depth < MAX_INCLUDE_DEPTH) {
                    val rel = line.removePrefix("!#include ").trim()
                    if (rel.isEmpty() || rel.contains("..") || base.isEmpty()) return@forEach
                    try {
                        fetchInto("$base/$rel", out, depth + 1)
                    } catch (t: Throwable) {
                        Log.w(TAG, "include could not be fetched: $rel (${t.message})")
                    }
                } else {
                    out.write(line)
                    out.write('\n'.code)
                }
            }
        }
    }

    private fun httpGet(url: String, body: (java.io.BufferedReader) -> Unit) {
        val conn = DohController.open(URL(url))
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept-Encoding", "gzip")
        conn.setRequestProperty("User-Agent", "Orbit-Browser")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val raw = conn.inputStream
            val stream = if (conn.contentEncoding?.contains("gzip", true) == true) {
                GZIPInputStream(raw)
            } else raw
            stream.bufferedReader().use(body)
        } finally {
            conn.disconnect()
        }
    }

    /** Summarizes which input the engine was built from; if it changes the cache is invalid. */
    private fun currentStamp(): String {
        val sb = StringBuilder(ENGINE_FORMAT)
        for (id in prefs.enabledLists.sorted()) {
            val f = File(filtersDir, "$id.txt")
            sb.append('|').append(id).append(':').append(f.length()).append('@').append(f.lastModified())
        }
        for (url in prefs.customFilterUrls.sorted()) {
            val id = "custom_" + url.hashCode().toUInt().toString(16)
            val f = File(filtersDir, "$id.txt")
            sb.append('|').append(id).append(':').append(f.length()).append('@').append(f.lastModified())
        }
        sb.append("|customRules:").append(prefs.customRules.hashCode())
        return sb.toString()
    }

    companion object {
        private const val TAG = "Adblock"

        /** Single-threaded pool with lower priority than the main thread. */
        private fun background(name: String, priority: Int) =
            Executors.newSingleThreadExecutor { r ->
                Thread({
                    Process.setThreadPriority(priority)
                    r.run()
                }, name).apply { isDaemon = true }
            }

        /**
         * Increase when the serialization format changes; invalidates old caches.
         * v2: adblock 0.13 (FlatBuffers); the `engine.bin` of 0.10 cannot be read.
         * v3: adblock 0.13.6 -- data format 8 -> 9 (`$to=` buckets). The old
         * file would be rejected anyway; when the stamp changes, 11 MB is not read
         * and decoded for nothing, the engine is directly rebuilt once.
         * v4: 3 bytes of padding at the start of the file; the engine uses the file
         * by mapping it without copying (see lib.rs `nativeFromCacheFile`).
         */
        private const val ENGINE_FORMAT = "v4"

        private const val BUNDLED_LIST = "default_filters.txt"
        private const val UPDATE_INTERVAL_MS = 3L * 24 * 60 * 60 * 1000
        private const val MIN_LIST_BYTES = 256

        /** A list can include other lists; limit against loops. */
        private const val MAX_INCLUDE_DEPTH = 3

        @Volatile
        private var instance: AdblockService? = null

        fun get(context: Context): AdblockService =
            instance ?: synchronized(this) {
                instance ?: AdblockService(context).also { instance = it }
            }
    }
}
