package com.orbit.browser.script

import com.orbit.browser.net.DohController
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import com.orbit.browser.R
import com.orbit.browser.browser.WebViewFactory
import com.orbit.browser.data.Prefs
import com.orbit.browser.util.UrlUtils
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * Userscript engine: storage, matching, injection and the GM API.
 *
 * Scripts run in the page's own JavaScript world (WebView has no isolated worlds). With
 * WebView support for document-start scripts, `@run-at document-start` scripts are
 * registered per script and run in every frame before the page's scripts; everything else is
 * evaluated in the top frame when the page has loaded. Without that support, document-start
 * scripts run from `onPageStarted` on a best-effort basis.
 */
class UserScripts private constructor(context: Context) {

    enum class Phase { START, END }

    /** What the browser UI has to provide for GM_openInTab and GM_notification. */
    interface Host {
        fun openTab(url: String, background: Boolean)
        fun toast(text: String)
    }

    class Command(val scriptId: String, val scriptName: String, val name: String)

    /** Page commands (`GM_registerMenuCommand`) of the page the manager was opened from. */
    @Volatile
    private var pageWeb: java.lang.ref.WeakReference<WebView>? = null

    @Volatile
    var pageCommands: List<Command> = emptyList()
        private set

    fun setPageCommands(web: WebView?, commands: List<Command>) {
        pageWeb = web?.let { java.lang.ref.WeakReference(it) }
        pageCommands = commands
    }

    fun runPageCommand(c: Command) {
        pageWeb?.get()?.let { runCommand(it, c) }
    }

    private class Registered(val signature: String, val handlers: List<ScriptHandler>)

    internal val app: Context = context.applicationContext
    val store = ScriptStore(app)
    private val prefs = Prefs(app)
    private val token: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    internal val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "userscripts-net").apply { isDaemon = true } }
    internal val main = Handler(Looper.getMainLooper())

    @Volatile
    var host: Host? = null

    /** Per script: where it last ran, or the error it threw; shown in the manager. */
    private val status = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun report(id: String, message: String) {
        status[id] = message.take(300)
    }

    fun statusOf(id: String): String = status[id].orEmpty()

    private val template: String by lazy {
        app.assets.open("orbit_gm.js").bufferedReader().use { it.readText() }
    }

    internal fun checkToken(t: String) = t == token

    fun bridgeFor(web: WebView) = GmBridge(this, web)

    // ------------------------------------------------------------------ injection

    /** Runs the matching scripts of [phase] in the top frame of [view]. Main thread. */
    fun inject(view: WebView, url: String, phase: Phase) {
        if (!prefs.userScripts || !UrlUtils.isHttp(url)) return
        // Document-start scripts are also registered (see applyDocumentStart); running them
        // here as well covers WebViews where that did not work. The in-page URL test and the
        // once-per-window guard make a second run, or a run in the previous document, harmless.
        val scripts = store.list().filter {
            it.enabled && it.runsAtStart == (phase == Phase.START) && it.appliesTo(url)
        }
        for (s in scripts) {
            val js = build(s) ?: continue
            try {
                view.evaluateJavascript(guarded(s, js), null)
            } catch (t: Throwable) {
                Log.w(TAG, "inject failed: ${s.name}: ${t.message}")
            }
        }
    }

    /** (Re)registers the document-start scripts on [web]; cheap if nothing changed. */
    fun applyDocumentStart(web: WebView) {
        if (!WebViewFactory.Features.documentStartScript) return
        val wanted = if (prefs.userScripts) store.list().filter { it.enabled && it.runsAtStart } else emptyList()
        val signature = "${store.revision}:${wanted.size}"
        val existing = web.getTag(R.id.orbit_userscripts) as? Registered
        if (existing != null && existing.signature == signature) return
        existing?.handlers?.forEach {
            try {
                it.remove()
            } catch (_: Throwable) {
            }
        }
        web.setTag(R.id.orbit_userscripts, null)
        if (wanted.isEmpty()) return
        val handlers = ArrayList<ScriptHandler>()
        for (s in wanted) {
            val code = build(s) ?: continue
            try {
                handlers.add(WebViewCompat.addDocumentStartJavaScript(web, guarded(s, code), setOf("*")))
            } catch (t: Throwable) {
                Log.w(TAG, "register failed: ${s.name}: ${t.message}")
            }
        }
        web.setTag(R.id.orbit_userscripts, Registered(signature, handlers))
    }

    /** Wraps [code] with the URL test that a document-start script needs inside the page. */
    private fun guarded(s: UserScript, code: String): String {
        fun patterns(list: List<UrlPattern>): String {
            val a = JSONArray()
            list.forEach { a.put(JSONArray().put(it.source).put(it.ignoreCase)) }
            return a.toString()
        }
        return "(function(){var h=location.href;if(!/^https?:/.test(h))return;" +
            (if (s.noFrames) "if(window.top!==window)return;" else "") +
            "var hs=h.split('#')[0];function t(p){return p.some(function(x){try{var r=new RegExp(x[0],x[1]?'i':'');" +
            "return r.test(h)||r.test(hs)}catch(e){return false}})}" +
            "if(!t(${patterns(s.allowPatterns)})||t(${patterns(s.denyPatterns)}))return;\n" +
            code + "\n})();"
    }

    /** The complete JavaScript of one script: guard, GM API, @require files, source. */
    private fun build(s: UserScript): String? {
        val source = store.source(s.id) ?: return null
        val info = JSONObject().apply {
            put("name", s.name); put("namespace", s.namespace); put("version", s.version)
            put("description", s.description); put("matches", JSONArray(s.matches))
            put("includes", JSONArray(s.includes)); put("excludes", JSONArray(s.excludes + s.excludeMatches))
            put("runAt", s.runAt); put("grants", JSONArray(s.grants))
            put("resources", JSONObject(s.resources as Map<*, *>))
        }
        val api = template
            .replace("__ORBIT_TOKEN__", JSONObject.quote(token))
            .replace("__ORBIT_ID__", JSONObject.quote(s.id))
            .replace("__ORBIT_INFO__", info.toString())
        val sb = StringBuilder(source.length + api.length + 512)
        sb.append("(function(){try{var __id=").append(JSONObject.quote(s.id)).append(';')
        sb.append("var __u=window.__orbitUS;if(!__u){__u={};try{Object.defineProperty(window,'__orbitUS',{value:__u});}catch(e){}}")
        sb.append("if(__u[__id])return;__u[__id]=1;")
        sb.append("var __g=").append(api).append(";\n")
        // Direct call, not `.call`/`.apply`: the page cannot intercept the API this way.
        sb.append("(function(").append(API_NAMES.joinToString(",")).append(",unsafeWindow){\n")
        for (r in s.requires) store.readDep(r)?.let { sb.append(it).append("\n;\n") }
        sb.append(source).append("\n})(")
        sb.append(API_NAMES.joinToString(",") { "__g.$it" }).append(",window);")
        val tok = JSONObject.quote(token)
        sb.append("try{window.OrbitGM.report(").append(tok).append(",__id,'ran '+location.hostname)}catch(e){}")
        sb.append("}catch(e){console.error('[Orbit userscript]',e);")
        sb.append("try{window.OrbitGM.report(").append(tok).append(",").append(JSONObject.quote(s.id))
        sb.append(",'error: '+String(e&&e.stack||e))}catch(x){}}})();")
        return sb.toString()
    }

    // ------------------------------------------------------------- menu commands

    fun commands(web: WebView, onResult: (List<Command>) -> Unit) {
        val js = "(function(){try{var c=window.__orbitGM&&window.__orbitGM.cmds,o=[],i,n;" +
            "for(i in c){for(n in c[i]){o.push([i,n])}}return JSON.stringify(o)}catch(e){return '[]'}})()"
        web.evaluateJavascript(js) { raw ->
            val list = ArrayList<Command>()
            try {
                val text = JSONTokener(raw ?: "\"[]\"").nextValue() as? String ?: "[]"
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val pair = arr.getJSONArray(i)
                    val s = store.get(pair.getString(0)) ?: continue
                    list.add(Command(s.id, s.name, pair.getString(1)))
                }
            } catch (_: Exception) {
            }
            onResult(list)
        }
    }

    fun runCommand(web: WebView, c: Command) {
        web.evaluateJavascript(
            "try{window.__orbitGM.cmds[${JSONObject.quote(c.scriptId)}][${JSONObject.quote(c.name)}]()}catch(e){}",
            null
        )
    }

    // ------------------------------------------------------------ install / update

    /** Downloads the script text. Blocking; call from a worker thread. */
    fun fetchSource(url: String): String = String(fetch(url, MAX_SCRIPT), Charsets.UTF_8)

    /**
     * Downloads the `@require` and `@resource` files and stores the script.
     * @return null on success, otherwise the address that could not be downloaded.
     */
    fun install(script: UserScript, source: String): String? {
        for (u in script.requires + script.resources.values) {
            if (store.hasDep(u)) continue
            try {
                store.writeDep(u, fetch(u, MAX_DEP))
            } catch (_: Exception) {
                return u
            }
        }
        store.put(script, source)
        return null
    }

    /** Re-downloads [s]. Returns the new version, `""` if unchanged, null if it failed. */
    fun update(s: UserScript): String? {
        if (s.downloadUrl.isEmpty()) return null
        return try {
            val source = fetchSource(s.downloadUrl)
            val parsed = UserScript.parse(source, s.downloadUrl) ?: return null
            if (parsed.id != s.id) return null
            if (source == store.source(s.id)) return ""
            // Dependencies are re-fetched: drop nothing, `install` keeps cached ones.
            if (install(parsed.copy(enabled = s.enabled), source) != null) null else parsed.version
        } catch (_: Exception) {
            null
        }
    }

    internal fun fetch(url: String, max: Int): ByteArray {
        val c = DohController.open(URL(url))
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("Accept-Encoding", "gzip")
        c.setRequestProperty("User-Agent", "Orbit-Browser")
        try {
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
            val raw = c.inputStream
            val stream = if (c.contentEncoding?.contains("gzip", true) == true) GZIPInputStream(raw) else raw
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            stream.use {
                while (true) {
                    val n = it.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) error("too large")
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val TAG = "UserScripts"
        private const val MAX_SCRIPT = 4 * 1024 * 1024
        private const val MAX_DEP = 8 * 1024 * 1024

        private val API_NAMES = listOf(
            "GM_info", "GM_getValue", "GM_setValue", "GM_deleteValue", "GM_listValues",
            "GM_getValues", "GM_setValues", "GM_deleteValues", "GM_addStyle", "GM_addElement",
            "GM_xmlhttpRequest", "GM_download", "GM_saveImage", "GM_setClipboard", "GM_notification",
            "GM_openInTab", "GM_registerMenuCommand", "GM_unregisterMenuCommand",
            "GM_getResourceText", "GM_getResourceURL", "GM_log",
            "GM_addValueChangeListener", "GM_removeValueChangeListener", "GM"
        )

        @Volatile
        private var instance: UserScripts? = null

        fun get(context: Context): UserScripts =
            instance ?: synchronized(this) {
                instance ?: UserScripts(context).also { instance = it }
            }

        /** A navigation to a `*.user.js` file offers installation instead of showing the text. */
        fun isInstallUrl(uri: android.net.Uri): Boolean {
            val scheme = uri.scheme ?: return false
            if (scheme != "http" && scheme != "https") return false
            return uri.path?.endsWith(".user.js", ignoreCase = true) == true
        }
    }
}
