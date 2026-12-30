package com.orbit.browser.adblock

import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Direct-mapped cache of blocking decisions.
 *
 * A page often requests the same address more than once: the same measurement pixel,
 * the same font, the same API called again and again in infinite scroll. Although the engine
 * query is cheap, all of these repeats queue up on the network thread
 * and delayed the start of the request.
 *
 * No locks: each slot is written and read atomically as a single reference. In the worst
 * case two threads collide on the same slot and one misses -- the result
 * is then computed by the engine again, so no wrong decision is produced.
 */
class DecisionCache(capacityPow2: Int = 512) {

    private val mask = capacityPow2 - 1
    private val slots = AtomicReferenceArray<Entry>(capacityPow2)

    private class Entry(
        val url: String,
        val source: String,
        val type: String,
        val method: String,
        val verdict: Int
    )

    /** @return an [AdblockEngine] `VERDICT_*` value, or `null` if it is not in the cache. */
    fun get(url: String, source: String, type: String, method: String): Int? {
        val e = slots.get(index(url, source, type)) ?: return null
        // The method does not take part in the index: almost every request is GET, and different
        // methods of the same address share the slot and are told apart here.
        if (e.method != method) return null
        // On the same page `source` is usually the same String object; the comparison
        // ends at the reference check.
        if (e.type !== type && e.type != type) return null
        if (e.source !== source && e.source != source) return null
        if (e.url != url) return null
        return e.verdict
    }

    fun put(url: String, source: String, type: String, method: String, verdict: Int) {
        slots.set(index(url, source, type), Entry(url, source, type, method, verdict))
    }

    /** Called when the engine changes or blocking is switched off and on. */
    fun clear() {
        for (i in 0..mask) slots.set(i, null)
    }

    private fun index(url: String, source: String, type: String): Int {
        // String.hashCode() is cached on the object after the first call; here
        // it is not recomputed.
        var h = url.hashCode()
        h = h * 31 + source.hashCode()
        h = h * 31 + type.hashCode()
        h = h xor (h ushr 16)
        return h and mask
    }
}
