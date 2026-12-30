package com.orbit.browser.browser

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** What a tab asked the network for (only kept while Settings -> Network log is on). */
object NetworkLog {
    class Entry(val time: Long, val method: String, val url: String, val type: String, val blocked: Boolean)

    private const val MAX = 400
    private val logs = ConcurrentHashMap<Long, ArrayDeque<Entry>>()

    fun add(tabId: Long, e: Entry) {
        val q = logs.getOrPut(tabId) { ArrayDeque() }
        synchronized(q) {
            if (q.size >= MAX) q.removeFirst()
            q.addLast(e)
        }
    }

    /** A new page was asked for: the list starts again. */
    fun clear(tabId: Long) {
        logs[tabId]?.let { synchronized(it) { it.clear() } }
    }

    fun forget(tabId: Long) {
        logs.remove(tabId)
    }

    fun entries(tabId: Long): List<Entry> = logs[tabId]?.let { synchronized(it) { it.toList() } }.orEmpty()

    fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** A self-contained page (newest first, filter by kind, text search). Every address is escaped. */
    fun html(list: List<Entry>, title: String, dark: Boolean): String {
        val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val bg = if (dark) "#121212" else "#ffffff"
        val fg = if (dark) "#eeeeee" else "#1b1b1b"
        val dim = if (dark) "#b0b0b0" else "#555555"
        val line = if (dark) "#2c2c2c" else "#e3e3e3"
        return buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<title>").append(esc(title)).append("</title><style>")
            append("body{margin:0;background:$bg;color:$fg;font:14px sans-serif}")
            append("#bar{position:sticky;top:0;background:$bg;padding:8px;border-bottom:1px solid $line;display:flex;gap:6px}")
            append("#bar select,#bar input{background:transparent;color:$fg;border:1px solid $line;border-radius:4px;padding:6px;font-size:14px}")
            append("#bar input{flex:1;min-width:0}")
            append(".r{padding:8px 10px;border-bottom:1px solid $line;word-break:break-all}")
            append(".r.b{opacity:.55}.t{color:$dim;font-size:12px}")
            append(".k{display:inline-block;padding:0 6px;margin-left:6px;border-radius:3px;color:#fff;background:#5c91cb;font-size:11px}")
            append(".k.x{background:#cd8282}")
            append("</style></head><body><div id=\"bar\"><select id=\"f\"><option value=\"\">All</option>")
            for (k in listOf("document", "script", "stylesheet", "image", "media", "font", "xhr", "other", "blocked")) {
                append("<option value=\"").append(k).append("\">").append(k).append("</option>")
            }
            append("</select><input id=\"q\" placeholder=\"Filter\"></div><div id=\"list\">")
            if (list.isEmpty()) append("<div class=\"r t\">-</div>")
            for (e in list.asReversed()) {
                val kind = e.type
                append("<div class=\"r").append(if (e.blocked) " b" else "").append("\" data-k=\"").append(esc(kind))
                append("\" data-b=\"").append(if (e.blocked) "1" else "0").append("\"><div class=\"t\">")
                append(clock.format(Date(e.time))).append(' ').append(esc(e.method))
                append("<span class=\"k").append(if (e.blocked) " x" else "").append("\">")
                append(if (e.blocked) "blocked" else esc(kind)).append("</span></div>")
                append(esc(e.url)).append("</div>")
            }
            append("</div><script>")
            append("var f=document.getElementById('f'),q=document.getElementById('q'),rows=document.querySelectorAll('.r');")
            append("function go(){var k=f.value,t=q.value.toLowerCase();rows.forEach(function(r){")
            append("var ok=(!k||(k==='blocked'?r.dataset.b==='1':r.dataset.k===k))&&(!t||r.textContent.toLowerCase().indexOf(t)>=0);")
            append("r.style.display=ok?'':'none';});}")
            append("f.onchange=go;q.oninput=go;</script></body></html>")
        }
    }

    /** Plain text of the list (what the Copy button puts on the clipboard). */
    fun text(list: List<Entry>): String = list.joinToString("\n") { (if (it.blocked) "[blocked] " else "") + it.method + " " + it.url }

    /** Short group name for the filter. */
    fun kind(type: String): String = when (type) {
        "xmlhttprequest", "fetch" -> "xhr"
        "subdocument", "document" -> "document"
        "stylesheet", "script", "image", "media", "font" -> type
        else -> "other"
    }
}
