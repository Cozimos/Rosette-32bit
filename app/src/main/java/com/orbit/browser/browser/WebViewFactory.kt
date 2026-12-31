package com.orbit.browser.browser

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.orbit.browser.BuildConfig
import com.orbit.browser.R
import com.orbit.browser.data.Prefs
import com.orbit.browser.media.MediaPlaybackTracker

/**
 * WebView kurulumu — ayarların çoğu 1 GB RAM'li bir cihazda akıcı kalmak
 * için seçildi.
 */
object WebViewFactory {

    /**
     * `WebViewFeature.isFeatureSupported` her çağrıda sağlayıcının özellik
     * listesini tarar. Sonuç süreç ömrü boyunca değişmediği için bir kez
     * hesaplanır; WebView kurulumu ve her gezinme (medya gözcüsü) bu
     * yoldan geçer.
     */
    /** Cancels drag-and-drop of images, links and text in the page. */
    const val NO_DRAG_JS = "(function(){try{document.addEventListener('dragstart',function(e){e.preventDefault()},true);" +
        "var s=document.createElement('style');s.textContent='img,a{-webkit-user-drag:none!important}';" +
        "(document.head||document.documentElement).appendChild(s)}catch(e){}})();"

    object Features {
        val documentStartScript: Boolean by lazy {
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        }
        val webMessageListener: Boolean by lazy {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        }
        val algorithmicDarkening: Boolean by lazy {
            WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
        }
        val forceDark: Boolean by lazy {
            WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)
        }
        val safeBrowsing: Boolean by lazy {
            WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)
        }
    }

    /** Belge başı performans betiği ve onu üreten kaynak metin; değişmediyse yeniden eklenmez. */
    private class PerfScript(val source: String, val handler: ScriptHandler)

    /** Masaüstü görünümü için kullanılan güncel Chrome istemci kimliği. */
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/152.0.0.0 Safari/537.36"

    private var cosmeticScript: String? = null

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    fun create(context: Context, prefs: Prefs, bridge: CosmeticBridge, incognito: Boolean): OrbitWebView {
        val web = OrbitWebView(context)
        // Profil, WebView'e başka hiçbir şey yapılmadan önce bağlanmalı.
        val incognitoCookies = if (incognito) IncognitoProfiles.attach(web) else null
        val isolated = incognitoCookies != null
        web.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Keep WebView on the hardware rendering path; the manifest also enables
        // hardware acceleration for the application and activities.
        web.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
        web.isScrollbarFadingEnabled = true
        // Görünüm `about:blank` ile doğuyor; taban rengi de ona göre.
        applyBaseBackground(web, prefs, blank = true)
        // Yazılım katmanı zayıf GPU'larda kaydırmayı yavaşlatır; donanım açık kalır.
        web.overScrollMode = WebView.OVER_SCROLL_IF_CONTENT_SCROLLS

        val s = web.settings
        s.javaScriptEnabled = prefs.javaScriptEnabled
        s.domStorageEnabled = true
        s.loadsImagesAutomatically = !prefs.blockImages
        s.blockNetworkImage = prefs.blockImages
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        applyUserAgent(web, false)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportZoom(true)
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.mediaPlaybackRequiresUserGesture = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.setGeolocationEnabled(false)
        s.saveFormData = false
        s.cacheMode = if (incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT

        // Ayrı profil yoksa (eski WebView) gizli sekmenin localStorage'ı
        // normal sekmelerle ortak olurdu; en azından o kapatılır. Ayrı
        // profilde depolama oturumla birlikte silindiği için açık kalır ve
        // siteler bozulmaz.
        if (incognito && !isolated) {
            s.domStorageEnabled = false
        }

        applyTheme(web, prefs)
        applySafeBrowsing(s, prefs)
        applyCosmeticRuntime(context, web, prefs)
        applyPerfRuntime(context, web, prefs)

        web.addJavascriptInterface(bridge, "OrbitCosmetic")
        // Ad marker and userscript API; both ignore calls without their secret token.
        web.addJavascriptInterface(com.orbit.browser.tools.MarkerBridge(web), "OrbitMarker")
        val scripts = com.orbit.browser.script.UserScripts.get(context)
        web.addJavascriptInterface(scripts.bridgeFor(web), "OrbitGM")
        scripts.applyDocumentStart(web)
        // Long-pressing an image starts a system drag that can leave the touch screen stuck.
        // `View.startDragAndDrop` is final, so the page's `dragstart` is cancelled instead.
        if (Features.documentStartScript) {
            try {
                WebViewCompat.addDocumentStartJavaScript(web, NO_DRAG_JS, setOf("*"))
            } catch (_: Throwable) {
            }
        }
        // Sayfa içi çeviri köprüsü; kullanıcı çeviriyi başlatmadıkça hiçbir isteği kabul etmez.
        PageTranslator.attach(web)
        // Arka planda süreci canlı tutan bildirim yalnızca gerçekten ses
        // çalınırken çıksın diye sayfanın oynatma durumu izlenir.
        MediaPlaybackTracker.attach(web)
        PageGuards.apply(context, web, prefs)

        (incognitoCookies ?: CookieManager.getInstance()).apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, !prefs.blockThirdPartyCookies)
        }

        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        return web
    }

    /**
     * WebView'in taban rengi: sayfa kendi arka planını boyamadığı her yerde
     * (gövdede `background` tanımlı değilse, resim yüklenene kadar, sayfa
     * sonundaki boşlukta) görünen renk.
     *
     * Eskiden koyu temada koşulsuz lacivert veriliyordu; sayfayı karartan
     * bir şey olmadığı için siteler kendi **siyah metnini** o lacivertin
     * üzerine çiziyor ve yazı okunmaz oluyordu (LinkedIn, forumlar…).
     * Bu yüzden koyu taban yalnızca iki durumda kullanılır:
     *
     * - [blank]: başlangıç ekranının taşıyıcısı olan `about:blank` — burada
     *   sayfa içeriği yok, beyaz flaşı önlemek gerekir;
     * - "Web sayfalarını koyu yap" açıkken — o zaman metin de karartılır.
     *
     * Diğer her durumda taban, tarayıcıların ortak davranışı olan beyazdır.
     */
    fun applyBaseBackground(web: WebView, prefs: Prefs, blank: Boolean) {
        val context = web.context
        val night = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val color = when {
            blank -> androidx.core.content.ContextCompat.getColor(
                context,
                if (night) R.color.m3_surface_dark else R.color.m3_surface_light
            )
            prefs.forceDarkWeb -> androidx.core.content.ContextCompat.getColor(
                context, R.color.m3_surface_dark
            )
            else -> android.graphics.Color.WHITE
        }
        web.setBackgroundColor(color)
    }

    fun applyTheme(web: WebView, prefs: Prefs) {
        val forceDark = prefs.forceDarkWeb
        if (Features.algorithmicDarkening) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(web.settings, forceDark)
        } else if (Features.forceDark) {
            @Suppress("DEPRECATION")
            WebSettingsCompat.setForceDark(
                web.settings,
                if (forceDark) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
            )
        }
    }

    /**
     * Safe Browsing her gezinmeye bir denetim turu ekler; zayıf cihazlarda
     * bu, adres girildikten sonraki ilk baytın gecikmesinde hissedilir.
     * Varsayılan açık kalır, isteyen Ayarlar > Gizlilik'ten kapatabilir.
     */
    private fun applySafeBrowsing(s: WebSettings, prefs: Prefs) {
        if (Features.safeBrowsing) {
            WebSettingsCompat.setSafeBrowsingEnabled(s, prefs.safeBrowsing)
        }
    }

    /**
     * Kozmetik çalışma zamanını sayfa betiklerinden *önce* çalıştırır.
     *
     * Betik 16 KB ve `"*"` kalıbıyla kayıtlı olduğu için **her belgede, her
     * iframe dahil** ayrıştırılıp çalıştırılıyordu — kozmetik filtreleme
     * kapalıyken bile. Kapalıyken hiçbir işe yaramayan bu maliyet artık
     * ödenmiyor; ayar değişince [applyCosmeticRuntime] yeniden çağrılarak
     * betik canlı görünüme eklenir ya da kaldırılır.
     */
    fun applyCosmeticRuntime(context: Context, web: WebView, prefs: Prefs) {
        if (!Features.documentStartScript) return
        val wanted = prefs.adBlockEnabled && prefs.cosmeticFiltering
        val existing = web.getTag(R.id.orbit_cosmetic_script) as? ScriptHandler

        if (!wanted) {
            if (existing != null) {
                try {
                    existing.remove()
                } catch (t: Throwable) {
                    Log.w(TAG, "Belge başı betiği kaldırılamadı: ${t.message}")
                }
                web.setTag(R.id.orbit_cosmetic_script, null)
            }
            return
        }
        if (existing != null) return

        val script = (loadScript(context) ?: return) + "\n" + (loadStartScript(context) ?: "")
        try {
            val handler = WebViewCompat.addDocumentStartJavaScript(web, script, setOf("*"))
            web.setTag(R.id.orbit_cosmetic_script, handler)
        } catch (t: Throwable) {
            Log.w(TAG, "Belge başı betiği eklenemedi: ${t.message}")
        }
    }

    /**
     * Приоритет WebView-рендерера (API 29+): активное окно реже вытесняется
     * системой на слабых устройствах.
     */
    private fun applyRendererPriority(web: WebView, prefs: Prefs) {
        if (!prefs.optimizations) return
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Оптимизация производительности, применяемая к новым документам через
     * document-start-скрипт: базовый пакет (lazy-картинки + async-декод) и
     * турбо-пакет (content-visibility, отключение анимаций, GPU-облегчение).
     * Турбо-части пропускаются на хостах из исключений.
     */
    fun applyPerfRuntime(context: Context, web: WebView, prefs: Prefs) {
        applyRendererPriority(web, prefs)
        if (!Features.documentStartScript) return
        val wanted = prefs.optimizations || prefs.gpuEase ||
            (prefs.turboPack && (prefs.turboContentVis || prefs.turboNoAnim || prefs.turboLibCache)) ||
            prefs.siteOverrides.isNotEmpty()
        val existing = web.getTag(R.id.orbit_perf_script) as? PerfScript

        if (!wanted) {
            if (existing != null) {
                try {
                    existing.handler.remove()
                } catch (t: Throwable) {
                    Log.w(TAG, "Бетік оптимизации не удалось снять: ${t.message}")
                }
                web.setTag(R.id.orbit_perf_script, null)
            }
            return
        }

        // Ayarlardan her dönüşte (onResume) çağrılır. Betik metni aynı
        // kaldıysa oluşturucuya gidip betiği söküp yeniden kaydetmek boşa
        // IPC demek; yalnızca içerik değiştiğinde yenilenir.
        val script = buildPerfScript(prefs)
        if (existing != null && existing.source == script) return
        try {
            existing?.handler?.remove()
        } catch (_: Throwable) {
        }
        web.setTag(R.id.orbit_perf_script, null)

        if (script.isEmpty()) return
        try {
            val handler = WebViewCompat.addDocumentStartJavaScript(web, script, setOf("*"))
            web.setTag(R.id.orbit_perf_script, PerfScript(script, handler))
        } catch (t: Throwable) {
            Log.w(TAG, "Бетік оптимизации не удалось добавить: ${t.message}")
        }
        if (BuildConfig.DEBUG) {
            Log.i(
                TAG,
                "perf: глобально{base=${prefs.optimizations},cv=${prefs.turboPack && prefs.turboContentVis}," +
                    "anim=${prefs.turboPack && prefs.turboNoAnim},gpu=${prefs.gpuEase}," +
                    "lib=${prefs.turboPack && prefs.turboLibCache}} профили=${prefs.siteOverrides}"
            )
        }
    }

    private fun buildPerfScript(prefs: Prefs): String {
        val sb = StringBuilder()
        sb.append("(function(){")
        sb.append("var G={base:").append(prefs.optimizations)
            .append(",cv:").append(prefs.turboPack && prefs.turboContentVis)
            .append(",anim:").append(prefs.turboPack && prefs.turboNoAnim)
            .append(",gpu:").append(prefs.gpuEase)
            .append(",lib:").append(prefs.turboPack && prefs.turboLibCache).append("};")
        sb.append("var O=[")
        prefs.siteOverrides.forEach { (h, f) ->
            sb.append("{h:\"").append(h).append("\",f:{")
            sb.append(f.map { (k, b) -> "\"$k\":" + b }.joinToString(","))
            sb.append("}},")
        }
        sb.append("];")
        sb.append("var hn=location.hostname;var ov=null;")
        sb.append("for(var i=0;i<O.length;i++){if(O[i].h===hn){ov=O[i].f;break;}}")
        sb.append("function get(k){return ov&&(k in ov)?ov[k]:G[k];}")
        sb.append("if(get('base')){")
        sb.append(LAZY_SCRIPT)
        sb.append(VIEWPORT_SCRIPT)
        sb.append("}")
        sb.append("if(get('cv')){")
        sb.append(CONTENT_VIS_SCRIPT)
        sb.append("}")
        sb.append("if(get('anim')){")
        sb.append(NO_ANIM_SCRIPT)
        sb.append("}")
        sb.append("if(get('gpu')){")
        sb.append(GPU_SCRIPT)
        sb.append("}")
        sb.append("})();")
        return sb.toString()
    }

    private var startScript: String? = null

    /** The document-start part that applies hide-rules and scriptlets early (orbit_start.js). */
    private fun loadStartScript(context: Context): String? {
        startScript?.let { return it }
        return try {
            context.assets.open("orbit_start.js").bufferedReader().use { it.readText() }
                .also { startScript = it }
        } catch (t: Throwable) {
            Log.e(TAG, "orbit_start.js okunamadı", t)
            null
        }
    }

    fun loadScript(context: Context): String? {
        cosmeticScript?.let { return it }
        return try {
            context.assets.open(SCRIPT_ASSET).bufferedReader().use { it.readText() }
                .also { cosmeticScript = it }
        } catch (t: Throwable) {
            Log.e(TAG, "Kozmetik betik okunamadı", t)
            null
        }
    }

    /** Identifies as the Chrome of the same version as the installed WebView. */
    private fun applyUserAgent(web: WebView, desktop: Boolean) {
        val system = WebSettings.getDefaultUserAgent(web.context)
        val full = Regex("Chrome/([0-9.]+)").find(system)?.groupValues?.get(1)
        val major = full?.substringBefore('.')
        if (full == null || major == null) {
            web.settings.userAgentString = if (desktop) DESKTOP_UA else null
            return
        }
        val platform = if (desktop) "Windows NT 10.0; Win64; x64" else "Linux; Android 10; K"
        val mobile = if (desktop) "" else "Mobile "
        web.settings.userAgentString = "Mozilla/5.0 ($platform) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$major.0.0.0 ${mobile}Safari/537.36"

        // Client hints must tell the same story as the string.
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
        val brands = listOf("Chromium" to major, "Google Chrome" to major, "Not?A_Brand" to "24")
            .map { (name, version) ->
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(name)
                    .setMajorVersion(version)
                    .setFullVersion(if (version == major) full else "$version.0.0.0")
                    .build()
            }
        WebSettingsCompat.setUserAgentMetadata(
            web.settings,
            UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(full)
                .setPlatform(if (desktop) "Windows" else "Android")
                .setMobile(!desktop)
                .build()
        )
    }

    /** Yeniden yükleme yapmadan masaüstü/mobil kimliğini uygular. */
    fun applyDesktopMode(web: WebView, desktop: Boolean) {
        val s = web.settings
        applyUserAgent(web, desktop)
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        applyDesktopViewport(web, desktop)
    }

    private val desktopScripts = java.util.WeakHashMap<WebView, ScriptHandler>()
    private val desktopViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebView, Boolean>())

    /** A browser identity alone is not enough: pages also pin their width with a viewport tag. */
    private const val DESKTOP_VIEWPORT_JS = """
        (function () {
          if (window !== window.top || window.__orbitDesktop) return;
          window.__orbitDesktop = 1;
          function content() {
            return 'width=1280, initial-scale=' + ((window.screen.width || 360) / 1280).toFixed(3);
          }
          function fix() {
            var want = content(), all = document.querySelectorAll('meta[name=viewport]');
            if (!all.length) {
              if (!document.head) return;
              var m = document.createElement('meta');
              m.name = 'viewport';
              m.content = want;
              document.head.appendChild(m);
              return;
            }
            for (var i = 0; i < all.length; i++) {
              if (all[i].getAttribute('content') !== want) all[i].setAttribute('content', want);
            }
          }
          fix();
          new MutationObserver(fix).observe(document, { childList: true, subtree: true });
          // Tags rewritten in place later on.
          window.addEventListener('load', fix);
          setTimeout(fix, 2000);
        })();
    """

    private fun applyDesktopViewport(web: WebView, desktop: Boolean) {
        desktopScripts.remove(web)?.remove()
        if (!desktop) {
            desktopViews.remove(web)
            return
        }
        desktopViews.add(web)
        if (Features.documentStartScript) {
            desktopScripts[web] = WebViewCompat.addDocumentStartJavaScript(web, DESKTOP_VIEWPORT_JS, setOf("*"))
        }
    }

    /** Older WebViews have no document-start scripts: run it when the page has loaded. */
    fun desktopFallback(web: WebView) {
        if (!Features.documentStartScript && web in desktopViews) web.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
    }

    fun setDesktopMode(web: WebView, desktop: Boolean) {
        applyDesktopMode(web, desktop)
        // m.youtube.com stays the phone site whatever the browser says it is.
        val url = web.url.orEmpty()
        if (desktop && url.startsWith("https://m.youtube.com/")) {
            val full = url.replaceFirst("//m.", "//www.")
            web.loadUrl(android.net.Uri.parse(full).buildUpon().appendQueryParameter("app", "desktop").build().toString())
        } else {
            web.reload()
        }
    }

    /**
     * Sekme arka plana alınırken çağrılır; render belleğini serbest bırakır.
     *
     * Eskiden burada `about:blank` yükleniyordu. Bu, hemen ardından
     * yok edilecek bir görünümde tam bir gezinme başlatmak demek — sekme
     * değiştirmede boşa giden onlarca milisaniye. `destroy()` zaten sesi
     * durdurup oluşturucuyu kapatıyor.
     */
    /**
     * Oluşturucusu ölmüş görünümü bırakır. Belgeye göre böyle bir WebView'de
     * hiyerarşiden çıkarma ve `destroy` dışında hiçbir şey çağrılmamalı.
     */
    fun destroyDead(web: WebView) {
        PageTranslator.of(web)?.onNewDocument()
        MediaPlaybackTracker.detach(web)
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    fun destroy(web: WebView) {
        web.stopLoading()
        web.onPause()
        web.removeJavascriptInterface("OrbitCosmetic")
        web.removeJavascriptInterface("OrbitMarker")
        web.removeJavascriptInterface("OrbitGM")
        PageTranslator.detach(web)
        MediaPlaybackTracker.detach(web)
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    private const val SCRIPT_ASSET = "orbit_cosmetic.js"
    private const val TAG = "WebViewFactory"

    /** Базовый пакет: lazy-загрузка картинок + async-декод (и на новые узлы). */
    private const val LAZY_SCRIPT = """
        (function () {
          function scan(root) {
            var imgs = (root.getElementsByTagName ? root.getElementsByTagName('img') : []);
            for (var i = 0; i < imgs.length; i++) {
              var img = imgs[i];
              if (!img.getAttribute('loading')) { img.loading = 'lazy'; }
              img.decoding = 'async';
            }
          }
          scan(document);
          new MutationObserver(function (ms) {
            for (var m = 0; m < ms.length; m++) {
              for (var n = 0; n < ms[m].addedNodes.length; n++) {
                if (ms[m].addedNodes[n].nodeType === 1) { scan(ms[m].addedNodes[n]); }
              }
            }
          }).observe(document.documentElement, { childList: true, subtree: true });
        })();
    """

    /** Турбо: рендерить только видимую область (content-visibility). */
    private const val CONTENT_VIS_SCRIPT = """
        (function () {
          if (CSS.supports('content-visibility', 'auto')) {
            var s = document.createElement('style');
            s.textContent = 'main,article,section,[class*="feed"],[class*="timeline"]{content-visibility:auto;contain-intrinsic-size:auto 800px;}';
            document.documentElement.appendChild(s);
          }
        })();
    """

    /**
     * Базовый пакет: сторожевик viewport — если SPA удалил/не отдал
     * viewport-meta (сайт начинает рендериться в широком desktop-вьюпорте),
     * возвращаем его. Существующий meta не трогаем.
     */
    private const val VIEWPORT_SCRIPT = """
        (function () {
          var ensure = function () {
            if (document.querySelector('meta[name=viewport]')) return;
            var m = document.createElement('meta');
            m.setAttribute('name', 'viewport');
            m.setAttribute('content', 'width=device-width,initial-scale=1');
            document.head.appendChild(m);
          };
          ensure();
          if (document.head) {
            new MutationObserver(function () {
              if (!document.querySelector('meta[name=viewport]')) { ensure(); }
            }).observe(document.head, { childList: true, subtree: true });
          }
        })();
    """

    /** Турбо: отключить CSS-анимации и переходы. */
    private const val NO_ANIM_SCRIPT = """
        (function () {
          var s = document.createElement('style');
          s.textContent = '*,*::before,*::after{animation-duration:0.01ms!important;animation-iteration-count:1!important;transition-duration:0.01ms!important;}';
          document.documentElement.appendChild(s);
        })();
    """

    /** Турбо: GPU-облегчение — тени/blur/fixed-фоны выключены (дешевле скролл). */
    private const val GPU_SCRIPT = """
        (function () {
          if (window.__orbitGpu) return;
          window.__orbitGpu = 1;
          var s = document.createElement('style');
          s.textContent = '*,*::before,*::after{box-shadow:none!important;filter:none!important;}*::before,*::after{backdrop-filter:none!important;}*{background-attachment:scroll!important;}';
          document.documentElement.appendChild(s);

          // Nothing see-through: every tinted or frosted box becomes solid or fully clear.
          var queue = [], waiting = false;
          function tint(el) {
            var cs = getComputedStyle(el);
            var blur = cs.backdropFilter || cs.webkitBackdropFilter;
            var frosted = !!blur && blur !== 'none';
            var bg = (cs.backgroundColor.match(/[\d.]+/g) || [0, 0, 0, 0]).map(Number);
            var alpha = bg.length > 3 ? bg[3] : 1;
            if (frosted) {
              el.style.setProperty('backdrop-filter', 'none', 'important');
              el.style.setProperty('-webkit-backdrop-filter', 'none', 'important');
            } else if (alpha <= 0 || alpha >= 1) return;
            var solid = frosted || alpha >= 0.5;
            // A dimming sheet with nothing on it must not turn into a wall over the page or a video.
            if (solid && !el.firstElementChild && !(el.textContent || '').trim() &&
                el.offsetWidth * el.offsetHeight > window.innerWidth * window.innerHeight * 0.3) solid = false;
            if (solid && alpha < 0.5) {
              // Faint frost: its own tint would be garish or hide the text, so dark behind light text, light behind dark text.
              var t = (cs.color.match(/[\d.]+/g) || [0, 0, 0]).map(Number);
              bg = (t[0] * 3 + t[1] * 6 + t[2]) / 10 > 140 ? [20, 20, 20] : [250, 250, 250];
            }
            el.style.setProperty('background-color',
              solid ? 'rgb(' + bg[0] + ',' + bg[1] + ',' + bg[2] + ')' : 'transparent', 'important');
          }
          // Small batches, so an old phone keeps scrolling.
          function work() {
            for (var i = 0; i < 200 && queue.length; i++) tint(queue.pop());
            waiting = queue.length > 0;
            if (waiting) setTimeout(work, 100);
          }
          function add(node) {
            if (!node || node.nodeType !== 1 || queue.length > 4000) return;
            var all = node.getElementsByTagName('*');
            for (var i = Math.min(all.length, 3000) - 1; i >= 0; i--) queue.push(all[i]);
            queue.push(node);
            if (!waiting) { waiting = true; setTimeout(work, 300); }
          }
          function start() {
            add(document.body);
            new MutationObserver(function (list) {
              for (var i = 0; i < list.length; i++) {
                var m = list[i];
                if (m.type === 'attributes') {
                  if (queue.length < 4000) queue.push(m.target);
                  if (!waiting) { waiting = true; setTimeout(work, 300); }
                } else {
                  for (var j = 0; j < m.addedNodes.length; j++) add(m.addedNodes[j]);
                }
              }
            }).observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['class'] });
            window.addEventListener('load', function () { add(document.body); });
          }
          if (document.body) start(); else document.addEventListener('DOMContentLoaded', start);
        })();
    """
}
