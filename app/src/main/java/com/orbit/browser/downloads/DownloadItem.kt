package com.orbit.browser.downloads

import okhttp3.Call
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** One download. Fields change from the worker thread, so they are volatile. */
class DownloadItem(
    val id: Long,
    val url: String,
    @Volatile var fileName: String,
    @Volatile var mime: String?,
    val userAgent: String?,
    val referer: String?,
    val created: Long = System.currentTimeMillis()
) {
    enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED }

    @Volatile var state = State.QUEUED
    @Volatile var total = -1L
    @Volatile var done = 0L
    @Volatile var error = ""

    /** `content://` (Android 10+) or `file://` address of the finished file. */
    @Volatile var savedUri: String? = null

    /** The server answered the first request (size, range support, name are known). */
    @Volatile var probed = false

    /** The server accepts `Range` requests, so the file can be fetched in parts and resumed. */
    @Volatile var ranges = false

    /** Connections allowed at the moment; goes down when the server throttles. */
    @Volatile var connections = 1

    /** Parts of the file with their progress (empty for a plain single stream). */
    @Volatile var segments: List<Segment> = emptyList()

    /** Made by StreamJobs (a YouTube stream that is fetched and joined by the app itself), not by the engine. */
    @Volatile var external = false

    /** What an external job needs to run again (JSON); empty for normal downloads. */
    @Volatile var extRequest = ""

    /** Running HTTP calls, so that pause/remove can cut them at once. */
    val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()

    class Segment(val start: Long, val end: Long, @Volatile var done: Long = 0L) {
        @Volatile var tries = 0
        val remaining: Long get() = end - start + 1 - done
    }

    val isActive: Boolean get() = state == State.QUEUED || state == State.RUNNING

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("url", url); put("name", fileName); put("mime", mime ?: "")
        put("ua", userAgent ?: ""); put("ref", referer ?: ""); put("created", created)
        put("state", state.name); put("total", total); put("done", done)
        put("error", error); put("saved", savedUri ?: "")
        put("ext", external); put("extreq", extRequest)
        put("probed", probed); put("ranges", ranges); put("conn", connections)
        val arr = JSONArray()
        segments.forEach { arr.put(JSONArray().put(it.start).put(it.end).put(it.done)) }
        put("segs", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadItem? = try {
            DownloadItem(
                o.getLong("id"), o.getString("url"), o.optString("name", "download"),
                o.optString("mime").ifEmpty { null }, o.optString("ua").ifEmpty { null },
                o.optString("ref").ifEmpty { null }, o.optLong("created")
            ).also {
                it.state = try {
                    State.valueOf(o.optString("state"))
                } catch (_: Exception) {
                    State.FAILED
                }
                // A download that was running when the app died continues from its part file.
                if (it.state == State.RUNNING) it.state = State.QUEUED
                it.total = o.optLong("total", -1L)
                it.done = o.optLong("done")
                it.error = o.optString("error")
                it.savedUri = o.optString("saved").ifEmpty { null }
                it.external = o.optBoolean("ext")
                it.extRequest = o.optString("extreq")
                // Such a job cannot run on its own after the app died: it waits to be resumed (started again).
                if (it.external && (it.state == State.QUEUED || it.state == State.RUNNING)) it.state = State.PAUSED
                it.probed = o.optBoolean("probed")
                it.ranges = o.optBoolean("ranges")
                it.connections = o.optInt("conn", 1).coerceAtLeast(1)
                o.optJSONArray("segs")?.let { a ->
                    it.segments = List(a.length()) { i ->
                        val t = a.getJSONArray(i)
                        Segment(t.getLong(0), t.getLong(1), t.getLong(2))
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
