package com.orbit.browser.media

/** Reads WebVTT and SRT into timed plain-text lines. */
object SubtitleParser {
    class Line(val start: Long, val end: Long, val text: String)

    private val TIME = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{3})""")
    private val TAG = Regex("<[^>]*>")

    fun parse(body: String): List<Line> {
        val rows = body.removePrefix("\uFEFF").replace("\r", "").split('\n')
        val out = ArrayList<Line>()
        var i = 0
        while (i < rows.size) {
            val row = rows[i++]
            if (!row.contains("-->")) continue
            val t = TIME.findAll(row).map { ms(it) }.take(2).toList()
            val text = StringBuilder()
            while (i < rows.size && rows[i].isNotEmpty()) {
                val clean = unescape(rows[i++].replace(TAG, "")).trim()
                if (clean.isEmpty()) continue
                if (text.isNotEmpty()) text.append('\n')
                text.append(clean)
            }
            if (t.size == 2 && text.isNotEmpty()) out.add(Line(t[0], t[1], text.toString()))
        }
        out.sortBy { it.start }
        return out
    }

    /** The newest line showing at [at] (auto captions overlap), or null. */
    fun at(lines: List<Line>, at: Long): String? {
        var lo = 0
        var hi = lines.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].start <= at) lo = mid + 1 else hi = mid
        }
        for (i in lo - 1 downTo maxOf(0, lo - 4)) if (at < lines[i].end) return lines[i].text
        return null
    }

    private fun ms(m: MatchResult): Long {
        val (h, min, s, f) = m.destructured
        return ((h.toLongOrNull() ?: 0L) * 3600 + min.toLong() * 60 + s.toLong()) * 1000 + f.toLong()
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
        .replace("&#39;", "'").replace("&quot;", "\"").replace("&amp;", "&")
}
