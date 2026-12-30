package com.orbit.browser.tools

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.orbit.browser.R
import com.orbit.browser.adblock.AdblockService
import com.orbit.browser.data.Prefs
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.security.SecureRandom

/**
 * Ad marker: the user taps an element on the page, can widen or narrow the selection, and
 * the result is saved as a cosmetic filter (`host##selector`) in the custom rules, just like
 * the marker of the Pia browser. The rule is also applied to the open page immediately; the
 * engine is rebuilt in the background so that it applies to later visits as well.
 */
class AdMarker(
    private val activity: AppCompatActivity,
    private val prefs: Prefs,
    private val adblock: AdblockService
) {

    private var web: WeakReference<WebView>? = null
    private var token = ""
    private var selection = ""
    private var panel: Panel? = null
    private val script: String by lazy {
        activity.assets.open(ASSET).bufferedReader().use { it.readText() }
    }

    val isActive: Boolean get() = token.isNotEmpty()

    init {
        current = this
    }

    /** @return false if the marker cannot run on [view] (not a web page, or JavaScript is off). */
    fun start(view: WebView): Boolean {
        val url = view.url.orEmpty()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true) ||
            !view.settings.javaScriptEnabled
        ) {
            Toast.makeText(activity, R.string.marker_unavailable, Toast.LENGTH_SHORT).show()
            return false
        }
        if (isActive) close()
        web = WeakReference(view)
        token = newToken()
        selection = ""
        view.evaluateJavascript(script.replace(TOKEN_PLACEHOLDER, token), null)
        panel = Panel().also { it.show() }
        return true
    }

    fun close() {
        if (!isActive) return
        web?.get()?.evaluateJavascript("try{window.__orbitMarker.stop()}catch(e){}", null)
        token = ""
        selection = ""
        web = null
        panel?.dismiss()
        panel = null
    }

    /** The page navigated: the selection no longer exists. */
    fun onPageStarted(view: WebView) {
        if (isActive && web?.get() === view) close()
    }

    fun destroy() {
        close()
        if (current === this) current = null
    }

    private fun callPage(js: String) {
        web?.get()?.evaluateJavascript("try{window.__orbitMarker.$js}catch(e){}", null)
    }

    // ----------------------------------------------------- calls from the page (bridge threads)

    internal fun onSelect(view: WebView?, token: String, selector: String, count: Int) {
        if (view == null || selector.isEmpty()) return
        activity.runOnUiThread {
            if (!isActive || token != this.token || web?.get() !== view) return@runOnUiThread
            selection = selector
            panel?.setSelection("$selector  ($count)")
        }
    }

    internal fun onConfirm(view: WebView?, token: String, host: String, selector: String) {
        if (view == null || selector.isEmpty()) return
        activity.runOnUiThread {
            if (!isActive || token != this.token || web?.get() !== view) return@runOnUiThread
            val rule = rule(host, selector) ?: return@runOnUiThread
            AlertDialog.Builder(activity)
                .setTitle(R.string.marker_add)
                .setMessage(activity.getString(R.string.marker_confirm, rule))
                .setPositiveButton(android.R.string.ok) { _, _ -> save(view, rule, selector) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun save(view: WebView, rule: String, selector: String) {
        val lines = prefs.customRules.lines()
        if (lines.none { it.trim() == rule }) {
            val existing = prefs.customRules.trimEnd()
            prefs.customRules = if (existing.isEmpty()) rule else existing + "\n" + rule
            // Rebuild in the background; the page below is hidden right away.
            adblock.rebuild()
        }
        val css = JSONObject.quote("$selector{display:none!important}")
        view.evaluateJavascript(
            "(function(){var s=document.createElement('style');s.textContent=$css;" +
                "(document.head||document.documentElement).appendChild(s);})();",
            null
        )
        close()
        Toast.makeText(activity, R.string.marker_added, Toast.LENGTH_SHORT).show()
        if (!prefs.adBlockEnabled || !prefs.cosmeticFiltering) {
            Toast.makeText(activity, R.string.marker_added_inactive, Toast.LENGTH_LONG).show()
        }
    }

    // --------------------------------------------------------------------------------- panel

    /** Non-modal strip over the page: touches outside it still reach the web page. */
    private inner class Panel {
        private val dialog = Dialog(activity)
        private val text = TextView(activity)
        private var top = false

        init {
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()
            val surface = MaterialColors.getColor(
                activity, com.google.android.material.R.attr.colorSurface, Color.WHITE
            )
            val onSurface = MaterialColors.getColor(
                activity, com.google.android.material.R.attr.colorOnSurface, Color.BLACK
            )

            text.apply {
                setText(R.string.marker_hint)
                setTextColor(onSurface)
                textSize = 12f
                typeface = Typeface.MONOSPACE
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            fun button(label: Int, onClick: () -> Unit) = MaterialButton(activity).apply {
                setText(label)
                setAllCaps(false)
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                setOnClickListener { onClick() }
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                addView(button(R.string.marker_parent) { callPage("parent()") })
                addView(button(R.string.marker_child) { callPage("child()") })
                addView(button(R.string.marker_move) { toggleSide() })
                addView(button(R.string.marker_add) { callPage("confirm()") })
                addView(button(R.string.cancel) { close() })
            }

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(surface)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), (onSurface and 0x00FFFFFF) or 0x33000000)
                }
                addView(text)
                addView(row)
            }

            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(content)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                )
                setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setGravity(Gravity.BOTTOM)
            }
        }

        fun show() {
            if (!activity.isFinishing) dialog.show()
        }

        fun dismiss() {
            try {
                dialog.dismiss()
            } catch (_: Exception) {
            }
        }

        fun setSelection(value: String) {
            text.text = value
        }

        private fun toggleSide() {
            top = !top
            dialog.window?.setGravity(if (top) Gravity.TOP else Gravity.BOTTOM)
        }
    }

    companion object {
        private const val ASSET = "orbit_marker.js"
        private const val TOKEN_PLACEHOLDER = "__ORBIT_MARKER_TOKEN__"

        /** The marker of the running activity; [MarkerBridge] reaches it from the page side. */
        @Volatile
        internal var current: AdMarker? = null

        private val random = SecureRandom()

        private fun newToken(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /** `host##selector`; the host loses a leading `www.` so the rule covers the whole site. */
        fun rule(host: String, selector: String): String? {
            val h = host.trim().lowercase().removePrefix("www.")
            val s = selector.trim()
            if (h.isEmpty() || s.isEmpty() || s.contains('\n')) return null
            return "$h##$s"
        }
    }
}
