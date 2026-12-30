package com.orbit.browser.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.orbit.browser.R
import com.orbit.browser.browser.NetworkLog
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shows text as a page: a site's HTML source (fetched again, as View source does), the HTML the page has now
 * (its DOM), or the network log. Everything shown is escaped; scripting is on only for the log's filter.
 */
class SourceActivity : AppCompatActivity() {

    private lateinit var web: SourceWebView
    private var plain = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val d = resources.displayMetrics.density
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) Color.parseColor("#121212") else Color.WHITE
        val fg = if (dark) Color.WHITE else Color.BLACK

        val back = Button(this).apply {
            text = "←"
            setOnClickListener { finish() }
        }
        val label = TextView(this).apply {
            text = title
            setTextColor(fg)
            textSize = 16f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
        }
        val copy = Button(this).apply {
            text = getString(R.string.source_copy)
            setOnClickListener {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("source", plain))
                Toast.makeText(this@SourceActivity, R.string.media_copied, Toast.LENGTH_SHORT).show()
            }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
            addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        web = SourceWebView(this).apply {
            setBackgroundColor(bg)
            isVerticalScrollBarEnabled = false
            settings.javaScriptEnabled = intent.getBooleanExtra(EXTRA_SCRIPT, false)
            settings.allowFileAccess = false
            settings.allowContentAccess = false
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            fitsSystemWindows = true
            addView(bar)
            addView(
                FrameLayout(this@SourceActivity).apply {
                    addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    addView(
                        ScrollThumb(this@SourceActivity, web, if (dark) 0xCCFFFFFF.toInt() else 0xCC202124.toInt()),
                        FrameLayout.LayoutParams((32 * d).toInt(), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END)
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        })

        val file = intent.getStringExtra(EXTRA_FILE)
        val fetchUrl = intent.getStringExtra(EXTRA_URL)
        when {
            file != null -> Thread {
                val f = File(file)
                val html = runCatching { f.readText() }.getOrDefault("")
                val pf = intent.getStringExtra(EXTRA_PLAIN)?.let { File(it) }
                plain = runCatching { pf?.readText() }.getOrNull().orEmpty()
                f.delete()
                pf?.delete()
                runOnUiThread { show(html) }
            }.start()
            fetchUrl != null -> Thread {
                val ua = intent.getStringExtra(EXTRA_UA).orEmpty()
                val incognito = intent.getBooleanExtra(EXTRA_INCOGNITO, false)
                try {
                    val b = Request.Builder().url(fetchUrl)
                    if (ua.isNotEmpty()) b.header("User-Agent", ua)
                    if (!incognito) {
                        runCatching { CookieManager.getInstance().getCookie(fetchUrl) }.getOrNull()
                            ?.let { b.header("Cookie", it) }
                    }
                    val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
                    client.newCall(b.build()).execute().use { r ->
                        val text = r.body?.string().orEmpty()
                        plain = text
                        val page = sourcePage(text, dark)
                        runOnUiThread { show(page) }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this, getString(R.string.source_failed, e.message.orEmpty()), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
            else -> finish()
        }
    }

    private fun show(html: String) {
        if (isFinishing || isDestroyed) return
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    /** A WebView that tells the scroll bar when it scrolls and lets it read the scroll numbers. */
    class SourceWebView(context: Context) : WebView(context) {
        var onScroll: (() -> Unit)? = null

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            onScroll?.invoke()
        }

        fun range() = computeVerticalScrollRange()
        fun offset() = computeVerticalScrollOffset()
        fun extent() = computeVerticalScrollExtent()
    }

    /**
     * A scroll bar you can grab: a thumb at the right edge that shows while scrolling (and while held)
     * and fades out. Dragging it moves through the page.
     */
    private class ScrollThumb(context: Context, private val web: SourceWebView, color: Int) : View(context) {
        private val d = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        private val rect = RectF()
        private var dragging = false
        private val hide = Runnable { animate().alpha(0f).setDuration(250).start() }

        init {
            alpha = 0f
            web.onScroll = { reveal(); invalidate() }
            postDelayed({ reveal() }, 600)
        }

        private fun reveal() {
            animate().cancel()
            alpha = 1f
            removeCallbacks(hide)
            if (!dragging) postDelayed(hide, 1500)
        }

        private fun thumbHeight(): Float {
            val range = web.range().coerceAtLeast(1)
            return (height.toFloat() * web.extent() / range).coerceIn(48 * d, height.toFloat())
        }

        private fun thumbTop(): Float {
            val span = (web.range() - web.extent()).coerceAtLeast(1)
            return (height - thumbHeight()) * (web.offset().toFloat() / span).coerceIn(0f, 1f)
        }

        override fun onDraw(canvas: Canvas) {
            if (web.range() <= web.extent()) return
            val th = thumbHeight()
            val top = thumbTop()
            val w = (if (dragging) 8 else 5) * d
            rect.set(width - w - 3 * d, top, width - 3 * d, top + th)
            canvas.drawRoundRect(rect, w / 2, w / 2, paint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (web.range() <= web.extent()) return false
                    dragging = true
                    parent.requestDisallowInterceptTouchEvent(true)
                    reveal()
                    move(e.y)
                }
                MotionEvent.ACTION_MOVE -> if (dragging) move(e.y)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    reveal()
                    invalidate()
                }
            }
            return true
        }

        private fun move(y: Float) {
            val th = thumbHeight()
            val frac = ((y - th / 2) / (height - th).coerceAtLeast(1f)).coerceIn(0f, 1f)
            web.scrollTo(0, (frac * (web.range() - web.extent()).coerceAtLeast(0)).toInt())
            invalidate()
        }
    }

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_FILE = "file"
        private const val EXTRA_URL = "url"
        private const val EXTRA_UA = "ua"
        private const val EXTRA_INCOGNITO = "incognito"
        private const val EXTRA_PLAIN = "plain"
        private const val EXTRA_SCRIPT = "script"
        private const val LIMIT = 2_000_000

        /** An HTML source as a coloured, wrapped, monospace page. Very large sources are cut with a note. */
        fun sourcePage(text: String, dark: Boolean): String {
            val cut = text.length > LIMIT
            return HtmlHighlighter.page(
                if (cut) text.substring(0, LIMIT) else text, dark,
                if (cut) "\n\n... (cut after 2 MB)" else ""
            )
        }

        /** Source fetched again from [url]. */
        fun forUrl(context: Context, title: String, url: String, userAgent: String?, incognito: Boolean): Intent =
            Intent(context, SourceActivity::class.java)
                .putExtra(EXTRA_TITLE, title).putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_UA, userAgent.orEmpty()).putExtra(EXTRA_INCOGNITO, incognito)

        /** A ready page in [file] and the text Copy puts on the clipboard in [plain]; both files are deleted after use. */
        fun forFile(context: Context, title: String, file: File, plain: File, script: Boolean): Intent =
            Intent(context, SourceActivity::class.java)
                .putExtra(EXTRA_TITLE, title).putExtra(EXTRA_FILE, file.path)
                .putExtra(EXTRA_PLAIN, plain.path).putExtra(EXTRA_SCRIPT, script)
    }
}
