package com.orbit.browser.net

import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.orbit.browser.data.Prefs
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executor

/** Applies the DoH setting to WebView and to the app's own requests. */
object DohController {

    private var proxy: DohProxy? = null
    private var overridden = false

    // Page loads held until WebView has taken the new proxy setting. Main thread only.
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val waiting = ArrayList<() -> Unit>()
    private var pending = false
    private var generation = 0

    /** Runs [action] now, or once the proxy change is in effect. Call on the main thread. */
    fun whenReady(action: () -> Unit) {
        if (pending) waiting.add(action) else action()
    }

    /** The returned callback releases the held loads; a timeout does too, so pages never hang. */
    private fun hold(): Runnable {
        pending = true
        val mine = ++generation
        val release = Runnable {
            if (mine == generation && pending) {
                pending = false
                val actions = ArrayList(waiting)
                waiting.clear()
                actions.forEach { it() }
            }
        }
        main.postDelayed(release, 2000)
        return Runnable { main.post(release) }
    }

    /** False when DoH is on but this WebView cannot use it for pages. */
    @Synchronized
    fun apply(prefs: Prefs): Boolean {
        Doh.configure(prefs.dohMode, prefs.dohCustomUrl)
        return try {
            val supported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
            val direct = Executor { it.run() }
            if (Doh.active) {
                val local = proxy ?: DohProxy().also { proxy = it }
                if (supported) {
                    val config = ProxyConfig.Builder().addProxyRule("http://127.0.0.1:${local.port}").build()
                    ProxyController.getInstance().setProxyOverride(config, direct, hold())
                    overridden = true
                }
                supported
            } else {
                if (overridden) {
                    ProxyController.getInstance().clearProxyOverride(direct, hold())
                    overridden = false
                }
                true
            }
        } catch (_: Throwable) {
            if (pending) hold().run()
            false
        }
    }

    /** For HttpURLConnection, which has no DNS hook either. */
    fun open(url: URL): HttpURLConnection {
        val local = proxy
        val connection = if (Doh.active && local != null && url.host != "localhost" && url.host != "127.0.0.1") {
            url.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", local.port)))
        } else {
            url.openConnection()
        }
        return connection as HttpURLConnection
    }
}
