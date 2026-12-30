package com.orbit.browser.script

import com.orbit.browser.net.DohController
import com.orbit.browser.downloads.DownloadCenter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.orbit.browser.browser.DownloadHelper
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * `OrbitGM`, the native end of the GM API. It exists in every page, so every call carries the
 * secret token that only the injected scripts know, and sensitive calls also need the
 * matching `@grant`.
 */
/** Keeps GmBridge free of the image saver's details: no cookies are sent (the tab may be private). */
private object ImageSaverHook {
    fun save(context: android.content.Context, web: WebView?, url: String) {
        com.orbit.browser.browser.ImageSaver.save(
            context, web, url, web?.url.orEmpty(), web?.settings?.userAgentString.orEmpty(), incognito = true
        )
    }
}

class GmBridge(private val manager: UserScripts, web: WebView) {

    private val target = WeakReference(web)
    private val running = ConcurrentHashMap<String, HttpURLConnection>()

    private fun script(token: String, id: String): UserScript? =
        if (manager.checkToken(token)) manager.store.get(id) else null

    private fun granted(token: String, id: String, api: String): UserScript? =
        script(token, id)?.takeIf { it.allows(api) }

    @JavascriptInterface
    fun report(token: String, id: String, message: String) {
        script(token, id) ?: return
        manager.report(id, message)
    }

    @JavascriptInterface
    fun getValue(token: String, id: String, name: String): String {
        script(token, id) ?: return ""
        return manager.store.getValue(id, name)
    }

    @JavascriptInterface
    fun setValue(token: String, id: String, name: String, json: String) {
        script(token, id) ?: return
        manager.store.setValue(id, name, json)
    }

    @JavascriptInterface
    fun deleteValue(token: String, id: String, name: String) {
        script(token, id) ?: return
        manager.store.deleteValue(id, name)
    }

    @JavascriptInterface
    fun listValues(token: String, id: String): String {
        script(token, id) ?: return "[]"
        return manager.store.listValues(id)
    }

    @JavascriptInterface
    fun resourceText(token: String, id: String, name: String): String? {
        val s = script(token, id) ?: return null
        val url = s.resources[name] ?: return null
        return manager.store.readDep(url)
    }

    @JavascriptInterface
    fun resourceUrl(token: String, id: String, name: String): String? {
        val s = script(token, id) ?: return null
        val url = s.resources[name] ?: return null
        val bytes = manager.store.readDepBytes(url) ?: return url
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        val mime = when (ext) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"
            "svg" -> "image/svg+xml"; "webp" -> "image/webp"; "css" -> "text/css"
            "js" -> "text/javascript"; "json" -> "application/json"; "html" -> "text/html"
            else -> "application/octet-stream"
        }
        return "data:$mime;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    @JavascriptInterface
    fun notify(token: String, id: String, text: String, title: String) {
        granted(token, id, "notification") ?: return
        val shown = if (title.isEmpty()) text else "$title: $text"
        manager.main.post { manager.host?.toast(shown.take(300)) }
    }

    @JavascriptInterface
    fun openTab(token: String, id: String, url: String, background: Boolean) {
        granted(token, id, "openInTab") ?: return
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        manager.main.post { manager.host?.openTab(url, background) }
    }

    @JavascriptInterface
    fun copy(token: String, id: String, text: String) {
        granted(token, id, "setClipboard") ?: return
        manager.main.post {
            val cm = manager.app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(null, text))
        }
    }

    @JavascriptInterface
    fun download(token: String, id: String, url: String, name: String) {
        granted(token, id, "download") ?: return
        manager.main.post {
            when {
                url.startsWith("data:", true) ->
                    DownloadCenter.enqueue(manager.app, url, null, null, dispositionFor(name), null)
                url.startsWith("http://", true) || url.startsWith("https://", true) ->
                    DownloadHelper.enqueue(manager.app, url, null, null, dispositionFor(name), -1)
            }
        }
    }

    /** GM_saveImage (Pia's API): the picture goes to the gallery, not to the Downloads list. */
    @JavascriptInterface
    fun saveImage(token: String, id: String, url: String) {
        granted(token, id, "saveImage") ?: return
        manager.main.post {
            val web = target.get()
            ImageSaverHook.save(manager.app, web, url)
        }
    }

    @JavascriptInterface
    fun downloadData(token: String, id: String, name: String, mime: String, base64: String) {
        granted(token, id, "download") ?: return
        if (base64.isEmpty()) return
        val url = "data:" + mime.ifBlank { "application/octet-stream" } + ";base64," + base64
        val safe = dispositionFor(name)
        manager.main.post { DownloadCenter.enqueue(manager.app, url, null, null, safe, mime.takeIf { it.isNotBlank() }) }
    }

    private fun dispositionFor(name: String): String? {
        val safe = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().take(150)
        return if (safe.isEmpty()) null else "attachment; filename=\"" + safe.replace("\"", "") + "\""
    }

    @JavascriptInterface
    fun xhrAbort(token: String, id: String, reqId: Int) {
        script(token, id) ?: return
        running.remove("$id:$reqId")?.let {
            it.disconnect()
            deliver(reqId, JSONObject().put("ev", "abort"))
        }
    }

    @JavascriptInterface
    fun xhr(token: String, id: String, reqId: Int, json: String) {
        val s = granted(token, id, "xmlhttpRequest")
        if (s == null) {
            deliver(reqId, JSONObject().put("ev", "error").put("statusText", "@grant GM_xmlhttpRequest missing"))
            return
        }
        manager.pool.execute { perform(s.id, reqId, json) }
    }

    private fun perform(id: String, reqId: Int, json: String) {
        val key = "$id:$reqId"
        val out = JSONObject()
        try {
            val d = JSONObject(json)
            val url = d.getString("url")
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) error("bad url")
            val anon = d.optBoolean("anon")
            val rt = d.optString("rt")
            val c = DohController.open(URL(url))
            running[key] = c
            c.requestMethod = d.optString("method", "GET").uppercase()
            c.connectTimeout = 20_000
            c.readTimeout = d.optInt("timeout", 0).takeIf { it > 0 } ?: 30_000
            c.instanceFollowRedirects = true
            var hasCookie = false
            d.optJSONObject("headers")?.let { h ->
                h.keys().forEach { k ->
                    if (k.equals("host", true) || k.equals("content-length", true)) return@forEach
                    if (k.equals("cookie", true)) hasCookie = true
                    c.setRequestProperty(k, h.optString(k))
                }
            }
            if (!anon && !hasCookie) {
                CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
            }
            val body = if (d.isNull("data")) null else d.optString("data")
            if (body != null && c.requestMethod != "GET" && c.requestMethod != "HEAD") {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val bytes = java.io.ByteArrayOutputStream()
            stream?.use { s ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    bytes.write(buf, 0, n)
                    if (bytes.size() > MAX_BODY) error("too large")
                }
            }
            val headers = StringBuilder()
            for ((k, v) in c.headerFields) {
                if (k == null) continue
                headers.append(k).append(": ").append(v.joinToString(", ")).append("\r\n")
                if (!anon && k.equals("set-cookie", true)) {
                    v.forEach { CookieManager.getInstance().setCookie(url, it) }
                }
            }
            val binary = rt == "arraybuffer" || rt == "blob"
            out.put("ev", "load").put("status", status).put("statusText", c.responseMessage ?: "")
                .put("headers", headers.toString()).put("finalUrl", c.url.toString()).put("b64", binary)
                .put(
                    "body",
                    if (binary) android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
                    else String(bytes.toByteArray(), charsetOf(c.contentType))
                )
        } catch (_: SocketTimeoutException) {
            out.put("ev", "timeout")
        } catch (e: Exception) {
            if (running.containsKey(key)) out.put("ev", "error").put("statusText", e.message ?: "") else return
        } finally {
            running.remove(key)?.disconnect()
        }
        deliver(reqId, out)
    }

    private fun charsetOf(contentType: String?): java.nio.charset.Charset = try {
        val cs = contentType?.substringAfter("charset=", "")?.substringBefore(';')?.trim('"', ' ')
        if (cs.isNullOrEmpty()) Charsets.UTF_8 else java.nio.charset.Charset.forName(cs)
    } catch (_: Exception) {
        Charsets.UTF_8
    }

    private fun deliver(reqId: Int, result: JSONObject) {
        val web = target.get() ?: return
        val js = "try{window.__orbitGM.done($reqId,${result})}catch(e){}"
        web.post {
            try {
                web.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        const val MAX_BODY = 32 * 1024 * 1024
    }
}
