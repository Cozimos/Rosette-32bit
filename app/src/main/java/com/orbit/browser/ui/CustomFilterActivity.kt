package com.orbit.browser.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.color.MaterialColors
import com.orbit.browser.R
import com.orbit.browser.data.Prefs

/**
 * A full page (not a popup) for the two hand-written filter lists: custom rules, and custom filter
 * list addresses (one per line). Enter always starts a new line; saving is the Save button only.
 */
class CustomFilterActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var input: EditText
    private var kind = KIND_RULES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_RULES
        val d = resources.displayMetrics.density
        val urls = kind == KIND_URLS
        val surface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, 0)
        val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, 0)
        val dim = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)

        val back = Button(this).apply {
            text = "←"
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            setText(if (urls) R.string.pref_custom_urls else R.string.pref_custom_rules)
            setTextColor(onSurface)
            textSize = 18f
            maxLines = 1
            setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
        }
        val save = Button(this).apply {
            setText(R.string.save)
            setOnClickListener { save() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(back)
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(save)
        }
        val help = TextView(this).apply {
            setText(if (urls) R.string.custom_urls_help else R.string.custom_rules_help)
            setTextColor(dim)
            textSize = 13f
            setPadding((16 * d).toInt(), (4 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }
        input = EditText(this).apply {
            setText(if (urls) prefs.customFilterUrls.joinToString("\n") else prefs.customRules)
            hint = if (urls) "https://example.com/custom_filters.txt\nhttps://example.com/privacy_list.txt"
            else "||ads.example.com^\nexample.com##.banner"
            // Multi-line text with no Enter action: the Enter key makes a new line, never "OK" / "Done".
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setHorizontallyScrolling(false)
            isSingleLine = false
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
            gravity = Gravity.TOP or Gravity.START
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setTextColor(onSurface)
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            fitsSystemWindows = true
            addView(bar)
            addView(help)
            addView(
                android.widget.ScrollView(this@CustomFilterActivity).apply {
                    isFillViewport = true
                    addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        })
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    private fun save() {
        val text = input.text.toString()
        if (kind == KIND_URLS) {
            prefs.customFilterUrls = text.lineSequence().map { it.trim() }
                .filter { it.startsWith("http://") || it.startsWith("https://") }.toSet()
        } else {
            prefs.customRules = text
        }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_KIND, kind))
        finish()
    }

    companion object {
        const val EXTRA_KIND = "kind"
        const val KIND_RULES = "rules"
        const val KIND_URLS = "urls"

        fun intent(context: Context, kind: String): Intent =
            Intent(context, CustomFilterActivity::class.java).putExtra(EXTRA_KIND, kind)
    }
}
