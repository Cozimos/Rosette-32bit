package com.orbit.browser.script

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

/**
 * One installed userscript: the parsed `==UserScript==` header. The source itself lives in
 * a file ([ScriptStore.source]) so that listing the scripts never loads their code.
 */
data class UserScript(
    val id: String,
    val name: String,
    val namespace: String,
    val version: String,
    val description: String,
    val matches: List<String>,
    val includes: List<String>,
    val excludes: List<String>,
    val excludeMatches: List<String>,
    val runAt: String,
    val requires: List<String>,
    val resources: Map<String, String>,
    val grants: List<String>,
    val noFrames: Boolean,
    val downloadUrl: String,
    val enabled: Boolean = true,
    val installedAt: Long = System.currentTimeMillis()
) {

    private val allow: List<UrlPattern> by lazy {
        if (matches.isEmpty() && includes.isEmpty()) {
            listOf(UrlPattern.ALL_WEB)
        } else {
            matches.mapNotNull { UrlPattern.fromMatch(it) } + includes.mapNotNull { UrlPattern.fromInclude(it) }
        }
    }

    private val deny: List<UrlPattern> by lazy {
        excludes.mapNotNull { UrlPattern.fromInclude(it) } + excludeMatches.mapNotNull { UrlPattern.fromMatch(it) }
    }

    internal val allowPatterns: List<UrlPattern> get() = allow
    internal val denyPatterns: List<UrlPattern> get() = deny

    val runsAtStart: Boolean get() = runAt == RUN_START

    fun appliesTo(url: String): Boolean {
        val candidates = UrlPattern.candidates(url)
        if (deny.any { p -> candidates.any { p.test(it) } }) return false
        return allow.any { p -> candidates.any { p.test(it) } }
    }

    /** Whether the script asked for [api] (`xmlhttpRequest`, `GM_download`, `GM.openInTab`, ...). */
    fun allows(api: String): Boolean {
        val want = normalize(api)
        return grants.any { normalize(it) == want }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("namespace", namespace)
        put("version", version)
        put("description", description)
        put("matches", JSONArray(matches))
        put("includes", JSONArray(includes))
        put("excludes", JSONArray(excludes))
        put("excludeMatches", JSONArray(excludeMatches))
        put("runAt", runAt)
        put("requires", JSONArray(requires))
        put("resources", JSONObject(resources as Map<*, *>))
        put("grants", JSONArray(grants))
        put("noFrames", noFrames)
        put("downloadUrl", downloadUrl)
        put("enabled", enabled)
        put("installedAt", installedAt)
    }

    companion object {
        const val RUN_START = "document-start"
        const val RUN_END = "document-end"
        const val RUN_IDLE = "document-idle"

        private val HEADER_START = Regex("^//\\s*==UserScript==")
        private val HEADER_END = Regex("^//\\s*==/UserScript==")
        private val META = Regex("^//\\s*@([A-Za-z][A-Za-z0-9_:-]*)(?:\\s+(.*))?$")

        private fun normalize(api: String): String =
            api.lowercase(Locale.ROOT).removePrefix("gm_").removePrefix("gm.")

        fun fromJson(o: JSONObject): UserScript? = try {
            fun list(key: String): List<String> {
                val a = o.optJSONArray(key) ?: return emptyList()
                return List(a.length()) { a.optString(it) }
            }
            val res = LinkedHashMap<String, String>()
            o.optJSONObject("resources")?.let { r -> r.keys().forEach { k -> res[k] = r.optString(k) } }
            UserScript(
                id = o.getString("id"),
                name = o.getString("name"),
                namespace = o.optString("namespace"),
                version = o.optString("version"),
                description = o.optString("description"),
                matches = list("matches"),
                includes = list("includes"),
                excludes = list("excludes"),
                excludeMatches = list("excludeMatches"),
                runAt = o.optString("runAt", RUN_IDLE),
                requires = list("requires"),
                resources = res,
                grants = list("grants"),
                noFrames = o.optBoolean("noFrames"),
                downloadUrl = o.optString("downloadUrl"),
                enabled = o.optBoolean("enabled", true),
                installedAt = o.optLong("installedAt", System.currentTimeMillis())
            )
        } catch (_: Exception) {
            null
        }

        /**
         * Reads the metadata block of [source]. [sourceUrl] is where it came from: it resolves
         * relative `@require`/`@resource` addresses and names scripts that have no `@name`.
         * Returns null if there is no complete `==UserScript==` block.
         */
        fun parse(source: String, sourceUrl: String?): UserScript? {
            val meta = LinkedHashMap<String, MutableList<String>>()
            var inBlock = false
            var complete = false
            for (raw in source.removePrefix("\uFEFF").lineSequence()) {
                val line = raw.trim()
                if (!inBlock) {
                    if (HEADER_START.containsMatchIn(line)) inBlock = true
                    continue
                }
                if (HEADER_END.containsMatchIn(line)) {
                    complete = true
                    break
                }
                val m = META.matchEntire(line) ?: continue
                meta.getOrPut(m.groupValues[1]) { mutableListOf() }.add(m.groupValues[2].trim())
            }
            if (!complete) return null

            fun first(key: String): String? = meta[key]?.firstOrNull()?.takeIf { it.isNotEmpty() }
            fun all(key: String): List<String> = meta[key].orEmpty().filter { it.isNotEmpty() }

            val name = first("name") ?: nameFromUrl(sourceUrl) ?: return null
            val namespace = first("namespace").orEmpty()
            val resources = LinkedHashMap<String, String>()
            for (entry in all("resource")) {
                val parts = entry.split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) resolve(sourceUrl, parts[1])?.let { resources[parts[0]] = it }
            }
            val runAt = when (first("run-at")) {
                RUN_START -> RUN_START
                "document-body", RUN_END -> RUN_END
                else -> RUN_IDLE
            }
            return UserScript(
                id = md5("$namespace\n$name"),
                name = name,
                namespace = namespace,
                version = first("version").orEmpty(),
                description = first("description").orEmpty(),
                matches = all("match"),
                includes = all("include"),
                excludes = all("exclude"),
                excludeMatches = all("exclude-match"),
                runAt = runAt,
                requires = all("require").mapNotNull { resolve(sourceUrl, it) },
                resources = resources,
                grants = all("grant"),
                noFrames = meta.containsKey("noframes"),
                downloadUrl = first("downloadURL") ?: sourceUrl ?: first("updateURL").orEmpty()
            )
        }

        private fun nameFromUrl(url: String?): String? {
            val last = url?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/')
                ?.removeSuffix(".user.js")?.removeSuffix(".js") ?: return null
            if (last.isEmpty()) return null
            return try {
                URLDecoder.decode(last, "UTF-8")
            } catch (_: Exception) {
                last
            }
        }

        private fun resolve(base: String?, value: String): String? {
            if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
            if (base == null) return null
            return try {
                URL(URL(base), value).toString().takeIf { it.startsWith("http", true) }
            } catch (_: Exception) {
                null
            }
        }

        fun md5(text: String): String =
            MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

/**
 * A URL pattern as a regular expression. [source] only uses syntax that Java and
 * JavaScript share (`\x` escapes, `.*`, `[^/]+`, `(?:...)`), so the same text is also used
 * by the document-start script in the page.
 */
class UrlPattern(val source: String, val ignoreCase: Boolean) {

    private val regex: Regex by lazy {
        Regex(source, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
    }

    fun test(url: String): Boolean = try {
        regex.containsMatchIn(url)
    } catch (_: Exception) {
        false
    }

    companion object {
        val ALL_WEB = UrlPattern("^https?://.*$", true)

        private val MATCH = Regex("^(\\*|https?|file|ftp)://([^/]*)(/.*)$")

        /** The URL itself, and without its fragment: `@match` ignores the fragment. */
        fun candidates(url: String): List<String> {
            val hash = url.indexOf('#')
            return if (hash < 0) listOf(url) else listOf(url, url.substring(0, hash))
        }

        private fun literal(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (c in s) {
                if ("\\^$.|?*+()[]{}/-".indexOf(c) >= 0) sb.append('\\')
                sb.append(c)
            }
            return sb.toString()
        }

        /** Chrome-style `@match`: `scheme://host/path` with `*` wildcards, or `<all_urls>`. */
        fun fromMatch(raw: String): UrlPattern? {
            val p = raw.trim()
            if (p == "<all_urls>") return UrlPattern("^(?:https?|file|ftp)://.*$", true)
            val m = MATCH.matchEntire(p) ?: return null
            val scheme = if (m.groupValues[1] == "*") "https?" else m.groupValues[1]
            val host = m.groupValues[2]
            val hostRe = when {
                host.isEmpty() -> ""
                host == "*" -> "[^/]+"
                host.startsWith("*.") -> "(?:[^/]+\\.)?" + literal(host.substring(2)) + portSuffix(host)
                else -> literal(host) + portSuffix(host)
            }
            val pathRe = m.groupValues[3].split('*').joinToString(".*") { literal(it) }
            return UrlPattern("^$scheme://$hostRe$pathRe$", true)
        }

        private fun portSuffix(host: String) = if (host.contains(':')) "" else "(?::\\d+)?"

        /** `@include` / `@exclude`: a glob where `*` matches anything, or `/regex/flags`. */
        fun fromInclude(raw: String): UrlPattern? {
            val p = raw.trim()
            if (p.isEmpty()) return null
            if (p.length > 2 && p.startsWith("/")) {
                val end = p.lastIndexOf('/')
                if (end > 1) {
                    val flags = p.substring(end + 1)
                    if (flags.all { it in "gimsuy" }) return UrlPattern(p.substring(1, end), 'i' in flags)
                }
            }
            return UrlPattern("^" + p.split('*').joinToString(".*") { literal(it) } + "$", true)
        }
    }
}
