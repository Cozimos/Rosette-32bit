package com.orbit.browser.browser

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.orbit.browser.BuildConfig
import com.orbit.browser.adblock.AdblockEngine
import com.orbit.browser.adblock.AdblockService
import com.orbit.browser.adblock.UserCosmetic
import com.orbit.browser.adblock.RequestTypes
import com.orbit.browser.data.Prefs
import com.orbit.browser.media.MediaPlaybackTracker
import com.orbit.browser.script.UserScripts
import com.orbit.browser.util.UrlUtils
import org.json.JSONObject

/**
 * Engelleme kararlarının verildiği yer.
 *
 * [shouldInterceptRequest] arka plan iş parçacıklarından ve saniyede yüzlerce
 * kez çağrılır; bu yüzden burada tahsis ve kilit en aza indirildi.
 */
class OrbitWebViewClient(
    private val context: Context,
    private val tab: Tab,
    private val adblock: AdblockService,
    private val prefs: Prefs,
    private val callbacks: Callbacks
) : WebViewClient() {

    interface Callbacks {
        fun onPageUrlChanged(tab: Tab, url: String)
        fun onPageStarted(tab: Tab)
        fun onPageFinished(tab: Tab)
        fun onExternalIntent(uri: Uri): Boolean

        /**
         * WebView'in oluşturucu süreci öldü (çoğunlukla düşük bellekte
         * sistem öldürdü). [view] artık kullanılamaz; yalnızca hiyerarşiden
         * çıkarılıp yok edilmeli.
         */
        fun onRendererGone(tab: Tab, view: WebView)

        /** Ana belgenin sertifikası doğrulanamadı; sayfa açılmadı. */
        fun onMainFrameSslError(tab: Tab, url: String) {}

        /**
         * The tab was navigated to a `*.user.js` address. The page is not shown; the
         * host offers to install the script instead. Called on a background thread.
         */
        fun onUserScriptUrl(tab: Tab, url: String) {}

        /** The redirect guard stopped a navigation. Called on the UI thread. */
        fun onRedirectBlocked(tab: Tab, url: String) {}

        /** Long press on the page. Return true if a menu is shown (links and images). */
        fun onWebViewLongPress(tab: Tab, web: WebView): Boolean = false
    }

    /** Son kozmetik enjeksiyonun adresi ve hazırlanmış betiği (ana iş parçacığı). */
    private var cosmeticUrl: String? = null
    private var cosmeticJs: String? = null
    private var cosmeticGeneration = -1

    /**
     * Engellenen istek için iptal yanıtı.
     *
     * Görseller için 1x1 saydam GIF dönerek sayfa düzeninin kaymasını engeller.
     * Diğer istekler için bilerek `null` gövdeli yanıt döner: `null` akış isteği
     * düşürür ve sayfa `onerror` görür. (Via'daki mantığın aynısı.)
     */
    private fun blockedResponse(request: WebResourceRequest, url: String, type: String): WebResourceResponse {
        val isImage = type == "image" || isImageRequest(request, url)
        return if (isImage) BLOCKED_IMAGE else BLOCKED
    }

    private fun isImageRequest(request: WebResourceRequest, url: String): Boolean {
        // Küçük harfe çevrilmiş kopya çıkarılmaz; uzantı yerinde karşılaştırılır.
        val path = request.url.path.orEmpty()
        for (ext in IMAGE_EXTENSIONS) {
            if (path.endsWith(ext, ignoreCase = true)) return true
        }
        return request.requestHeaders["Accept"]?.contains("image/") == true
    }

    /** Sayaçları işleyip iptal yanıtını döndürür. */
    private fun blockedFor(request: WebResourceRequest, url: String, type: String): WebResourceResponse {
        blockedNow.set(true)
        if (BuildConfig.DEBUG) Log.d(TAG, "engellendi $url")
        return blockedResponse(request, url, type)
    }

    /** Set by the blocking code on the thread that is answering the request (requests run in parallel). */
    private val blockedNow = ThreadLocal<Boolean>()

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (!prefs.networkLog) return interceptInner(view, request)
        val url = request.url.toString()
        if (request.isForMainFrame) NetworkLog.clear(tab.id)
        blockedNow.set(false)
        val response = interceptInner(view, request)
        val type = if (request.isForMainFrame) "document" else RequestTypes.of(request, url)
        NetworkLog.add(
            tab.id,
            NetworkLog.Entry(System.currentTimeMillis(), request.method ?: "GET", url, NetworkLog.kind(type), blockedNow.get() == true)
        )
        return response
    }

    private fun interceptInner(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        // Файловая навигация (.apk и пр.): сайты без Content-Disposition
        // (auroraoss.com отдаёт APK как octet-stream) не запускают системный
        // DownloadListener, а WebView отражал бы пустую страницу. Перехват
        // ЛЮБОЙ main-frame навигации на такой URL (клики, target=_blank,
        // редиректы) — скачивание через DownloadManager, навигация потреблена.
        if (request.isForMainFrame && request.method == "GET" &&
            UserScripts.isInstallUrl(request.url)
        ) {
            callbacks.onUserScriptUrl(tab, request.url.toString())
            return WebResourceResponse(
                "text/plain", "utf-8", 200, "OK", null,
                java.io.ByteArrayInputStream(ByteArray(0))
            )
        }
        if (request.isForMainFrame && isFileUrl(request.url)) {
            DownloadHelper.enqueue(
                context, request.url.toString(), request.requestHeaders["User-Agent"], null, null, -1,
                request.requestHeaders["Referer"]
            )
            return WebResourceResponse(
                "application/octet-stream",
                "utf-8",
                200,
                "OK",
                null,
                java.io.ByteArrayInputStream(ByteArray(0))
            )
        }
        // `request.url` zaten çözümlenmiş bir `Uri`: metin ve ana bilgisayar
        // buradan bir kez okunur, aşağıdaki hiçbir adım adresi yeniden
        // ayrıştırmaz.
        val url = request.url.toString()
        val host = request.url.host
        // Турбо: популярные CDN-библиотеки отдаются из локального кэша
        // (эффективное значение с учётом пер-сайт профиля). Özellik
        // kapalıyken tek bir `volatile` okumayla geçilir.
        if (prefs.libCacheAnywhere) {
            LibCache.match(context, prefs, url, host)?.let { return it }
        }
        // Kozmetik CSS isteğini yakala: Via'daki gibi <link> üzerinden
        // gelen CSS isteğine doğrudan stil yanıtı dönülür.
        if (url.endsWith(COSMETIC_CSS_PATH) && request.url.path == COSMETIC_CSS_PATH) {
            val pageUrl = tab.pageUrl
            val css = if (prefs.adBlockEnabled && prefs.cosmeticFiltering && pageUrl.isNotEmpty()) {
                adblock.engine.cosmetic(pageUrl)?.css.orEmpty()
            } else ""
            return WebResourceResponse(
                "text/css",
                "utf-8",
                200,
                "OK",
                CSS_HEADERS,
                css.toByteArray().inputStream()
            )
        }

        // Denetimler ucuzdan pahalıya sıralı: alan okumaları önce, motor en son.

        // Ana çerçeve hiçbir zaman engellenmez: gezinmeyi tamamen kırar.
        if (request.isForMainFrame) return null
        if (tab.allowlisted) return null
        if (!prefs.adBlockEnabled) return null

        val pageUrl = tab.pageUrl
        if (pageUrl.isEmpty()) return null

        if (!UrlUtils.isHttp(url)) return null

        val type = RequestTypes.of(request, url)

        // Hızlı yol: kuralların dörtte üçü tek bir ana bilgisayar adından
        // ibaret ve bunlar sıralı bir dizide ikili aramayla yanıtlanıyor —
        // JNI sınırı geçilmiyor, adres ayrıştırılmıyor, motorun global
        // kilidi alınmıyor. Tablo motor hazır olmadan önce kurulduğu için
        // soğuk açılışta da engelleme çalışır.
        if (host != null && adblock.hosts.blocks(host)) {
            return blockedFor(request, url, type)
        }

        // Aynı sayfa aynı adresi çoğu kez birden fazla ister; tekrarlar
        // motora hiç gitmez.
        val cache = adblock.decisions
        val method = request.method ?: "GET"
        val verdict = cache.get(url, pageUrl, type, method) ?: adblock.engine
            .verdict(url, pageUrl, type, method)
            .also { cache.put(url, pageUrl, type, method, it) }

        if (verdict == AdblockEngine.VERDICT_ALLOW) return null
        // `$redirect` rules ask for a harmless stub (an empty script, a 1x1 image, ...)
        // instead of an error, so scripts waiting for it do not break the page.
        if (verdict == AdblockEngine.VERDICT_REDIRECT) {
            redirectedFor(url, pageUrl, type, method)?.let { return it }
        }
        return blockedFor(request, url, type)
    }

    /** The stub resource of a `$redirect` rule as a response; null if the engine gives none. */
    private fun redirectedFor(url: String, pageUrl: String, type: String, method: String): WebResourceResponse? {
        val detail = adblock.engine.detail(url, pageUrl, type, method) ?: return null
        val response = dataUrlResponse(detail.redirect) ?: return null
        blockedNow.set(true)
        if (BuildConfig.DEBUG) Log.d(TAG, "redirected $url")
        return response
    }

    /** The engine returns redirect resources as `data:` URLs; WebView needs them as a response. */
    private fun dataUrlResponse(dataUrl: String): WebResourceResponse? {
        if (!dataUrl.startsWith("data:", ignoreCase = true)) return null
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        val parts = dataUrl.substring(5, comma).split(';')
        val mime = parts.firstOrNull()?.takeIf { it.contains('/') } ?: "text/plain"
        val payload = dataUrl.substring(comma + 1)
        val bytes = try {
            if (parts.any { it.equals("base64", ignoreCase = true) }) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                java.net.URLDecoder.decode(payload.replace("+", "%2B"), "UTF-8")
                    .toByteArray(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            return null
        }
        val textual = mime.startsWith("text/") || mime.contains("javascript") ||
            mime.contains("json") || mime.contains("xml")
        return WebResourceResponse(
            mime, if (textual) "utf-8" else null, 200, "OK", REDIRECT_HEADERS,
            java.io.ByteArrayInputStream(bytes)
        )
    }

    /** `$removeparam` result for a link the user followed; null if nothing is removed. */
    private fun cleanedUrl(url: String): String? {
        val detail = adblock.engine.detail(url, url, "document") ?: return null
        val rewritten = detail.rewrittenUrl
        return rewritten.takeIf { it.isNotEmpty() && it != url && UrlUtils.isHttp(it) }
    }

    /**
     * Android 8+ WebView'in oluşturucusu ayrı süreçte çalışır (SM-G530FZ'de
     * de: `sandboxed_process`, ~110 MB). 1 GB'lık cihazda düşük bellek
     * katili onu sık sık öldürür. Bu metot ezilmeden `false` dönerse sistem
     * uygulamanın kendisini de sonlandırıyordu: sayfa öldüğünde tarayıcı
     * çöküyordu. Artık sekme yerinde kalır, WebView'i bırakılır.
     */
    @android.annotation.TargetApi(26)
    override fun onRenderProcessGone(
        view: WebView,
        detail: android.webkit.RenderProcessGoneDetail
    ): Boolean {
        Log.w(
            TAG,
            "oluşturucu öldü: çöktü=${detail.didCrash()}, " +
                "öncelik=${detail.rendererPriorityAtExit()}, ${tab.pageUrl}"
        )
        callbacks.onRendererGone(tab, view)
        return true
    }

    /**
     * Sertifika hatasında yükleme iptal edilir (varsayılan davranış). Eskiden
     * kullanıcıya hiçbir şey söylenmiyor, sayfa sessizce boş kalıyordu. Android
     * 7'den eski cihazların sertifika deposu Let's Encrypt (ISRG Root X1) gibi
     * yeni kökleri tanımadığı için bu, o cihazlarda sık görülüyor. Yalnızca
     * açılmaya çalışılan sayfanın kendisi için bildirilir; alt kaynaklar sessiz.
     */
    override fun onReceivedSslError(
        view: WebView,
        handler: android.webkit.SslErrorHandler,
        error: android.net.http.SslError
    ) {
        handler.cancel()
        val url = error.url.orEmpty()
        val expected = tab.pendingUrl ?: tab.pageUrl
        if (url.isNotEmpty() && (url == expected || UrlUtils.host(url) == UrlUtils.host(expected) &&
                UrlUtils.host(url).isNotEmpty() && tab.pageUrl.isEmpty())
        ) {
            callbacks.onMainFrameSslError(tab, url)
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        val scheme = uri.scheme?.lowercase()
        // http/https dışındaki şemalar (tel:, mailto:, intent:, market:) sisteme devredilir.
        if (scheme != null && scheme != "http" && scheme != "https" && scheme != "about") {
            return callbacks.onExternalIntent(uri)
        }
        // A link to a userscript offers installation instead of showing the source.
        if (request.isForMainFrame && UserScripts.isInstallUrl(uri)) {
            callbacks.onUserScriptUrl(tab, uri.toString())
            return true
        }
        if (request.isForMainFrame && prefs.popupBlock && !tab.allowlisted &&
            (scheme == "http" || scheme == "https") && redirectBlocked(request, uri)
        ) return true
        // Tracking parameters (utm_*, fbclid ...) are dropped from links the person follows.
        if (request.isForMainFrame && prefs.removeTrackers && request.method == "GET" &&
            (scheme == "http" || scheme == "https")
        ) {
            val clean = com.orbit.browser.util.UrlCleaner.clean(uri.toString())
            if (clean != uri.toString()) {
                view.loadUrl(HttpsOnly.navigationTarget(clean, prefs.httpsOnly) ?: clean)
                return true
            }
        }
        // HTTPS-only: upgrade top-level http:// GET navigations; no silent fallback to http.
        if (request.isForMainFrame && prefs.httpsOnly && scheme == "http" && request.method == "GET") {
            val up = HttpsOnly.navigationTarget(uri.toString(), true)
            if (up != null && up != uri.toString()) {
                view.loadUrl(up)
                return true
            }
        }
        // `$removeparam` rules strip tracking parameters from a link before it is opened.
        if (request.isForMainFrame && prefs.adBlockEnabled && scheme != "about") {
            val target = uri.toString()
            if (UrlUtils.isHttp(target) && !prefs.isAllowlisted(UrlUtils.host(target))) {
                cleanedUrl(target)?.let {
                    view.loadUrl(HttpsOnly.navigationTarget(it, prefs.httpsOnly) ?: it)
                    return true
                }
            }
        }
        return false
    }

    /** Redirect / click-hijack guard for main-frame navigations (Aurex PopupGuard). */
    private fun redirectBlocked(request: WebResourceRequest, uri: Uri): Boolean {
        val guard = PopupGuard.shared
        val target = uri.toString()
        val intentTab = tab.opener?.id ?: tab.id
        val gesture = request.hasGesture() || guard.hasRecentInteractiveTap(intentTab)
        val src = tab.pageUrl.takeIf { UrlUtils.isHttp(it) } ?: "https://local.invalid/"
        val listHit = guard.knownPopNetwork(target) ||
            (prefs.adBlockEnabled && adblock.engine.blocks(target, src, "document"))
        val v = guard.assess(
            PopupGuard.Kind.NAVIGATION, intentTab, target, UrlUtils.host(tab.pageUrl),
            gesture,
            request.isRedirect, listHit, false
        )
        if (!v.block) return false
        callbacks.onRedirectBlocked(tab, target)
        return true
    }

    private fun mediaExt(url: String): Boolean {
        var end = url.indexOf('?')
        if (end < 0) end = url.indexOf('#')
        if (end < 0) end = url.length
        return url.regionMatches(end - 5, ".m3u8", 0, 5, true) ||
            url.regionMatches(end - 5, ".webm", 0, 5, true) ||
            url.regionMatches(end - 4, ".mp4", 0, 4, true) ||
            url.regionMatches(end - 4, ".mpd", 0, 4, true)
    }

    override fun onLoadResource(view: WebView, url: String) {
        if (!prefs.mediaDetect || tab.pageUrl.isEmpty() || !mediaExt(url)) return
        val host = UrlUtils.host(url)
        if (host.isEmpty() || adblock.hosts.blocks(host)) return
        com.orbit.browser.media.MediaHub.add(
            tab, com.orbit.browser.media.PageMedia(url, tab.title, tab.pageUrl)
        )
    }

    private fun isFileUrl(uri: android.net.Uri): Boolean {
        val seg = uri.lastPathSegment ?: return false
        val dot = seg.lastIndexOf('.')
        if (dot < 0) return false
        return seg.substring(dot + 1).lowercase() in FILE_EXTENSIONS
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        // "about:blank" başlangıç ekranının taşıyıcısıdır, gerçek gezinme değil.
        if (url != BLANK) tab.isHome = false
        // Taban rengi belgeye göre: başlangıç ekranında tema zemini, gerçek
        // sayfada beyaz (karartma açık değilse). Bkz. `applyBaseBackground`.
        WebViewFactory.applyBaseBackground(view, prefs, blank = url == BLANK)
        tab.pageUrl = url
        tab.mediaItems.clear()
        PopupGuard.shared.visit(tab.id, UrlUtils.host(url))
        // Bekleyen adres yalnızca `pageUrl` boşken adres çubuğuna
        // düşer; gerçek gezinme başladığına göre artık gereksiz.
        tab.pendingUrl = null
        // Yeni belge: eski belgenin ses veren çerçeveleri artık yok.
        MediaPlaybackTracker.reset(view)
        // Çeviri belgeye özel; yeni sayfa çevrilmemiş açılır.
        PageTranslator.of(view)?.onNewDocument()
        tab.allowlisted = prefs.isAllowlisted(UrlUtils.host(url))
        callbacks.onPageUrlChanged(tab, url)
        callbacks.onPageStarted(tab)
        injectCosmetic(view, url)
        if (!WebViewFactory.Features.documentStartScript && UrlUtils.isHttp(url)) {
            val legacy = PageGuards.legacyScript(context, prefs)
            if (legacy.isNotEmpty()) view.evaluateJavascript(legacy, null)
        }
        UserScripts.get(context).inject(view, url, UserScripts.Phase.START)
    }

    override fun onPageFinished(view: WebView, url: String) {
        tab.pageUrl = url
        callbacks.onPageUrlChanged(tab, url)
        callbacks.onPageFinished(tab)
        // Belge başında enjeksiyon desteklenmiyorsa ikinci deneme burada olur.
        injectCosmetic(view, url)
        WebViewFactory.desktopFallback(view)
        UserScripts.get(context).inject(view, url, UserScripts.Phase.END)
        if (!WebViewFactory.Features.documentStartScript) view.evaluateJavascript(WebViewFactory.NO_DRAG_JS, null)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        // Tek sayfalık uygulamalarda adres yalnızca burada değişir.
        if (url != tab.pageUrl) {
            tab.pageUrl = url
            // The videos found on the page we left do not belong to this one.
            if (tab.mediaItems.isNotEmpty()) {
                tab.mediaItems.clear()
                com.orbit.browser.media.MediaHub.onChanged?.invoke(tab)
            }
            tab.allowlisted = prefs.isAllowlisted(UrlUtils.host(url))
            callbacks.onPageUrlChanged(tab, url)
            injectCosmetic(view, url)
        }
    }

    /**
     * Sayfaya özel gizleme CSS'i, prosedürel filtreler ve genel kozmetik
     * taramasının açılışı. Betiğin kendisi `WebViewFactory` tarafından
     * belge başında yüklenir.
     *
     * Aynı adres için üç kez çağrılabiliyor (belge başı, sayfa sonu, tek
     * sayfalık uygulamada adres değişimi). Motor sorgusu ve — asıl pahalı
     * kısım — yüz kilobaytı bulabilen CSS'in JSON'a kaçışlanması bu yüzden
     * adres başına bir kez yapılır, sonraki çağrılar hazır metni kullanır.
     * Betiğin kendisi zaten tekrar uygulamaya karşı korumalı.
     */
    /** Rules the user marked or wrote: hidden from the rule text, independent of the engine. */
    private fun injectUserCosmetic(view: WebView, url: String) {
        if (!prefs.adBlockEnabled || !UrlUtils.isHttp(url) || tab.allowlisted) return
        val css = UserCosmetic.css(prefs.customRules, UrlUtils.host(url).orEmpty())
        if (css.isEmpty()) return
        view.evaluateJavascript(
            "(function(){var s=document.getElementById('__orbit_user_css');if(!s){s=document.createElement('style');" +
                "s.id='__orbit_user_css';(document.head||document.documentElement).appendChild(s);}" +
                "s.textContent=" + JSONObject.quote(css) + ";})();",
            null
        )
    }

    private fun injectCosmetic(view: WebView, url: String) {
        injectUserCosmetic(view, url)
        if (!prefs.adBlockEnabled || !prefs.cosmeticFiltering) return
        if (!UrlUtils.isHttp(url) || tab.allowlisted) return

        // The cached script was built for one engine; a rebuilt engine (a rule was added)
        // must not be answered with the old script.
        val generation = adblock.generation
        if (generation != cosmeticGeneration) {
            cosmeticUrl = null
            cosmeticJs = null
            cosmeticGeneration = generation
        }
        val cached = if (url == cosmeticUrl) cosmeticJs else null
        val js = cached ?: buildCosmeticJs(url)?.also {
            cosmeticUrl = url
            cosmeticJs = it
        } ?: return

        view.evaluateJavascript(js, null)
    }

    private fun buildCosmeticJs(url: String): String? {
        val result = adblock.engine.cosmetic(url) ?: return null
        val generic = prefs.genericCosmetic && !result.genericHide
        val hasCss = result.css.isNotEmpty()
        val hasProcedural = result.proceduralJson.length > 2
        val hasScript = result.script.isNotEmpty() && prefs.scriptlets

        if (!hasCss && !hasProcedural && !generic && !hasScript) return null

        val uri = Uri.parse(url)
        val host = uri.host.orEmpty()
        val scheme = uri.scheme ?: "https"

        return buildString {
            // uBlock Origin scriptlets (`##+js(...)`): self-contained, runs even without the bridge.
            if (hasScript) append(CosmeticBridge.guardScriptlet(result.script))
            append("(function(){var o=window.__orbit;if(!o)return;")
            if (hasCss && host.isNotEmpty()) {
                // Via'nın numarası: 26 KB CSS dizgisini JS olarak V8'e yollamak yerine
                // bir <link> öğesi enjekte edip shouldInterceptRequest'in /orbit_inject_blocker.css
                // isteğini yakalamasını sağlıyoruz. Native Blink CSS parser çalışır.
                append("if(!document.getElementById('__orbit_css')){")
                append("var l=document.createElement('link');l.id='__orbit_css';l.rel='stylesheet';")
                append("l.href='").append(scheme).append("://").append(host).append("/orbit_inject_blocker.css';")
                append("(document.head||document.documentElement).appendChild(l);}")
            }
            if (hasProcedural) {
                append("o.procedural(").append(JSONObject.quote(result.proceduralJson)).append(");")
            }
            append("o.generic(").append(generic).append(");")
            append("})();")
        }
    }

    private companion object {
        const val BLANK = "about:blank"
        const val TAG = "OrbitBlock"
        const val COSMETIC_CSS_PATH = "/orbit_inject_blocker.css"

        private val IMAGE_EXTENSIONS =
            arrayOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico")

        private val REDIRECT_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store, no-cache"
        )

        private val CSS_HEADERS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-store, no-cache"
        )

        /** Engellenen görsel yanıtlarının ortak başlıkları; istek başına harita kurulmaz. */
        private val IMAGE_HEADERS = mapOf("Access-Control-Allow-Origin" to "*")

        private val FILE_EXTENSIONS = setOf(
            "apk", "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods",
            "exe", "msi", "iso", "img", "bin", "deb", "rpm", "jar", "dmg",
            "mp3", "mp4", "mkv", "flac", "ogg", "wav", "webm"
        )

        /** Bütün engellemelerde paylaşılan iptal yanıtı; gövdesi yok. */
        val BLOCKED = WebResourceResponse("text/plain", "utf-8", null)

        /** Görsel engellemeleri için paylaşılan 1x1 saydam GIF yanıtı. */
        private val GIF_1X1 = byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
            0x80.toByte(), 0x00, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0x00, 0x00, 0x00, 0x21.toByte(), 0xf9.toByte(), 0x04, 0x01, 0x00,
            0x00, 0x00, 0x00, 0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00,
            0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3b
        )

        /** Akış tüketildiği için yanıt nesnesi her seferinde yeni; başlıklar ve gövde paylaşılır. */
        val BLOCKED_IMAGE: WebResourceResponse
            get() = WebResourceResponse(
                "image/gif",
                "utf-8",
                200,
                "OK",
                IMAGE_HEADERS,
                GIF_1X1.inputStream()
            )
    }
}
