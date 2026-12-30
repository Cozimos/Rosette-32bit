package com.orbit.browser.net

import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers requests that just failed, so the same request is not sent again at once.
 * The wait doubles with every repeated failure (base, 2x, 4x ... up to max). The first success, or
 * [clear] (a refresh made on purpose), wipes it.
 */
class NegativeCache(private val baseMs: Long, private val maxMs: Long) {
    private class Entry(@Volatile var until: Long = 0L, @Volatile var fails: Int = 0, @Volatile var note: String = "")

    private val map = ConcurrentHashMap<String, Entry>()
    private fun now() = System.nanoTime() / 1_000_000

    /** Milliseconds this request should still wait (0 = go ahead). */
    fun waitMs(key: String): Long {
        val e = map[key] ?: return 0L
        return (e.until - now()).coerceAtLeast(0L)
    }

    fun note(key: String): String = map[key]?.note.orEmpty()

    fun fail(key: String, note: String = "") {
        if (map.size > 512) map.clear()
        val e = map.getOrPut(key) { Entry() }
        val n = e.fails + 1
        e.fails = n
        e.note = note
        e.until = now() + minOf(maxMs, baseMs shl minOf(n - 1, 10))
    }

    fun ok(key: String) {
        map.remove(key)
    }

    fun clear() = map.clear()
}

/** What failed a moment ago is not asked again until its wait is over; a person's own refresh lifts it. */
object RequestPolicy {
    /** Host names that did not resolve (or were blocked): 20 s, doubling up to 5 minutes. */
    val dns = NegativeCache(20_000, 300_000)

    /** Pages the extractor could not read: 10 s, doubling up to 2 minutes. */
    val pages = NegativeCache(10_000, 120_000)

    fun userRefresh() {
        dns.clear()
        pages.clear()
    }
}
