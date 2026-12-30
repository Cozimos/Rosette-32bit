package com.orbit.browser.browser

import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.orbit.browser.adblock.AdblockEngine
import com.orbit.browser.adblock.AdblockService
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Sayfadaki betikle motor arasındaki tek köprü.
 *
 * İçerik betiği DOM'da gerçekten bulunan class/id değerlerini gönderir,
 * karşılığında yalnızca onlarla eşleşen genel kozmetik seçicilerin CSS'ini
 * alır. Bu yüzey bilinçli olarak tek yönlü ve salt hesaplama: sayfaya
 * tarayıcıya ait hiçbir yetenek açılmaz.
 *
 * Köprü **eşzamansızdır**. `@JavascriptInterface` metodu sayfanın betik iş
 * parçacığında çalışır; eskiden burada JSON ayrıştırma, kilit alma ve JNI
 * sorgusu yapılıp sonuç döndürülüyordu — yani sorgu bitene kadar sayfanın
 * betikleri ve dolayısıyla çizimi duruyordu. Bu, DOM değiştikçe saniyede
 * birkaç kez tekrarlandığı için kaydırma ve etkileşimde takılma olarak
 * hissediliyordu. Artık istek anında geri döner, iş arka planda yapılır ve
 * CSS sayfaya `window.__orbit.css()` ile itilir.
 */
class CosmeticBridge(
    private val adblock: AdblockService,
    private val isEnabled: () -> Boolean,
    /** False for an allowlisted site. */
    private val urlAllowed: (String) -> Boolean = { true },
    /** "Complete" mode: uBlock scriptlets (`##+js`) run. In basic mode they do not. */
    private val scriptlets: () -> Boolean = { true }
) {

    /**
     * CSS'in itileceği görünüm. WebView yok edildikten sonra sırada bekleyen
     * bir sorgunun onu canlı tutmaması için zayıf referans.
     */
    @Volatile
    private var target: WeakReference<WebView>? = null

    fun attach(web: WebView) {
        target = WeakReference(web)
    }

    fun detach() {
        target = null
    }

    /**
     * Called by the document-start script of every frame with its own address. Returns the
     * uBlock scriptlets for that address, so the page script can run them before any page
     * script does (a scriptlet that patches `JSON.parse` or `fetch` is useless after the page
     * has used them). Empty if there is none. Runs once per document.
     */
    @JavascriptInterface
    fun start(url: String): String {
        if (!isEnabled() || !scriptlets() || !urlAllowed(url)) return ""
        val result = cosmeticFor(url) ?: return ""
        return guardScriptlet(result.script)
    }

    /**
     * The hide-rules of [url] as plain CSS, for the document-start script to apply before the
     * first paint (applied there as a stylesheet, so no `eval` and no CSP problem). Empty if
     * there are none or they are too big for an old device to take in at once.
     */
    @JavascriptInterface
    fun css(url: String): String {
        if (!isEnabled() || !urlAllowed(url)) return ""
        val css = cosmeticFor(url)?.css.orEmpty()
        return if (css.length > MAX_EARLY_CSS) "" else css
    }

    private var cachedUrl: String? = null
    private var cachedAt = 0L
    private var cachedResult: AdblockEngine.CosmeticResult? = null

    /** `css` and `start` are asked one after the other for the same address: ask the engine once. */
    @Synchronized
    private fun cosmeticFor(url: String): AdblockEngine.CosmeticResult? {
        val now = System.currentTimeMillis()
        if (url == cachedUrl && now - cachedAt < 3000) return cachedResult
        val engine = adblock.engine
        val result = if (engine.isValid()) {
            try {
                engine.cosmetic(url)
            } catch (_: Throwable) {
                null
            }
        } else null
        cachedUrl = url
        cachedAt = now
        cachedResult = result
        return result
    }

    @JavascriptInterface
    fun requestGenericCss(classesJson: String, idsJson: String) {
        if (!isEnabled()) return
        adblock.query {
            val engine = adblock.engine
            if (!engine.isValid()) return@query
            val classes = parse(classesJson)
            val ids = parse(idsJson)
            if (classes.isEmpty() && ids.isEmpty()) return@query
            val css = engine.classIdCss(classes, ids, EMPTY)
            if (css.isEmpty()) return@query

            val js = "(function(){var o=window.__orbit;if(o)o.css(" +
                JSONObject.quote(css) + ");})();"
            adblock.postMain {
                target?.get()?.evaluateJavascript(js, null)
            }
        }
    }

    private fun parse(json: String): Array<String> = try {
        val arr = JSONArray(json)
        Array(arr.length()) { arr.optString(it) }
    } catch (_: Exception) {
        EMPTY
    }

    companion object {
        private val EMPTY = emptyArray<String>()

        /**
         * Scriptlet code as one function that runs once per window, whichever path gets it
         * there first (the document-start script or the page-started injection).
         */
        fun guardScriptlet(code: String): String =
            if (code.isEmpty()) "" else
                "(function(){if(window.__orbitSL)return;window.__orbitSL=1;try{$code\n}catch(e){}})();"

        /** Above this a rule set is left to the later injection (a big stylesheet at once hurts old devices). */
        private const val MAX_EARLY_CSS = 300_000
    }
}
