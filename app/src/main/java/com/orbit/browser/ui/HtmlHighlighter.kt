package com.orbit.browser.ui

/**
 * Colours HTML for the source viewer: tags, attribute names, values, links (href / src ...), comments,
 * doctype, entities, and the body of <script> / <style>. One pass, no regex, escapes everything it writes.
 */
object HtmlHighlighter {
    private val linkAttrs = setOf(
        "href", "src", "action", "poster", "data", "srcset", "data-src", "data-href", "cite", "formaction",
        "manifest", "background", "xlink:href", "longdesc", "ping"
    )

    fun highlight(src: String): String {
        // Not markup (JSON, CSS, plain text): escaped only.
        if (src.indexOf('<') < 0) return escape(src)
        val sb = StringBuilder(src.length + src.length / 2)
        val n = src.length
        var i = 0
        while (i < n) {
            val c = src[i]
            when {
                c == '<' && src.startsWith("<!--", i) -> {
                    val end = src.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
                    span(sb, "c", src, i, end)
                    i = end
                }
                c == '<' && (src.startsWith("<!", i) || src.startsWith("<?", i)) -> {
                    val end = src.indexOf('>', i).let { if (it < 0) n else it + 1 }
                    span(sb, "d", src, i, end)
                    i = end
                }
                c == '<' && i + 1 < n && (src[i + 1].isLetter() || src[i + 1] == '/') -> i = tag(src, i, sb)
                c == '&' -> {
                    val semi = src.indexOf(';', i)
                    if (semi in (i + 2)..(i + 10) && src.substring(i + 1, semi).all { it.isLetterOrDigit() || it == '#' }) {
                        span(sb, "e", src, i, semi + 1)
                        i = semi + 1
                    } else {
                        sb.append("&amp;")
                        i++
                    }
                }
                else -> {
                    var j = i
                    while (j < n && src[j] != '<' && src[j] != '&') j++
                    if (j == i) j = i + 1 // a stray '<'
                    appendEscaped(sb, src, i, j)
                    i = j
                }
            }
        }
        return sb.toString()
    }

    /** Writes one tag starting at [start]; returns the index after it (and after the body of script / style). */
    private fun tag(src: String, start: Int, sb: StringBuilder): Int {
        val n = src.length
        var i = start + 1
        sb.append("<span class=p>&lt;")
        var closing = false
        if (src[i] == '/') {
            sb.append('/')
            closing = true
            i++
        }
        sb.append("</span>")
        var j = i
        while (j < n && (src[j].isLetterOrDigit() || src[j] == '-' || src[j] == ':' || src[j] == '_' || src[j] == '.')) j++
        val name = src.substring(i, j).lowercase()
        span(sb, "t", src, i, j)
        i = j
        var selfClose = false
        while (i < n) {
            val c = src[i]
            if (c == '>') {
                sb.append("<span class=p>&gt;</span>")
                i++
                break
            }
            if (c == '/' && i + 1 < n && src[i + 1] == '>') {
                sb.append("<span class=p>/&gt;</span>")
                selfClose = true
                i += 2
                break
            }
            if (c.isWhitespace()) {
                sb.append(c)
                i++
                continue
            }
            if (c == '"' || c == '\'') { // a value with no name
                i = value(src, i, "v", sb)
                continue
            }
            var k = i
            while (k < n && !src[k].isWhitespace() && src[k] != '=' && src[k] != '>' && src[k] != '"' && src[k] != '\'' &&
                !(src[k] == '/' && k + 1 < n && src[k + 1] == '>')
            ) k++
            if (k == i) { // an odd character: keep it, keep going
                appendEscaped(sb, src, i, i + 1)
                i++
                continue
            }
            val attr = src.substring(i, k).lowercase()
            span(sb, "a", src, i, k)
            i = k
            var m = i
            while (m < n && src[m].isWhitespace()) m++
            if (m < n && src[m] == '=') {
                appendEscaped(sb, src, i, m) // the blanks before '='
                sb.append("<span class=p>=</span>")
                m++
                val afterEq = m
                while (m < n && src[m].isWhitespace()) m++
                appendEscaped(sb, src, afterEq, m)
                i = if (m < n) value(src, m, if (attr in linkAttrs) "u" else "v", sb) else m
            }
        }
        if (!closing && !selfClose && (name == "script" || name == "style")) {
            var end = src.indexOf("</$name", i, ignoreCase = true)
            if (end < 0) end = n
            if (end > i) {
                span(sb, "x", src, i, end)
                i = end
            }
        }
        return i
    }

    /** A quoted or bare attribute value starting at [at]; returns the index after it. */
    private fun value(src: String, at: Int, cls: String, sb: StringBuilder): Int {
        val n = src.length
        val q = src[at]
        val end = if (q == '"' || q == '\'') {
            src.indexOf(q, at + 1).let { if (it < 0) n else it + 1 }
        } else {
            var e = at
            while (e < n && !src[e].isWhitespace() && src[e] != '>') e++
            e
        }
        span(sb, cls, src, at, end)
        return end
    }

    private fun span(sb: StringBuilder, cls: String, src: String, from: Int, to: Int) {
        if (to <= from) return
        sb.append("<span class=").append(cls).append('>')
        appendEscaped(sb, src, from, to)
        sb.append("</span>")
    }

    private fun appendEscaped(sb: StringBuilder, s: String, from: Int, to: Int) {
        for (k in from until to) {
            when (val c = s[k]) {
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '&' -> sb.append("&amp;")
                else -> sb.append(c)
            }
        }
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        appendEscaped(sb, s, 0, s.length)
        return sb.toString()
    }

    /** The whole page: colours for a light or dark screen, wrapped lines, monospace. */
    fun page(text: String, dark: Boolean, note: String): String {
        val bg = if (dark) "#121212" else "#ffffff"
        val fg = if (dark) "#d4d4d4" else "#1b1b1b"
        val css = if (dark) {
            ".p{color:#78909c}.t{color:#82aaff;font-weight:bold}.a{color:#4dd0e1}.v{color:#ffb86c}" +
                ".u{color:#7fdc7f;text-decoration:underline}.c{color:#7f8c98;font-style:italic}.d{color:#c792ea}" +
                ".e{color:#f78c6c}.x{color:#b0bec5}"
        } else {
            ".p{color:#78909c}.t{color:#1565c0;font-weight:bold}.a{color:#00796b}.v{color:#b45309}" +
                ".u{color:#2e7d32;text-decoration:underline}.c{color:#6a737d;font-style:italic}.d{color:#8e24aa}" +
                ".e{color:#c2185b}.x{color:#424242}"
        }
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:0;background:$bg;color:$fg}pre{margin:0;padding:10px;font:12px/1.5 monospace;" +
            "white-space:pre-wrap;word-break:break-all;tab-size:2}$css</style></head><body><pre>" +
            highlight(text) + note + "</pre></body></html>"
    }
}
