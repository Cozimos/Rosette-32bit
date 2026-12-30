package com.orbit.browser.browser

import android.os.Bundle
import android.webkit.WebView

/**
 * Bir sekme. Düşük bellekli cihazlarda aynı anda yalnızca birkaç [webView]
 * canlı tutulur; geri kalanı [savedState] içinde saklanır ve gerektiğinde
 * yeniden canlandırılır.
 */
class Tab(val id: Long, val incognito: Boolean) {

    var webView: OrbitWebView? = null
    var savedState: Bundle? = null

    /** Bu sekmenin WebView'ine bağlı kozmetik köprüsü; WebView ile birlikte doğar ve ölür. */
    var bridge: CosmeticBridge? = null

    /**
     * Bu sekmeyi `window.open` ile açan sekme. Bu sekme önündeyken açan
     * uyutulmaz; yoksa `window.opener` kopar (OAuth açılır pencereleri
     * sonucu ona `postMessage` ile döndürür).
     */
    var opener: Tab? = null

    /** Henüz WebView oluşturulmadan yüklenmesi istenen adres. */
    var pendingUrl: String? = null

    /** Arka plan iş parçacığından okunur (istek filtreleme). */
    @Volatile
    var pageUrl: String = ""

    @Volatile
    var allowlisted: Boolean = false

    /** Videos found on the current page (cleared on every new document). */
    val mediaItems = java.util.concurrent.CopyOnWriteArrayList<com.orbit.browser.media.PageMedia>()

    var title: String = ""
    var progress: Int = 100
    var desktopMode: Boolean = false

    /** Başlangıç ekranı gösteriliyor; WebView boş bir belge tutar. */
    var isHome: Boolean = false

    val isLive: Boolean get() = webView != null

    /** Görüntülenecek adres: canlı WebView yoksa saklanan bilgi kullanılır. */
    fun displayUrl(): String = pendingUrl ?: pageUrl
}
