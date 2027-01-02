package com.orbit.browser.ui

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import kotlin.math.max
import com.orbit.browser.R
import com.orbit.browser.adblock.AdblockService
import com.orbit.browser.browser.OrbitChromeClient
import com.orbit.browser.browser.DownloadHelper
import com.orbit.browser.browser.ImageSaver
import com.orbit.browser.media.MediaHub
import com.orbit.browser.media.PageMedia
import com.orbit.browser.media.PlayerSettings
import com.orbit.browser.media.StreamJobs
import com.orbit.browser.media.StreamResolver
import com.orbit.browser.browser.FaviconStore
import com.orbit.browser.browser.IncognitoProfiles
import com.orbit.browser.browser.OrbitWebViewClient
import com.orbit.browser.browser.PageTranslator
import com.orbit.browser.browser.Tab
import com.orbit.browser.browser.TabManager
import com.orbit.browser.browser.WebViewFactory
import com.orbit.browser.data.BrowserDb
import com.orbit.browser.data.BrowsingData
import com.orbit.browser.data.Prefs
import com.orbit.browser.script.UserScripts
import com.orbit.browser.tools.AdMarker
import com.orbit.browser.databinding.ActivityMainBinding
import com.orbit.browser.databinding.ActivityMainTopBinding
import com.orbit.browser.media.MediaKeepAliveService
import com.orbit.browser.media.MediaPlaybackTracker
import com.orbit.browser.util.UrlUtils

class MainActivity : AppCompatActivity(),
    OrbitWebViewClient.Callbacks,
    OrbitChromeClient.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var adblock: AdblockService
    private lateinit var db: BrowserDb
    private lateinit var tabs: TabManager
    private lateinit var adMarker: AdMarker
    private var storageAsked = false
    private var notificationAsked = false

    /** A download finished: offer to install it if it is an APK. */
    private val downloadListener = object : com.orbit.browser.downloads.DownloadCenter.Listener {
        override fun onChanged() {}

        override fun onFinished(item: com.orbit.browser.downloads.DownloadItem) {
            if (isFinishing) return
            if (item.state != com.orbit.browser.downloads.DownloadItem.State.DONE) {
                Toast.makeText(this@MainActivity, getString(R.string.download_failed) + ": " + item.fileName, Toast.LENGTH_LONG).show()
                return
            }
            val uri = com.orbit.browser.downloads.DownloadCenter.shareUri(item)
            if (uri != null && com.orbit.browser.browser.ApkInstaller.isApk(item.mime, item.fileName)) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(item.fileName)
                    .setMessage(R.string.apk_install_ask)
                    .setPositiveButton(R.string.us_install) { _, _ ->
                        com.orbit.browser.browser.ApkInstaller.install(this@MainActivity, uri)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.download_done) + ": " + item.fileName, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val wallpaperPicker =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                Thread {
                    val ok = WallpaperStore.save(this, uri)
                    runOnUiThread {
                        toast(getString(if (ok) R.string.wallpaper_saved else R.string.wallpaper_failed))
                        if (ok) binding.homeView.applyWallpaper()
                    }
                }.start()
            }
        }

    /** Menu -> Home wallpaper: pick a picture for the home page, or take it away. */
    private fun chooseWallpaper() {
        val items = arrayListOf(getString(R.string.wallpaper_choose))
        if (WallpaperStore.exists(this)) items.add(getString(R.string.wallpaper_remove))
        AlertDialog.Builder(this)
            .setTitle(R.string.pref_wallpaper)
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    wallpaperPicker.launch("image/*")
                } else {
                    WallpaperStore.clear(this)
                    binding.homeView.applyWallpaper()
                }
            }
            .show()
    }

    /** Runs once the storage question has been answered (Save image on Android 6-9). */
    private var afterStorageAnswer: (() -> Unit)? = null
    private val storagePermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
            val run = afterStorageAnswer
            afterStorageAnswer = null
            run?.invoke()
        }
    private lateinit var suggestions: EntryAdapter

    /** Tablet sekme şeridi; telefonda ve alt çubuklu düzende null kalır. */
    private var tabStrip: TabStrip? = null

    /**
     * Sayfa yükleniyor mu. Eskiden ilerleme çubuğunun görünürlüğünden
     * okunuyordu; çubuk kaldırılınca durum burada tutuluyor (yenile/durdur
     * düğmesi ve "geri" ile yüklemeyi iptal etme bunu kullanır).
     */
    private var isLoading = false

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    /** Tam ekrana girilirken kaydedilen sayfa kaydırma konumu. */
    private var fullscreenScrollY = 0

    /** Bir kare içinde birden çok tazeleme isteği tek çağrıya iner. */
    private var chromePending = false

    /** Başlangıç ekranı görünürken kısayolların yeniden sorgulanmasını engeller. */
    private var homeShown = false
    private var homePanelRequested = false

    /** Adres çubuğunun en son hangi sekmeyi yansıttığı. Sekme değişince
     *  odak hâlâ EditText'te olsa bile URL çubuğu zorla güncellenir —
     *  aksi hâlde (Samsung TouchWiz gibi WebView'ın odağı kabul etmediği
     *  yerleşkelerde) yeni sekmede eski adres asılı kalır. */
    private var urlBarTabId: Long = -1L

    /** Adres çubuğu önerileri eşzamansız gelir; eskimiş sonuçlar atılır. */
    private var suggestToken = 0

    /** Öneri sorgusu tuş vuruşu başına değil, kısa bir duraksamadan sonra atılır. */
    private val suggestRunnable = Runnable { requestSuggestions() }

    /** Yenile/durdur düğmesinde en son hangi ikon çizildi; aynıysa dokunulmaz. */
    private var appliedReloadLoading: Boolean? = null

    /** Arama ipucunun hangi motor için üretildiği; motor değişmedikçe metin yeniden kurulmaz. */
    private var hintEngineUrl: String? = null
    private var hintText: String = ""

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        callback.onReceiveValue(
            if (result.resultCode == Activity.RESULT_OK) {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            } else null
        )
    }

    private val pickUrl = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringExtra(ListActivity.EXTRA_URL)?.let { load(it) }
        }
    }

    private var appliedNightMode = -1

    /** Bu çalıştırmada üst adres çubuklu (klasik/tablet) düzen mi kullanıldı? */
    private var urlBarOnTop: Boolean = false

    /** Setting görüntüsü hangi konumla açıldı — Ayarlar'dan değişirse `onResume`
     *  farkı yakalar ve activity yeniden yaratılır. */
    private var appliedUrlBarPosition: String = Prefs.URL_BAR_AUTO

    /** Uygulama şu an görünür mü — medya durumu değiştiğinde bekletici
     *  hizmetin başlatılıp başlatılmayacağı buna bakar. */
    private var foreground = false

    /**
     * Sayfa sesi arka plandayken başlar ya da biterse bekletici bildirim
     * ona göre açılıp kapanır: radyo susunca bildirim de gider.
     */
    private val mediaStateListener = MediaPlaybackTracker.Listener { playing ->
        if (foreground || isFinishing) return@Listener
        if (playing) {
            startMediaService()
        } else if (!MediaKeepAliveService.userPaused) {
            // Bildirimden duraklatıldıysa hizmet "Oynat" düğmesiyle kalır;
            // sayfa kendi kendine sustuysa bildirim de gider.
            MediaKeepAliveService.stop(this)
        }
    }

    /** Bildirim başlığı için sekmenin adı ve alan adı iletilir. */
    private fun startMediaService() {
        val tab = tabs.current
        MediaKeepAliveService.start(
            this,
            tab?.title?.takeIf { it.isNotBlank() },
            UrlUtils.host(tab?.displayUrl())
        )
    }

    /** Стартовый экран показывает «Loading filters…», пока движок не собран;
     * listener поднимает перерисовку, когда состояние меняется (READY → «Total…»). */
    private val engineListener: (AdblockService.State) -> Unit = { refreshChrome() }

    // ------------------------------------------------------------------ yaşam döngüsü

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appliedNightMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        // Ayarlardaki tercih + ekran kısa kenarına göre üst mü alt mı adres
        // çubuğu kullanılacağını seç. İki layout aynı view kimliklerini taşır,
        // bu yüzden `ActivityMainBinding.bind` her ikisiyle de çalışır.
        val earlyPrefs = Prefs(this)
        val sw = resources.configuration.smallestScreenWidthDp
        appliedUrlBarPosition = earlyPrefs.urlBarPosition
        urlBarOnTop = earlyPrefs.effectiveUrlBarPosition(sw) == Prefs.URL_BAR_TOP
        val layoutRes = if (urlBarOnTop) R.layout.activity_main_top else R.layout.activity_main
        val rootView = layoutInflater.inflate(layoutRes, null)
        binding = ActivityMainBinding.bind(rootView)
        setContentView(rootView)
        ScreenTimeout.follow(window.decorView)
        setupSystemBars()
        // Pencere arka planı çizimini kaldır: üstteki düzenler tüm ekranı
        // kapladığından 1 GB RAM/zayıf GPU'lu cihazlarda overdraw engellenir.
        window.setBackgroundDrawable(null)

        prefs = Prefs(this)
        adblock = AdblockService.get(this)
        adblock.addListener(engineListener)
        adMarker = AdMarker(this, prefs, adblock)
        com.orbit.browser.downloads.DownloadCenter.init(this)
        com.orbit.browser.downloads.DownloadCenter.addListener(downloadListener)
        UserScripts.get(this).host = userScriptHost
        db = BrowserDb.get(this)
        com.orbit.browser.browser.BlockedHub.listener = { t, url ->
            runOnUiThread {
                if (!isFinishing && ::tabs.isInitialized && t === tabs.current) showBlocked(url)
            }
        }
        ImageSaver.onSaved = { uri, mime ->
            val bar = com.google.android.material.snackbar.Snackbar.make(
                binding.root, R.string.image_saved_to_gallery, com.google.android.material.snackbar.Snackbar.LENGTH_LONG
            )
            if (uri != null) {
                bar.setAction(R.string.image_view) {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        )
                    }.onFailure { toast(getString(R.string.image_save_failed)) }
                }
            }
            bar.show()
        }
        ImageSaver.onFailed = { toast(getString(R.string.image_save_failed)) }
        MediaHub.onChanged = { t ->
            runOnUiThread {
                if (!isFinishing && ::tabs.isInitialized && t === tabs.current) updateMediaButton()
            }
        }

        tabs = TabManager(
            context = this,
            container = binding.webContainer,
            prefs = prefs,
            adblock = adblock,
            clientCallbacks = this,
            chromeHost = this,
            onDownload = ::startDownload
        )

        setupUrlBar()
        setupNavBar()
        setupTabStrip()
        setupHome()
        setupBackHandling()

        val initialUrl = startUrl(intent)
        if (initialUrl != null) {
            tabs.newTab(initialUrl)
        } else if (!tabs.restoreSession()) {
            tabs.newTab(prefs.homePage)
        }
        refreshChrome()
        warmUpWebView()
        MediaPlaybackTracker.setListener(mediaStateListener)
    }

    /**
     * WebView sağlayıcısını ilk kareden sonra, boştayken yükler.
     *
     * Başlangıç ekranında artık WebView kurulmuyor; bu, uygulamanın açılışını
     * hızlandırıyor ama sağlayıcının yüklenme maliyetini ilk gezinmeye
     * erteliyor olurdu. `CookieManager.getInstance()` görünüm ve oluşturucu
     * kurmadan yalnızca sağlayıcıyı ayağa kaldırır — pahalı olan kısım budur.
     */
    private fun warmUpWebView() {
        // Önceki çalıştırmalardan kalan gizli profiller, bu süreçte henüz
        // yüklenmemişken silinir (yüklendikten sonra silinemiyorlar).
        binding.root.postDelayed({
            if (!isFinishing) IncognitoProfiles.purgeStale()
        }, WARM_UP_DELAY_MS)
        binding.root.postDelayed({
            if (isFinishing || tabs.current?.isLive == true) return@postDelayed
            try {
                CookieManager.getInstance()
            } catch (_: Throwable) {
                // WebView yoksa ilk gezinmede zaten hata verilecek.
            }
        }, WARM_UP_DELAY_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startUrl(intent)?.let { url ->
            // Yeni sekmeye geçmeden önce adres çubuğunu temizle: bazı OEM
            // yerleşkelerinde (Samsung TouchWiz gibi) WebView yüklenirken
            // odak EditText'e otomatik atlıyor ve odaklıyken adres güncellemesi
            // yapılamıyor — sonucunda yeni sekmede eski URL görünüyordu.
            hideKeyboard()
            hideSuggestions()
            tabs.newTab(url)
            refreshChromeNow()
        }
    }

    /** Paylaşılan metin, açılan bağlantı veya arama sorgusu. */
    private fun startUrl(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_WEB_SEARCH -> intent.getStringExtra("query")
                ?.let { UrlUtils.normalizeOrSearch(it, prefs.searchEngine) }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?.let { UrlUtils.normalizeOrSearch(it, prefs.searchEngine) }
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    override fun onResume() {
        super.onResume()
        val currentNightMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        if (appliedNightMode != -1 && appliedNightMode != currentNightMode) {
            appliedNightMode = currentNightMode
            recreate()
            return
        }
        // Kullanıcı Ayarlar'da adres çubuğu konumunu değiştirmiş olabilir;
        // etkin konum (auto → mevcut ekran için hesaplanmış) değişmişse
        // yeni layout'u seçmek için activity'yi yeniden yarat.
        val nowEffective = prefs.effectiveUrlBarPosition(
            resources.configuration.smallestScreenWidthDp
        )
        val wasEffective = if (urlBarOnTop) Prefs.URL_BAR_TOP else Prefs.URL_BAR_BOTTOM
        if (nowEffective != wasEffective) {
            appliedUrlBarPosition = prefs.urlBarPosition
            recreate()
            return
        }
        setupSystemBars()
        // Tam ekran video sırasında uygulamadan çıkıp dönüldüyse sistem
        // çubukları geri gelmiş olabilir; yeniden gizle.
        if (customView != null) hideSystemBars()
        tabs.onResume()
        tabs.updateTheme()
        // Ayarlardan dönülmüş olabilir: kozmetik ve performans çalışma zamanı
        // canlı görünüme eklenir ya da kaldırılır.
        tabs.tabs.forEach { tab ->
            tab.webView?.let {
                WebViewFactory.applyCosmeticRuntime(this, it, prefs)
                WebViewFactory.applyPerfRuntime(this, it, prefs)
                com.orbit.browser.browser.PageGuards.apply(this, it, prefs)
                UserScripts.get(this).applyDocumentStart(it)
            }
        }
        if (tabs.current?.isHome == true) binding.homeView.refresh(db)
        refreshChromeNow()
    }

    override fun onPause() {
        super.onPause()
        tabs.onPause()
        tabs.saveSession()
    }

    override fun onStop() {
        super.onStop()
        // Uygulama tam olarak arka planda: süreç görev listesinde göründüğünde
        // sistem her an öldürebilir. Ses (radyo/video) çalıyor olabileceği için
        // hafif bir foreground bildirim ile süreç canlı tutulur. Kullanıcı
        // bildirimdeki "Durdur" düğmesiyle her an sonlandırabilir.
        // onPause değil onStop kullanılıyor: kısa süreli odak kayıpları
        // (alert dialog, izin sorusu) ile bildirim havalanmasın.
        //
        // Bildirim koşulsuz gösterilmiyor: hiç ses çalmayan bir sayfadan
        // çıkıldığında "Orbit ses çalıyor" demek yanlıştı. Süreci ancak
        // sayfa duyulabilir bir medya çaldığını bildirdiğinde canlı tutuyoruz.
        foreground = false
        if (!isFinishing && MediaPlaybackTracker.isAudioPlaying(this)) {
            startMediaService()
        } else if (!isFinishing && !isChangingConfigurations) {
            // Ses yoksa arka plandaki sayfanın çalışmasına gerek yok.
            tabs.pauseForBackground()
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        // Uygulama ön plana dönünce keepalive gereksiz — bildirim susar.
        MediaKeepAliveService.stop(this)
        if (::tabs.isInitialized) tabs.resumeFromBackground()
    }

    override fun onDestroy() {
        MediaHub.onChanged = null
        ImageSaver.onSaved = null
        ImageSaver.onFailed = null
        com.orbit.browser.browser.BlockedHub.listener = null
        if (::adMarker.isInitialized) adMarker.destroy()
        com.orbit.browser.downloads.DownloadCenter.removeListener(downloadListener)
        UserScripts.get(this).host = null
        MediaPlaybackTracker.clearListener(mediaStateListener)
        adblock.removeListener(engineListener)
        if (prefs.clearOnExit && isFinishing) BrowsingData.clear(this)
        tabs.closeAll()
        super.onDestroy()
    }

    private fun setupSystemBars() {
        val isNight = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isNight
        controller.isAppearanceLightNavigationBars = !isNight

        // The page area sits below the status bar / camera cutout; the bottom
        // omnibox bar sits above the navigation bar and the keyboard.
        // Tam ekran (video) sırasında sistem çubuklarının gizlenmesi insetleri
        // sıfırlar; o an layout'u değiştirirsek WebView yeniden düzenlenir ve
        // sayfa en üste atlar — bu yüzden tam ekranda padding dondurulur.
        val bottomSidePadding = resources.getDimensionPixelSize(R.dimen.bottom_bar_side_padding)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            if (customView == null) {
                val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                val top = max(systemBars.top, cutout.top)
                val bottom = max(systemBars.bottom, max(cutout.bottom, ime.bottom))
                if (urlBarOnTop) {
                    // Üst çubuklu düzen (klasik): adres çubuğu durum çubuğunun
                    // altına oturur; alt navigasyon/klavye boşluğu tüm kökten
                    // uygulanır ki webContainer klavye açılınca daralsın.
                    binding.browserRoot.setPadding(
                        systemBars.left,
                        top,
                        systemBars.right,
                        bottom
                    )
                    binding.bottomContainer.updatePadding(left = 0, right = 0, bottom = 0)
                } else {
                    // Alt çubuklu düzen (varsayılan telefon): sayfa alanı durum
                    // çubuğunun altında başlar; alt çubuk navigasyon çubuğu,
                    // klavye ve kesim boşluğunu üstlenir.
                    binding.browserRoot.setPadding(0, top, 0, 0)
                    binding.bottomContainer.updatePadding(
                        left = systemBars.left + bottomSidePadding,
                        right = systemBars.right + bottomSidePadding,
                        bottom = bottom
                    )
                }
            }
            insets
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Sistem bellek istediğinde arka plan sekmeleri hemen uyutulur;
        // kritik baskıda uyuyanların geçmiş paketleri de atılır.
        val critical = level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL
        if (level >= TRIM_MEMORY_RUNNING_LOW) tabs.trimMemory(critical)
        // Favicon önbelleği (1–4 MB) diskten yeniden doldurulabilir.
        if (level >= TRIM_MEMORY_RUNNING_LOW) FaviconStore.trimMemory()
        // Süreç öldürülmenin eşiğindeyse istek kararı önbelleği de bırakılır;
        // içerik sonraki sayfada zaten yeniden dolar.
        if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            adblock.decisions.clear()
        }
        if (level >= TRIM_MEMORY_RUNNING_LOW) adblock.releaseFreeMemory()
    }

    // ---------------------------------------------------------------------- arayüz

    private var isProgrammaticTextChange = false

    private fun setupUrlBar() {
        suggestions = EntryAdapter { entry ->
            load(entry.url)
            hideKeyboard()
            hideSuggestions()
        }
        // RecyclerView ignores maxHeight, so the limit is set here: the list never pushes into the bar.
        val cap = (280 * resources.displayMetrics.density).toInt()
        val keep = resources.getDimensionPixelSize(R.dimen.bottom_bar_height)
        binding.suggestions.layoutManager = object : LinearLayoutManager(this) {
            override fun setMeasuredDimension(childrenBounds: android.graphics.Rect, wSpec: Int, hSpec: Int) {
                var limit = cap
                if (View.MeasureSpec.getMode(hSpec) != View.MeasureSpec.UNSPECIFIED) {
                    limit = minOf(cap, maxOf(0, View.MeasureSpec.getSize(hSpec) - keep))
                }
                super.setMeasuredDimension(
                    childrenBounds, wSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
                )
            }
        }.apply {
            // Best match next to the bar, the rest upward.
            reverseLayout = !urlBarOnTop
        }
        binding.suggestions.adapter = suggestions

        binding.urlBar.setOnEditorActionListener { v, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            ) {
                load(UrlUtils.normalizeOrSearch(v.text.toString(), prefs.searchEngine))
                hideKeyboard()
                hideSuggestions()
                true
            } else false
        }

        binding.urlBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                isProgrammaticTextChange = true
                val focusedTab = tabs.current
                // Başlangıç ekranında eski sekmenin URL'si asla doldurulmaz;
                // odak yarışı kapanan sekmeyi okusa bile metin boş kalır.
                // Henüz onPageStarted ateşlemedi ama yeni sekme yönlendirme
                // için açıldıysa `displayUrl()` bekleyen adresi verir —
                // odak alındığında eski sekmenin URL'si düşmesin.
                binding.urlBar.setText(
                    if (focusedTab != null && !focusedTab.isHome) focusedTab.displayUrl() else ""
                )
                binding.urlBar.selectAll()
                isProgrammaticTextChange = false
            } else {
                hideSuggestions()
                refreshChrome()
            }
        }

        binding.urlBar.doAfterTextChanged { text ->
            if (!binding.urlBar.hasFocus() || isProgrammaticTextChange) return@doAfterTextChanged
            val query = text?.toString().orEmpty()
            val currentUrl = tabs.current?.pageUrl.orEmpty()
            binding.urlBar.removeCallbacks(suggestRunnable)
            if (query.length < 2 || query == currentUrl) {
                hideSuggestions()
            } else {
                // Her tuş vuruşunda veritabanı + ağ sorgusu yerine kısa bir
                // duraksama beklenir; hızlı yazarken ara sorgular hiç doğmaz.
                ++suggestToken
                binding.urlBar.postDelayed(suggestRunnable, SUGGEST_DEBOUNCE_MS)
            }
        }

        binding.reloadButton.setOnClickListener {
            val web = tabs.current?.webView
            if (web == null) {
                // Oluşturucusu ölmüş ve otomatik yeniden yüklenmemiş sekme.
                tabs.current?.let { tabs.select(it) }
                refreshChromeNow()
                return@setOnClickListener
            }
            // Yüklenirken düğme durdur işlevi görür; asılı kalan yüklemeler
            // böylece iptal edilebilir.
            if (isLoading) {
                web.stopLoading()
                isLoading = false
                refreshChromeNow()
            } else {
                com.orbit.browser.net.RequestPolicy.userRefresh()
                web.reload()
            }
        }
    }

    private fun requestSuggestions() {
        if (!binding.urlBar.hasFocus() || isFinishing) return
        val query = binding.urlBar.text?.toString().orEmpty()
        if (query.length < 2) return
        val token = ++suggestToken
        val showOnline = prefs.searchSuggestions
        val engineUrl = prefs.searchEngine
        db.suggestWithOnlineAsync(query, showOnline, engineUrl) { items ->
            if (token != suggestToken || !binding.urlBar.hasFocus()) return@suggestWithOnlineAsync
            suggestions.submit(items)
            binding.suggestions.scrollToPosition(0)
            binding.suggestions.visibility =
                if (items.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun setupNavBar() {
        // The page itself is just the wallpaper; the Home button brings the shortcuts up (and away again).
        binding.navHome.setOnClickListener {
            if (tabs.current?.isHome == true) {
                binding.homeView.togglePanel()
            } else {
                homePanelRequested = true
                load(Prefs.HOME_URL)
            }
        }
        binding.navTabs.setOnClickListener { showTabs() }
        binding.navMenu.setOnClickListener { showMenu() }
    }

    /**
     * Tablette (kısa kenar >= 600dp, adres çubuğu üstte) Samsung Internet
     * gibi adres çubuğunun üstünde sekme şeridi gösterilir. Sekmeler
     * düğmesi yerinde kalır: çok sekmede tam liste ve gizli sekme oradan.
     */
    private fun setupTabStrip() {
        if (!urlBarOnTop ||
            resources.configuration.smallestScreenWidthDp < Prefs.TABLET_SW_THRESHOLD_DP
        ) return
        val top = ActivityMainTopBinding.bind(binding.root)
        top.tabStrip.visibility = View.VISIBLE
        // Gölge çubuk yerine şerit + çubuk bloğunun altına düşer; yoksa
        // çubuğun üst gölgesi seçili sekmeyle çubuk arasına çizgi çeker.
        val density = resources.displayMetrics.density
        binding.bottomBar.elevation = 0f
        binding.bottomContainer.outlineProvider = android.view.ViewOutlineProvider.BOUNDS
        binding.bottomContainer.elevation = 4 * density

        tabStrip = TabStrip(
            strip = top.tabStrip,
            list = top.tabStripList,
            newButton = top.tabStripNew,
            onSelect = { tab ->
                hideKeyboard()
                hideSuggestions()
                tabs.select(tab)
                refreshChromeNow()
            },
            onClose = { tab ->
                tabs.close(tab)
                refreshChromeNow()
            }
        )
        top.tabStripNew.setOnClickListener { openNewTab(incognito = false) }
        top.tabStripNew.setOnLongClickListener {
            openNewTab(incognito = true)
            toast(getString(R.string.incognito_tab))
            true
        }
    }

    private fun openNewTab(incognito: Boolean) {
        hideKeyboard()
        hideSuggestions()
        tabs.newTab(Prefs.HOME_URL, incognito)
        refreshChromeNow()
    }

    private fun setupHome() {
        binding.homeView.onShortcutClick = { url -> load(url) }
        binding.homeView.onShortcutLongClick = { entry, pinned -> showShortcutOptions(entry, pinned) }
        binding.homeView.onAddShortcut = { showShortcutEditor(null) }
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    adMarker.isActive -> adMarker.close()
                    customView != null -> onHideCustomView()
                    binding.suggestions.visibility == View.VISIBLE -> {
                        hideSuggestions()
                        binding.urlBar.clearFocus()
                    }
                    // Asılı kalan bir yükleme varsa "geri" önce yüklemeyi
                    // durdurur; ikinci "geri" gezinir.
                    isLoading -> {
                        tabs.current?.webView?.stopLoading()
                        isLoading = false
                        refreshChromeNow()
                    }
                    tabs.current?.webView?.canGoBack() == true -> goBack()
                    tabs.size > 1 -> {
                        tabs.current?.let { tabs.close(it) }
                        refreshChromeNow()
                    }
                    else -> finish()
                }
            }
        })
    }

    private fun goBack() {
        val web = tabs.current?.webView ?: return
        if (web.canGoBack()) web.goBack() else load(Prefs.HOME_URL)
    }

    private fun hideSuggestions() {
        suggestToken++
        binding.urlBar.removeCallbacks(suggestRunnable)
        if (binding.suggestions.visibility != View.GONE) {
            binding.suggestions.visibility = View.GONE
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.urlBar.windowToken, 0)
        releaseUrlBarFocus()
    }

    /**
     * Adres çubuğundaki odağı bırakır. Yalnız `clearFocus()` yetmiyor: çubuk
     * penceredeki tek odaklanabilir görünüm olabildiği için sistem odağı anında
     * ona geri veriyor ve imleç yanıp sönmeye devam ediyordu. Odak, sayfa
     * alanına (odaklanabilir yapılmış `webContainer`) taşınıyor.
     */
    private fun releaseUrlBarFocus() {
        if (!binding.urlBar.hasFocus()) return
        binding.urlBar.clearFocus()
        binding.webContainer.requestFocus()
    }

    fun load(url: String) {
        if (url.isBlank()) return
        hideSuggestions()
        hideKeyboard()
        tabs.loadInCurrent(url)
        refreshChromeNow()
    }

    /**
     * Arayüz tazelemesini bir kareye toplar.
     */
    private fun refreshChrome() {
        if (chromePending) return
        chromePending = true
        binding.root.post {
            chromePending = false
            if (!isFinishing) refreshChromeNow()
        }
    }

    /** Adres satırı, gezinme düğmeleri ve başlangıç ekranını eşitler. */
    private fun refreshChromeNow() {
        val tab = tabs.current
        val home = tab?.isHome == true
        updateSearchHint()
        updateMediaButton()

        // Sekme değişti mi? URL çubuğunun içeriği o an odaklı olsa bile
        // yeni sekmenin adresine zorla senkronlanır.
        val tabId = tab?.id ?: -1L
        val tabChanged = tabId != urlBarTabId
        urlBarTabId = tabId

        // Sekme değiştiyse adres çubuğu düzenleme kipinde kalmaz: imleç ve
        // klavye kapanır, metin yeni sekmenin adresine döner.
        if (tabChanged) {
            hideSuggestions()
            releaseUrlBarFocus()
        }

        if (home) {
            if (binding.homeView.visibility != View.VISIBLE) {
                binding.homeView.visibility = View.VISIBLE
                // Sekme kapanınca odak urlBar'a kaçmasın; adres çubuğu boş
                // ve odaksız kalır.
                binding.homeView.requestFocus()
            }
            if (!homeShown) {
                homeShown = true
                binding.homeView.setPanelVisible(homePanelRequested)
                homePanelRequested = false
                binding.homeView.refresh(db)
            }
            val shouldClear = !binding.urlBar.hasFocus() || tabChanged
            if (shouldClear && binding.urlBar.text.isNotEmpty()) {
                isProgrammaticTextChange = true
                binding.urlBar.setText("")
                isProgrammaticTextChange = false
            }
        } else {
            homeShown = false
            if (binding.homeView.visibility != View.GONE) {
                binding.homeView.visibility = View.GONE
            }
            if (!binding.urlBar.hasFocus() || tabChanged) {
                val displayUrl = UrlUtils.forDisplay(tab?.displayUrl())
                if (binding.urlBar.text.toString() != displayUrl) {
                    isProgrammaticTextChange = true
                    binding.urlBar.setText(displayUrl)
                    isProgrammaticTextChange = false
                }
            }
        }

        val countStr = tabs.size.toString()
        if (binding.tabCount.text != countStr) {
            binding.tabCount.text = countStr
        }

        tabStrip?.update(tabs.tabs, tab)

        val reloadVis = if (home) View.GONE else View.VISIBLE
        if (binding.reloadButton.visibility != reloadVis) {
            binding.reloadButton.visibility = reloadVis
        }
        updateReloadIcon()
    }

    /** Yükleme sırasında düğme "durdur" (X), boştayken "yenile" ikonu gösterir. */
    private fun updateReloadIcon() {
        val loading = isLoading
        // `setImageResource` her çağrıda çizilebiliri yeniden çözer ve
        // görünümü geçersiz kılar; ilerleme geri çağrısı sayfa başına
        // onlarca kez geldiği için yalnızca durum değişince uygulanır.
        if (appliedReloadLoading == loading) return
        appliedReloadLoading = loading
        binding.reloadButton.setImageResource(
            if (loading) R.drawable.ic_close else R.drawable.ic_refresh
        )
    }

    private fun updateSearchHint() {
        val engineUrl = prefs.searchEngine
        if (engineUrl != hintEngineUrl) {
            hintEngineUrl = engineUrl
            hintText = getString(R.string.search_or_type_url, prefs.getSearchEngineName())
        }
        val hint = hintText
        if (binding.urlBar.hint != hint) {
            binding.urlBar.hint = hint
        }
    }

    // ------------------------------------------------------------------ kalkan

    private fun showShieldDialog() {
        val tab = tabs.current ?: return
        val host = UrlUtils.host(tab.displayUrl())
        val displayHost = host.ifEmpty { getString(R.string.app_name) }
        val isAllowlisted = if (host.isNotEmpty()) prefs.isAllowlisted(host) else false

        ShieldSheet(
            context = this,
            host = displayHost,
            isProtectionActive = !isAllowlisted,
            onToggleProtection = { active ->
                if (host.isNotEmpty()) {
                    prefs.setAllowlisted(host, !active)
                    tab.allowlisted = !active
                    refreshChrome()
                    tab.webView?.reload()
                }
            }
        ).show()
    }

    // -------------------------------------------------------------------- source / network log

    private fun isDark() =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** raw: the address fetched again (View source); otherwise the HTML the page has right now. */
    private fun openSource(tab: Tab?, raw: Boolean) {
        tab ?: return
        val url = tab.pageUrl
        val web = tab.webView ?: return
        if (raw) {
            startActivity(SourceActivity.forUrl(this, getString(R.string.menu_view_source), url, web.settings.userAgentString, tab.incognito))
            return
        }
        web.evaluateJavascript("(function(){return document.documentElement.outerHTML})()") { value ->
            val html = (runCatching { org.json.JSONTokener(value).nextValue() as? String }.getOrNull()).orEmpty()
            if (html.isEmpty()) {
                toast(getString(R.string.source_failed, ""))
                return@evaluateJavascript
            }
            val text = "<!DOCTYPE html>\n$html"
            val file = java.io.File(cacheDir, "source-" + System.nanoTime() + ".html")
            val plain = java.io.File(cacheDir, "source-" + System.nanoTime() + ".txt")
            Thread {
                file.writeText(SourceActivity.sourcePage(text, isDark()))
                plain.writeText(text)
                runOnUiThread {
                    startActivity(SourceActivity.forFile(this, getString(R.string.menu_page_html), file, plain, false))
                }
            }.start()
        }
    }

    private fun openNetworkLog(tab: Tab?) {
        tab ?: return
        val list = com.orbit.browser.browser.NetworkLog.entries(tab.id)
        if (list.isEmpty()) {
            toast(getString(R.string.no_network_log))
            return
        }
        val title = getString(R.string.menu_network_log)
        val file = java.io.File(cacheDir, "netlog-" + System.nanoTime() + ".html")
        val plain = java.io.File(cacheDir, "netlog-" + System.nanoTime() + ".txt")
        Thread {
            file.writeText(com.orbit.browser.browser.NetworkLog.html(list, title, isDark()))
            plain.writeText(com.orbit.browser.browser.NetworkLog.text(list))
            runOnUiThread { startActivity(SourceActivity.forFile(this, title, file, plain, true)) }
        }.start()
    }

    // -------------------------------------------------------------------- menü

    private fun showMenu() {
        val tab = tabs.current
        val url = tab?.pageUrl.orEmpty()
        val web = tab?.webView
        val hasPage = url.isNotEmpty() && tab?.isHome != true
        val bookmarked = hasPage && db.isBookmarked(url)

        val shieldHost = UrlUtils.host(tab?.displayUrl())
        val shieldAllowlisted = shieldHost.isNotEmpty() && prefs.isAllowlisted(shieldHost)
        val shieldBlocking = prefs.adBlockEnabled && !shieldAllowlisted

        val items = listOf(
            MenuSheet.Item(
                ID_SHIELD,
                if (shieldBlocking) R.drawable.ic_shield else R.drawable.ic_shield_off,
                getString(R.string.shield_title)
            ),
            MenuSheet.Item(
                ID_BOOKMARK,
                if (bookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark,
                getString(if (bookmarked) R.string.remove_bookmark else R.string.add_bookmark),
                enabled = hasPage,
                active = bookmarked
            ),
            MenuSheet.Item(ID_BOOKMARKS, R.drawable.ic_bookmark, getString(R.string.bookmarks)),
            MenuSheet.Item(ID_HISTORY, R.drawable.ic_history, getString(R.string.history)),
            MenuSheet.Item(
                ID_FIND, R.drawable.ic_find, getString(R.string.find_in_page),
                enabled = hasPage
            ),
            MenuSheet.Item(ID_TRANSLATE, R.drawable.ic_translate, getString(R.string.translate_page),
                enabled = hasPage
            ),
            MenuSheet.Item(
                ID_MARK_AD, R.drawable.ic_mark_ad, getString(R.string.menu_mark_ad),
                enabled = hasPage && web != null
            ),
            MenuSheet.Item(
                ID_VIEW_SOURCE, R.drawable.ic_code, getString(R.string.menu_view_source),
                enabled = hasPage && UrlUtils.isHttp(url)
            ),
            MenuSheet.Item(
                ID_PAGE_HTML, R.drawable.ic_code, getString(R.string.menu_page_html),
                enabled = hasPage && web != null
            ),
        ) + (if (prefs.networkLog) listOf(
            MenuSheet.Item(ID_NET_LOG, R.drawable.ic_list, getString(R.string.menu_network_log), enabled = hasPage)
        ) else emptyList()) + listOf(
            MenuSheet.Item(ID_USERSCRIPTS, R.drawable.ic_settings, getString(R.string.us_menu)),
            MenuSheet.Item(ID_DOWNLOADS, R.drawable.ic_download, getString(R.string.downloads_title)),
            MenuSheet.Item(ID_WALLPAPER, R.drawable.ic_wallpaper, getString(R.string.pref_wallpaper)),
            MenuSheet.Item(
                ID_ADD_HOME, R.drawable.ic_add, getString(R.string.add_to_home),
                enabled = hasPage
            ),
            MenuSheet.Item(
                ID_DESKTOP, R.drawable.ic_desktop, getString(R.string.desktop_site),
                enabled = web != null && hasPage,
                active = tab?.desktopMode == true
            ),
            MenuSheet.Item(
                ID_SHARE, R.drawable.ic_share, getString(R.string.share),
                enabled = hasPage
            ),
            MenuSheet.Item(ID_SETTINGS, R.drawable.ic_settings, getString(R.string.settings)),
            MenuSheet.Item(ID_EXIT, R.drawable.ic_exit, getString(R.string.exit))
        )

        val onPick: (Int) -> Unit = { id ->
            when (id) {
                ID_SHIELD -> showShieldDialog()
                ID_WALLPAPER -> chooseWallpaper()
                ID_BOOKMARK -> {
                    if (bookmarked) {
                        db.removeBookmark(url)
                        toast(getString(R.string.bookmark_removed))
                    } else {
                        db.addBookmark(url, tab?.title)
                        toast(getString(R.string.bookmark_added))
                    }
                }
                ID_BOOKMARKS -> openList(ListActivity.MODE_BOOKMARKS)
                ID_HISTORY -> openList(ListActivity.MODE_HISTORY)
                ID_FIND -> showFindDialog()
                ID_TRANSLATE -> showTranslateSheet()
                ID_MARK_AD -> web?.let { adMarker.start(it) }
                ID_USERSCRIPTS -> showUserScripts()
                ID_VIEW_SOURCE -> openSource(tab, raw = true)
                ID_PAGE_HTML -> openSource(tab, raw = false)
                ID_NET_LOG -> openNetworkLog(tab)
                ID_DOWNLOADS -> startActivity(Intent(this, DownloadsActivity::class.java))
                ID_ADD_HOME -> addToHomeScreen()
                ID_DESKTOP -> tab?.let {
                    it.desktopMode = !it.desktopMode
                    it.webView?.let { w -> WebViewFactory.setDesktopMode(w, it.desktopMode) }
                    toast(getString(if (it.desktopMode) R.string.desktop_on else R.string.desktop_off))
                }
                ID_SHARE -> shareUrl(url, tab?.title)
                ID_SETTINGS -> startActivity(Intent(this, SettingsActivity::class.java))
                ID_EXIT -> finish()
            }
        }
        // Adres çubuğu üstteyse menü ⋮ düğmesinin altında açılır.
        val menu = MenuSheet(this)
        if (urlBarOnTop) menu.showAsDropdown(binding.navMenu, items, onPick) else menu.show(items, onPick)
    }

    private fun showTranslateSheet() {
        val tab = tabs.current ?: return
        val url = tab.displayUrl()
        if (url.isEmpty() || tab.isHome) return

        val translator = PageTranslator.of(tab.webView)
        TranslateSheet(
            context = this,
            currentUrl = url,
            translated = translator?.isActive == true,
            onTranslate = { source, target ->
                if (translator != null) {
                    translator.start(this, source, target)
                } else {
                    toast(getString(R.string.translate_unavailable))
                }
            },
            onOpenInGoogle = { translateUrl -> load(translateUrl) },
            onRestore = { translator?.restore() }
        ).show()
    }

    /**
     * Masaüstü kısayolu: kimlik = host, ikon = favicon (yoksa uygulama ikonu).
     * Aynı host için tekrar eklenirse mevcut kısayol güncellenir.
     */
    private fun addToHomeScreen() {
        val tab = tabs.current ?: return
        val pageUrl = tab.pageUrl
        val host = UrlUtils.host(pageUrl)
        if (host.isEmpty() || !UrlUtils.isHttp(pageUrl)) return

        // Yedek ikon @drawable/ic_orbit_logo — mipmap/ic_launcher adaptive-icon
        // olduğu için Samsung TouchWiz (Android 6) launcher'ında pinlerken
        // hata veriyor.
        val icon = FaviconStore.load(this, host)
            ?.let { IconCompat.createWithBitmap(it) }
            ?: IconCompat.createWithResource(this, R.drawable.ic_orbit_logo)

        val label = tab.title.ifBlank { host }
        val shortcut = ShortcutInfoCompat.Builder(this, host)
            .setShortLabel(label)
            .setIcon(icon)
            .setIntent(
                Intent(this, WebappActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .setData(android.net.Uri.parse(pageUrl))
                    .putExtra(WebappActivity.EXTRA_URL, pageUrl)
            )
            .build()

        // Всегда системный диалог подтверждения: так «Add» гарантированно
        // даёт иконку, а состояние кеша не может разойтись со столом
        // (например, после ручного удаления ярлыка). Повторное «Add»
        // снова спрашивает — подтвердил дважды = две иконки.
        val ok = ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
        toast(if (ok) getString(R.string.shortcut_added) else getString(R.string.shortcut_failed))
    }

    private fun openList(mode: String) {
        pickUrl.launch(
            Intent(this, ListActivity::class.java).putExtra(ListActivity.EXTRA_MODE, mode)
        )
    }

    private fun shareUrl(url: String, title: String?) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            putExtra(Intent.EXTRA_SUBJECT, title.orEmpty())
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share)))
    }

    // ---------------------------------------------------- başlangıç kısayolları

    /**
     * Kısayola uzun basınca çıkan seçenekler. Elle eklenen bir kısayol
     * düzenlenip silinebilir; geçmişten türeyen kısayol yalnızca ızgaradan
     * gizlenir — geçmiş kaydına dokunulmaz.
     */
    private fun showShortcutOptions(entry: BrowserDb.Entry, pinned: Boolean) {
        val label = entry.title.ifBlank { UrlUtils.forDisplay(entry.url) }
        if (!pinned) {
            AlertDialog.Builder(this)
                .setTitle(label)
                .setMessage(R.string.shortcut_remove_confirm)
                .setPositiveButton(R.string.shortcut_remove) { _, _ -> hideShortcut(entry) }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val options = arrayOf(
            getString(R.string.shortcut_edit),
            getString(R.string.shortcut_remove)
        )
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(options) { _, which ->
                if (which == 0) {
                    showShortcutEditor(entry)
                } else {
                    prefs.pinnedShortcuts = prefs.pinnedShortcuts.filterNot { it.url == entry.url }
                    binding.homeView.refresh(db)
                }
            }
            .show()
    }

    /** Geçmişten türeyen kısayolu gizler: site bir daha ızgarada belirmez. */
    private fun hideShortcut(entry: BrowserDb.Entry) {
        val host = UrlUtils.host(entry.url)
        if (host.isEmpty()) return
        prefs.hiddenShortcutHosts = prefs.hiddenShortcutHosts + host
        binding.homeView.refresh(db)
    }

    /**
     * Kısayol ekleme/düzenleme penceresi. [existing] verilirse aynı kayıt
     * yerinde güncellenir, yoksa listenin sonuna eklenir.
     */
    private fun showShortcutEditor(existing: BrowserDb.Entry?) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val nameInput = android.widget.EditText(this).apply {
            hint = getString(R.string.shortcut_name_hint)
            setSingleLine()
            setText(existing?.title.orEmpty())
        }
        val urlInput = android.widget.EditText(this).apply {
            hint = getString(R.string.shortcut_url_hint)
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(existing?.url.orEmpty())
        }
        val form = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(nameInput)
            addView(urlInput)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.shortcut_add_title else R.string.shortcut_edit)
            .setView(form)
            .setPositiveButton(R.string.save) { _, _ ->
                saveShortcut(existing, nameInput.text.toString(), urlInput.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveShortcut(existing: BrowserDb.Entry?, name: String, address: String) {
        val raw = address.trim()
        if (raw.isEmpty()) return
        // Şema yazılmadıysa https varsayılır; ardından adresin gerçekten bir
        // ana bilgisayarı olduğu doğrulanır.
        val url = if (raw.contains("://")) raw else "https://$raw"
        if (UrlUtils.host(url).isEmpty()) {
            toast(getString(R.string.shortcut_url_invalid))
            return
        }
        val title = name.trim().ifEmpty { UrlUtils.forDisplay(url).substringBefore('/') }
        val item = BrowserDb.Entry(url, title)
        val list = prefs.pinnedShortcuts.toMutableList()
        val index = if (existing == null) -1 else list.indexOfFirst { it.url == existing.url }
        if (index >= 0) {
            list[index] = item
        } else {
            // Aynı adres iki kutucuk olarak durmasın.
            list.removeAll { it.url == url }
            list.add(item)
        }
        prefs.pinnedShortcuts = list
        binding.homeView.refresh(db)
    }

    private fun showFindDialog() {
        val web = tabs.current?.webView ?: return
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.find_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.find_in_page)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ -> web.findAllAsync(input.text.toString()) }
            .setNegativeButton(R.string.cancel) { _, _ -> web.clearMatches() }
            .show()
    }

    // ------------------------------------------------------------------ sekmeler

    private fun showTabs() {
        TabsSheet(
            context = this,
            tabs = { tabs.tabs },
            current = { tabs.current },
            onSelect = { tab ->
                hideKeyboard()
                hideSuggestions()
                tabs.select(tab)
                refreshChromeNow()
            },
            onClose = { tab ->
                // Sekme kapandığında adres çubuğu anında (bir sonraki kareyi
                // beklemeden) yeni geçerli sekmeye eşitlenir; eski URL
                // kalmaz. TabManager.close önce geçerli sekmeyi değiştirip
                // sonra WebView'i yok eder — odak yarışı kalmaz.
                tabs.close(tab)
                refreshChromeNow()
            },
            onNew = { incognito ->
                hideKeyboard()
                hideSuggestions()
                tabs.newTab(Prefs.HOME_URL, incognito)
                refreshChromeNow()
            }
        ).show()
    }

    // ------------------------------------------------- WebViewClient geri çağrıları

    override fun onPageUrlChanged(tab: Tab, url: String) {
        // Şerit arka plandaki sekmelerin adresini de gösterir.
        if (tab !== tabs.current && tabStrip == null) return
        runOnUiThread { refreshChrome() }
    }

    override fun onPageStarted(tab: Tab) {
        tab.webView?.let { adMarker.onPageStarted(it) }
        if (tab !== tabs.current) return
        isLoading = true
        refreshChrome()
    }

    override fun onPageFinished(tab: Tab) {
        if (prefs.saveHistory && !tab.incognito && UrlUtils.isHttp(tab.pageUrl)) {
            db.recordVisit(tab.pageUrl, tab.title)
        }
        if (tab !== tabs.current) return
        isLoading = false
        refreshChrome()
    }

    override fun onExternalIntent(uri: Uri): Boolean = openExternally(uri)

    /** A `*.user.js` address was opened: offer to install it, then leave the blank page. */
    override fun onUserScriptUrl(tab: Tab, url: String) {
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            UserScriptInstaller.installFromUrl(this, url) {
                // Only when the script address itself was loaded (a blank page): leave it.
                tab.webView?.let {
                    val shown = it.url?.substringBefore('?')?.endsWith(".user.js", ignoreCase = true) == true
                    if (shown && it.canGoBack()) it.goBack()
                }
            }
        }
    }

    /** Long press on a link or image: open, copy link, copy link text, share, download. */
    override fun onWebViewLongPress(tab: Tab, web: WebView): Boolean {
        val hit = web.hitTestResult
        val type = hit.type
        val extra = hit.extra
        val isLink = type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val isImage = type == WebView.HitTestResult.IMAGE_TYPE ||
            type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        if (!isLink && !isImage) return false
        // The page tells the address, the text of the link and the image source.
        val handler = android.os.Handler(android.os.Looper.getMainLooper()) { msg ->
            val data = msg.data
            val url = data.getString("url")?.takeIf { it.isNotEmpty() }
                ?: extra.takeIf { type == WebView.HitTestResult.SRC_ANCHOR_TYPE }
            val src = data.getString("src")?.takeIf { it.isNotEmpty() }
                ?: extra.takeIf { type == WebView.HitTestResult.IMAGE_TYPE }
            showLinkMenu(tab, url, data.getString("title"), src)
            true
        }
        web.requestFocusNodeHref(handler.obtainMessage())
        return true
    }

    private fun showLinkMenu(tab: Tab, url: String?, text: String?, imageSrc: String?) {
        if (isFinishing) return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: Int, action: () -> Unit) {
            labels.add(getString(label))
            actions.add(action)
        }
        fun copy(value: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(null, value))
            Toast.makeText(this, R.string.ctx_copied, Toast.LENGTH_SHORT).show()
        }
        if (!url.isNullOrEmpty()) {
            add(R.string.ctx_open_new_tab) { tabs.newTab(url, tab.incognito, true); refreshChromeNow() }
            add(R.string.ctx_open_background) { tabs.newTab(url, tab.incognito, false); refreshChromeNow() }
            add(R.string.ctx_copy_link) { copy(url) }
            if (!text.isNullOrBlank()) add(R.string.ctx_copy_link_text) { copy(text.trim()) }
            add(R.string.ctx_share_link) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                startActivity(Intent.createChooser(send, null))
            }
        }
        val imgHttp = imageSrc?.startsWith("http", ignoreCase = true) == true
        val imgLocal = imageSrc?.startsWith("blob:", ignoreCase = true) == true ||
            imageSrc?.startsWith("data:", ignoreCase = true) == true
        if (!imageSrc.isNullOrEmpty() && (imgHttp || imgLocal)) {
            if (imgHttp) add(R.string.ctx_open_image) { tabs.newTab(imageSrc, tab.incognito, true); refreshChromeNow() }
            // Download image: the normal download (Downloads list, Downloads folder, pause / resume).
            if (imgHttp) add(R.string.ctx_download_image) {
                startDownload(imageSrc, tab.webView?.settings?.userAgentString, null, null, -1)
            }
            // Save image: straight into the gallery (Pictures/Orbit); works for blob: and data: pictures too.
            add(R.string.ctx_save_image) { saveImage(tab, imageSrc) }
            if (imgHttp) add(R.string.ctx_copy_image_link) { copy(imageSrc) }
        }
        if (labels.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle((url ?: imageSrc)?.let { if (it.length > 100) it.take(100) + "…" else it })
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private val userScriptHost = object : UserScripts.Host {
        override fun openTab(url: String, background: Boolean) {
            runOnUiThread {
                tabs.newTab(url, false, !background)
                refreshChromeNow()
            }
        }

        override fun toast(text: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun showUserScripts() {
        val manager = UserScripts.get(this)
        val web = tabs.current?.webView
        // Straight to the manager; the page's own menu commands are listed at its top.
        val open = { startActivity(Intent(this, UserScriptsActivity::class.java)) }
        if (web == null || tabs.current?.isHome == true) {
            manager.setPageCommands(null, emptyList())
            open()
            return
        }
        manager.commands(web) { cmds ->
            manager.setPageCommands(web, cmds)
            open()
        }
    }

    override fun onMainFrameSslError(tab: Tab, url: String) {
        if (tab !== tabs.current) return
        isLoading = false
        refreshChrome()
        Toast.makeText(
            this,
            getString(R.string.ssl_error, UrlUtils.host(url)) +
                if (android.os.Build.VERSION.SDK_INT < 25) "\n" + getString(R.string.ssl_error_old_android) else "",
            Toast.LENGTH_LONG
        ).show()
    }

    /** Aynı sekmenin oluşturucusu art arda ölürse sayfa döngüye girmesin diye. */
    private var lastRendererGoneTab = -1L
    private var lastRendererGoneAt = 0L

    override fun onRendererGone(tab: Tab, view: android.webkit.WebView) {
        // Tüm WebView'ler aynı oluşturucuyu paylaşır; her biri için ayrı geri
        // çağrı gelir. Geçerli olmayanlar seçilince yeniden yüklenir.
        val wasCurrent = tabs.onRendererGone(tab)
        if (!wasCurrent) {
            refreshChrome()
            return
        }
        isLoading = false
        val now = android.os.SystemClock.elapsedRealtime()
        val looping = tab.id == lastRendererGoneTab && now - lastRendererGoneAt < RENDERER_RETRY_WINDOW_MS
        lastRendererGoneTab = tab.id
        lastRendererGoneAt = now
        if (looping) {
            // İkinci kez kısa sürede öldü: sayfa boş kalır, yenile düğmesi
            // yeniden dener.
            toast(getString(R.string.page_crashed))
        } else {
            binding.webContainer.post {
                if (isFinishing || tab !== tabs.current) return@post
                tabs.select(tab)
                refreshChromeNow()
            }
            toast(getString(R.string.page_crashed_reloaded))
        }
        refreshChromeNow()
    }

    private fun openExternally(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return true
        val allowed = setOf(
            "tel", "mailto", "sms", "mms", "geo", "market",
            "whatsapp", "tg", "t.me", "viber", "vk", "vksms", "ok",
            "skype", "zoommtg", "intent", "maps"
        )
        if (scheme !in allowed) {
            toast(getString(R.string.no_app_for_link))
            return true
        }
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.no_app_for_link))
            true
        }
    }

    // ------------------------------------------------- WebChromeClient geri çağrıları

    override fun onProgress(tab: Tab, progress: Int) {
        if (tab !== tabs.current || tab.isHome) return
        val loading = progress in 1..99
        if (loading == isLoading) return
        isLoading = loading
        updateReloadIcon()
    }

    override fun onTitle(tab: Tab, title: String) {
        if (tab === tabs.current || tabStrip != null) refreshChrome()
    }

    override fun onIcon(tab: Tab, icon: Bitmap?) {
        if (icon == null) return
        val host = UrlUtils.host(tab.pageUrl)
        if (host.isNotEmpty()) FaviconStore.save(this, host, icon)
        tabStrip?.onIcon(tab, icon)
    }

    override fun onNewWindow(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val src = tabs.current?.pageUrl.orEmpty()
        val page = if (UrlUtils.isHttp(src)) src else "https://local.invalid/"
        if (prefs.adBlockEnabled && adblock.engine.blocks(url, page, "popup")) {
            Toast.makeText(this, R.string.popup_blocked, Toast.LENGTH_SHORT).show()
            return true
        }
        // Aynı gerekçe onNewIntent'teki gibi: odak yeni sekmeye geçmeden önce
        // temizlenmezse eski sekmenin URL'si çubukta kalıyor.
        hideKeyboard()
        hideSuggestions()
        tabs.newTab(url, tabs.current?.incognito == true, select = true)
        refreshChromeNow()
        return true
    }

    override fun onCreateNewTab(): Tab? {
        // Сразу с готовым WebView: transport из window.open должен получить
        // живой view, иначе открывается пустой таб с главной.
        val newTab = tabs.newWebTab()
        if (newTab != null) refreshChromeNow()
        return newTab
    }

    override fun onNewTabReady(tab: Tab) {
        // `sendToTarget` açılır pencereyi açana bağlayan mesajı ana kuyruğa
        // koydu. Seçim o mesajdan sonra çalışsın diye o da kuyruğa girer:
        // önce seçilseydi canlı sekme sınırı açanı hemen uyutur, açılır
        // pencere de içeriğini alamadan boş kalırdı.
        binding.webContainer.post {
            if (isFinishing || tab !in tabs.tabs) return@post
            hideKeyboard()
            hideSuggestions()
            tabs.select(tab)
            refreshChromeNow()
        }
    }

    override fun onCloseTab(tab: Tab) {
        // Kendi geri çağrısının içindeki WebView'i yok etmemek için bir tur sonra.
        binding.webContainer.post {
            if (isFinishing || tab !in tabs.tabs) return@post
            tabs.close(tab)
            refreshChromeNow()
        }
    }

    override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) {
            callback.onCustomViewHidden()
            return
        }
        customView = view
        customViewCallback = callback
        // WebView ana düzende bağlı kalır; tam ekran kabı opaktır ve üzerini
        // örter. Kaydırma konumu, sayfa olası bir yeniden düzenlenmeye karşı
        // sürekli izlenen lastScrollY'den alınır.
        fullscreenScrollY = tabs.current?.webView?.lastScrollY
            ?: tabs.current?.webView?.scrollY ?: 0
        binding.fullscreenContainer.addView(view)
        binding.fullscreenContainer.visibility = View.VISIBLE
        hideSystemBars()
    }

    override fun onHideCustomView() {
        val view = customView ?: return
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.visibility = View.GONE
        showSystemBars()
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        // Sayfa olası geç yeniden düzenlenmelere karşı konumu birkaç kez geri
        // koyar; araya kullanıcı kaydırması girmesin diye yalnızca konum
        // hâlâ beklenenden farklıysa uygulanır.
        val savedY = fullscreenScrollY
        val web = tabs.current?.webView
        if (savedY > 0 && web != null) {
            for (delay in longArrayOf(60, 250, 500)) {
                binding.webContainer.postDelayed({
                    if (web.scrollY != savedY && fullscreenScrollY == savedY) {
                        web.scrollTo(0, savedY)
                    }
                }, delay)
            }
        }
    }

    override fun onFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback
        return try {
            filePicker.launch(params.createIntent())
            true
        } catch (_: ActivityNotFoundException) {
            fileCallback = null
            false
        }
    }

    // ------------------------------------------------------------------- indirme

    /** Save image: the picture into the gallery. On Android 6-9 storage access is asked once first. */
    private fun saveImage(tab: Tab, src: String) {
        val go = {
            ImageSaver.save(
                this, tab.webView, src, tab.pageUrl,
                tab.webView?.settings?.userAgentString.orEmpty(), tab.incognito
            )
        }
        if (DownloadHelper.needsStoragePermission(this) && !storageAsked) {
            storageAsked = true
            afterStorageAnswer = { go() }
            storagePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            go()
        }
    }

    private fun startDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        size: Long
    ) {
        // A blob: address exists only inside the page: ask the page to hand its bytes over.
        if (url.startsWith("blob:", ignoreCase = true)) {
            val name = Regex("filename\\*?=\"?([^\";]+)").find(contentDisposition.orEmpty())?.groupValues?.get(1)
                ?: android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
            tabs.current?.webView?.evaluateJavascript(
                "window.__orbitBlobSave&&window.__orbitBlobSave(" + org.json.JSONObject.quote(url) + "," +
                    org.json.JSONObject.quote(name) + ")", null
            )
            return
        }
        // Android 6-9: ask for storage access once; until it is granted the download
        // still starts, in the app's own download folder.
        if (DownloadHelper.needsStoragePermission(this) && !storageAsked) {
            storageAsked = true
            storagePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && !notificationAsked &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationAsked = true
            storagePermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val ok = DownloadHelper.enqueue(
            this, url, userAgent, contentDisposition, mimeType, size, tabs.current?.webView?.url
        )
        toast(getString(if (ok) R.string.download_started else R.string.download_failed))
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------------ popup guard & media

    private var lastPopupAt = 0L
    private var mediaPill: android.widget.LinearLayout? = null

    override fun allowNewWindow(tab: Tab, isUserGesture: Boolean): Boolean {
        if (!prefs.popupBlock || tab.allowlisted) return true
        val now = android.os.SystemClock.uptimeMillis()
        val tooSoon = now - lastPopupAt < 1500
        lastPopupAt = now
        if (!isUserGesture || tooSoon || tabs.tabs.size >= 25) {
            toast(getString(R.string.popup_blocked))
            return false
        }
        return true
    }

    override fun onRedirectBlocked(tab: Tab, url: String) {
        runOnUiThread {
            showBlocked(url, R.string.redirect_blocked)
            // A fresh popup tab whose first address was refused has nothing to show.
            if (tab.opener != null && tab.pageUrl.isEmpty()) onCloseTab(tab)
        }
    }

    private var lastBlockedAt = 0L

    /** "Popup blocked · host" with a one-tap Open: allows that site for the session and loads it here. */
    private fun showBlocked(url: String, textRes: Int = R.string.popup_blocked) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastBlockedAt < 2200) return
        lastBlockedAt = now
        val host = UrlUtils.host(url)
        val text = getString(textRes) + if (host.isNotEmpty()) " · $host" else ""
        val bar = com.google.android.material.snackbar.Snackbar.make(
            binding.root, text, com.google.android.material.snackbar.Snackbar.LENGTH_LONG
        )
        if (UrlUtils.isHttp(url)) {
            bar.setAction(R.string.popup_open) {
                com.orbit.browser.browser.PopupGuard.shared.allowForSession(url)
                tabs.loadInCurrent(url)
            }
        }
        bar.show()
    }

    private fun updateMediaButton() {
        val tab = tabs.current
        val show = prefs.mediaDetect && tab != null && !tab.isHome &&
            (tab.mediaItems.isNotEmpty() || StreamResolver.isResolvable(tab.pageUrl))
        var pill = mediaPill
        if (!show || tab == null) {
            pill?.visibility = View.GONE
            return
        }
        if (pill == null) {
            val d = resources.displayMetrics.density
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 24 * d
                    setColor(0xDD202124.toInt())
                }
                setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
                elevation = 6 * d
            }
            val icons = intArrayOf(R.drawable.ic_play, R.drawable.ic_audio, R.drawable.ic_download)
            val labels = intArrayOf(R.string.media_play, R.string.media_audio, R.string.media_download)
            for (i in icons.indices) {
                val btn = android.widget.ImageButton(this).apply {
                    setImageResource(icons[i])
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                    contentDescription = getString(labels[i])
                    setOnClickListener { mediaAction(i) }
                }
                box.addView(btn, android.widget.LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
            }
            val lp = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.END or android.view.Gravity.BOTTOM
            ).apply { setMargins(0, 0, (12 * d).toInt(), (24 * d).toInt()) }
            binding.webContainer.addView(box, lp)
            mediaPill = box
            pill = box
        }
        pill.visibility = View.VISIBLE
        if (StreamResolver.isResolvable(tab.pageUrl)) StreamResolver.warmUp(this, tab.pageUrl)
    }

    /** On a YouTube-like page the page itself is the item (yt-dlp looks it up); otherwise the sniffed files. */
    private fun mediaTargets(): List<PageMedia> {
        val tab = tabs.current ?: return emptyList()
        if (StreamResolver.isResolvable(tab.pageUrl)) return listOf(PageMedia(tab.pageUrl, tab.title, tab.pageUrl))
        return tab.mediaItems.toList()
    }

    /** kind: 0 = play, 1 = audio only, 2 = download. */
    private fun mediaAction(kind: Int) {
        val targets = mediaTargets()
        if (targets.isEmpty()) return
        if (targets.size == 1) {
            runMedia(kind, targets[0])
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.media_title)
            .setItems(targets.map { it.label() }.toTypedArray()) { _, i -> runMedia(kind, targets[i]) }
            .show()
    }

    private fun runMedia(kind: Int, item: PageMedia) {
        val tab = tabs.current ?: return
        when (kind) {
            0 -> MediaHub.open(this, tab, item)
            1 -> {
                if (android.os.Build.VERSION.SDK_INT >= 33 && !notificationAsked &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    notificationAsked = true
                    storagePermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
                MediaHub.open(this, tab, item, audioOnly = true)
            }
            else -> downloadMedia(tab, item)
        }
    }

    private fun downloadMedia(tab: Tab, item: PageMedia) {
        if (item.resolve) {
            AlertDialog.Builder(this)
                .setTitle(item.title.ifEmpty { item.label() })
                .setItems(arrayOf(getString(R.string.media_dl_video), getString(R.string.media_dl_audio))) { _, w ->
                    downloadResolved(item, w == 1)
                }
                .show()
        } else if (item.isStream) {
            toast(getString(R.string.media_no_dl))
        } else {
            startDownload(item.url, tab.webView?.settings?.userAgentString, null, null, -1L)
        }
    }

    /**
     * Looks the page up, then asks for the quality when there is a choice (nothing is forced when there is
     * only one). The chosen quality is remembered as the new default; the job appears in the Downloads list.
     */
    private fun downloadResolved(item: PageMedia, audio: Boolean) {
        PlayerSettings.init(this)
        toast(getString(R.string.media_preparing))
        MediaHub.resolve(this, item.url) { res ->
            if (isFinishing || isDestroyed) return@resolve
            val opts = if (audio) res.audios else res.videos
            if (opts.size < 2) {
                startStreamJob(item, res.title, audio, opts.firstOrNull(), opts)
                return@resolve
            }
            val default = if (audio) {
                when (PlayerSettings.audioLevel) {
                    0 -> 0
                    2 -> opts.lastIndex
                    else -> opts.size / 2
                }
            } else {
                val pick = StreamResolver.pickVideo(res, PlayerSettings.videoHeight)
                opts.indexOfFirst { it.height == pick?.height }.coerceAtLeast(0)
            }
            val labels = opts.map {
                if (audio) getString(R.string.quality_kbps, it.bitrate, it.ext) else "${it.height}p"
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(if (audio) R.string.quality_audio_title else R.string.quality_video_title)
                .setSingleChoiceItems(labels, default) { d, i ->
                    d.dismiss()
                    startStreamJob(item, res.title, audio, opts[i], opts)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun startStreamJob(
        item: PageMedia, resolvedTitle: String, audio: Boolean,
        chosen: StreamResolver.Stream?, options: List<StreamResolver.Stream>
    ) {
        if (chosen != null && options.size > 1) {
            if (audio) PlayerSettings.setAudioLevel(StreamResolver.audioLevelOf(options, chosen))
            else if (chosen.height > 0) PlayerSettings.setVideoHeight(chosen.height)
        }
        try {
            StreamJobs.start(
                this, item.url, item.title.ifEmpty { resolvedTitle }, audio,
                chosen?.height ?: 0, chosen?.bitrate ?: 0, chosen?.ext.orEmpty()
            )
            toast(getString(R.string.media_dl_started))
        } catch (t: Throwable) {
            val msg = t.message.orEmpty().lines().lastOrNull { it.isNotBlank() }.orEmpty().take(140)
            toast(getString(R.string.media_resolve_failed, msg))
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        /** İlk kare çizildikten sonra WebView sağlayıcısının önden yüklenmesi. */
        const val WARM_UP_DELAY_MS = 400L

        /** Bu süre içinde aynı sekmenin oluşturucusu yine ölürse otomatik yeniden yükleme yapılmaz. */
        const val RENDERER_RETRY_WINDOW_MS = 10_000L

        /** Adres çubuğu önerileri için yazma duraksaması. */
        const val SUGGEST_DEBOUNCE_MS = 150L

        const val ID_WALLPAPER = 21
        const val ID_BOOKMARK = 3
        const val ID_BOOKMARKS = 4
        const val ID_HISTORY = 5
        const val ID_FIND = 6
        const val ID_DESKTOP = 7
        const val ID_SHARE = 8
        const val ID_SETTINGS = 9
        const val ID_EXIT = 10
        const val ID_TRANSLATE = 11
        const val ID_SHIELD = 12
        const val ID_ADD_HOME = 13
        const val ID_MARK_AD = 15
        const val ID_USERSCRIPTS = 16
        const val ID_DOWNLOADS = 17
        const val ID_VIEW_SOURCE = 18
        const val ID_PAGE_HTML = 19
        const val ID_NET_LOG = 20
    }
}
