package com.orbit.browser.adblock

/**
 * Fast path for pure `||host^` rules.
 *
 * About three quarters of the network rules in Orbit's lists consist of a single host
 * name. Going to the full engine for these -- crossing the JNI boundary,
 * parsing two addresses, looking up the public suffix list, taking the engine's
 * global lock -- is unnecessary. Here the decision is made by a binary search
 * over a sorted `LongArray`: no allocation, no lock, no JNI.
 *
 * The table is produced on the Rust side (`hosts.rs`) and verified against the full
 * engine with the `hostcheck` example: zero mismatches over 343,196 requests. Hosts named
 * in `@@` exceptions and in `$badfilter` counter-rules
 * never enter the table, so the fast path cannot override an exception.
 *
 * Second function: the table is read from disk in milliseconds, while the full engine takes
 * ~900 ms on this device class. So blocking also works while the engine is
 * being set up.
 */
class HostBlocklist private constructor(private val table: LongArray) {

    val size: Int get() = table.size

    /**
     * Is the host or one of its parent domains in the table?
     *
     * The rule `||example.com^` also blocks a request to `a.b.example.com`; so
     * the name is searched by trimming from the left. Trimming loops at most the
     * number of labels and does not allocate.
     */
    fun blocks(host: String): Boolean {
        if (host.isEmpty() || table.isEmpty()) return false
        var start = 0
        while (true) {
            if (find(hash(host, start)) ) return true
            val dot = host.indexOf('.', start)
            // Stop when two labels are left: single-label names are not looked up.
            if (dot < 0 || host.indexOf('.', dot + 1) < 0) return false
            start = dot + 1
        }
    }

    private fun find(h: Long): Boolean {
        var lo = 0
        var hi = table.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = table[mid]
            when {
                v < h -> lo = mid + 1
                v > h -> hi = mid - 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        /** Empty table: blocks nothing. */
        val EMPTY = HostBlocklist(LongArray(0))

        /**
         * Reads the output of `nativeHostsToFile`. The byte array consists of little-endian
         * sorted 64-bit digests.
         */
        fun fromBytes(bytes: ByteArray): HostBlocklist {
            val n = bytes.size / 8
            if (n == 0) return EMPTY
            val t = LongArray(n)
            var p = 0
            for (i in 0 until n) {
                var v = 0L
                for (b in 0 until 8) {
                    v = v or ((bytes[p + b].toLong() and 0xFF) shl (8 * b))
                }
                t[i] = v
                p += 8
            }
            return HostBlocklist(t)
        }

        /**
         * FNV-1a 64 -- must be exactly the same as `hash` in `hosts.rs`.
         * From position `from` to the end, converting to ASCII lower case.
         */
        internal fun hash(host: String, from: Int): Long {
            var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (i in from until host.length) {
                var c = host[i].code
                if (c in 65..90) c += 32
                h = h xor (c.toLong() and 0xFF)
                h *= 0x100000001b3L
            }
            return h
        }
    }
}
