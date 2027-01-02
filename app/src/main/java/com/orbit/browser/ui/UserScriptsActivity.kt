package com.orbit.browser.ui

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.widget.Toolbar
import com.orbit.browser.R
import com.orbit.browser.script.UserScript
import com.orbit.browser.script.UserScripts

/** Installed userscripts: enable, edit, update, delete, install from an address. */
class UserScriptsActivity : AppCompatActivity() {

    private lateinit var manager: UserScripts
    private lateinit var list: LinearLayout
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = UserScripts.get(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = Toolbar(this)
        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        empty = TextView(this).apply {
            setText(R.string.us_empty)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(empty)
            addView(list)
        }
        root.addView(
            ScrollView(this).apply { addView(column) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setTitle(R.string.us_title)
            subtitle = "document-start: " +
                (if (com.orbit.browser.browser.WebViewFactory.Features.documentStartScript) "yes" else "no")
        }
        toolbar.setNavigationOnClickListener { finish() }
        refresh()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, M_URL, 0, R.string.us_from_url)
        menu.add(0, M_NEW, 1, R.string.us_new)
        menu.add(0, M_UPDATE, 2, R.string.us_update_all)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            M_URL -> askUrl()
            M_NEW -> edit(null, TEMPLATE)
            M_UPDATE -> updateAll()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun refresh() {
        list.removeAllViews()
        // Commands the scripts registered on the page that was open.
        val commands = manager.pageCommands
        if (commands.isNotEmpty()) {
            list.addView(TextView(this).apply {
                setText(R.string.us_commands)
                textSize = 12f
                alpha = 0.7f
                setPadding((16 * resources.displayMetrics.density).toInt(), 12, 16, 4)
            })
            for (c in commands) {
                list.addView(TextView(this).apply {
                    text = c.name + "  (" + c.scriptName + ")"
                    textSize = 15f
                    setPadding(
                        (16 * resources.displayMetrics.density).toInt(), 20,
                        (16 * resources.displayMetrics.density).toInt(), 20
                    )
                    isClickable = true
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    setOnClickListener {
                        manager.runPageCommand(c)
                        finish()
                    }
                })
            }
        }
        val scripts = manager.store.list().sortedBy { it.name.lowercase() }
        empty.visibility = if (scripts.isEmpty() && commands.isEmpty()) View.VISIBLE else View.GONE
        val density = resources.displayMetrics.density
        for (s in scripts) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
                isClickable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this).apply {
                text = s.name + if (s.version.isNotEmpty()) "  " + s.version else ""
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(this).apply {
                val st = manager.statusOf(s.id)
                text = if (st.isNotEmpty()) st else s.description.ifEmpty { (s.matches + s.includes).firstOrNull() ?: "*" }
                textSize = 12f
                alpha = 0.7f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val sw = SwitchCompat(this).apply {
                isChecked = s.enabled
                setOnCheckedChangeListener { _, on -> manager.store.setEnabled(s.id, on) }
            }
            row.addView(texts)
            row.addView(sw)
            row.setOnClickListener { actions(s) }
            list.addView(row)
        }
    }

    private fun actions(s: UserScript) {
        val labels = arrayOf(
            getString(R.string.us_edit), getString(R.string.us_check_update), getString(R.string.us_delete)
        )
        AlertDialog.Builder(this).setTitle(s.name).setItems(labels) { _, which ->
            when (which) {
                0 -> edit(s, manager.store.source(s.id).orEmpty())
                1 -> checkUpdate(s)
                else -> AlertDialog.Builder(this)
                    .setMessage(getString(R.string.us_confirm_delete, s.name))
                    .setPositiveButton(R.string.us_delete) { _, _ -> manager.store.remove(s.id); refresh() }
                    .setNegativeButton(R.string.cancel, null).show()
            }
        }.show()
    }

    private fun askUrl() {
        val input = EditText(this).apply {
            hint = getString(R.string.us_url_hint)
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        AlertDialog.Builder(this)
            .setTitle(R.string.us_from_url)
            .setView(LinearLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) })
            .setPositiveButton(R.string.us_install) { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                    UserScriptInstaller.installFromUrl(this, url) { refresh() }
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Full-screen editor. [original] null: a new script. Saving keeps the enabled state of an edited one. */
    private fun edit(original: UserScript?, text: String) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // A view made in code only gets a scroll bar from its theme.
        val themed = android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_Orbit_Editor)
        val input = EditText(themed).apply {
            setText(text)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = null
        }
        val page = ComponentDialog(this, R.style.Theme_Orbit)

        // Cancel and back ask first when something was typed.
        fun close() {
            if (input.text.toString() == text) {
                page.dismiss()
                return
            }
            AlertDialog.Builder(this)
                .setMessage("Discard changes?")
                .setPositiveButton("Discard") { _, _ -> page.dismiss() }
                .setNegativeButton(R.string.cancel, null).show()
        }

        fun save() {
            val source = input.text.toString()
            val parsed = UserScript.parse(source, original?.downloadUrl?.ifEmpty { null })
            if (parsed == null) {
                // The editor stays open, so nothing typed is lost.
                Toast.makeText(this, R.string.us_invalid, Toast.LENGTH_LONG).show()
                return
            }
            page.dismiss()
            manager.pool.execute {
                val failed = manager.install(parsed, source)
                if (failed == null && original != null && original.id != parsed.id) manager.store.remove(original.id)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (failed == null) getString(R.string.us_saved) else getString(R.string.us_dep_failed, failed),
                        Toast.LENGTH_SHORT
                    ).show()
                    refresh()
                }
            }
        }

        fun button(label: Int, action: () -> Unit) =
            Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(label)
                setOnClickListener { action() }
            }

        val bar = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(button(R.string.cancel) { close() })
            addView(TextView(this@UserScriptsActivity).apply {
                this.text = original?.name ?: getString(R.string.us_new)
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button(R.string.save) { save() })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        page.setContentView(root)
        page.onBackPressedDispatcher.addCallback(page) { close() }
        page.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // The keyboard shrinks the editor instead of covering it.
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        page.show()
    }

    private fun checkUpdate(s: UserScript) {
        Toast.makeText(this, R.string.us_updating, Toast.LENGTH_SHORT).show()
        manager.pool.execute {
            val r = manager.update(s)
            runOnUiThread {
                Toast.makeText(
                    this,
                    when {
                        r == null -> getString(R.string.us_fetch_failed)
                        r.isEmpty() -> getString(R.string.us_up_to_date)
                        else -> getString(R.string.us_updated, s.name)
                    },
                    Toast.LENGTH_SHORT
                ).show()
                refresh()
            }
        }
    }

    private fun updateAll() {
        Toast.makeText(this, R.string.us_updating, Toast.LENGTH_SHORT).show()
        manager.pool.execute {
            val count = manager.store.list().count { it.downloadUrl.isNotEmpty() && !manager.update(it).isNullOrEmpty() }
            runOnUiThread {
                Toast.makeText(this, getString(R.string.us_updated_count, count), Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
    }

    private companion object {
        const val M_URL = 1
        const val M_NEW = 2
        const val M_UPDATE = 3
        const val TEMPLATE = "// ==UserScript==\n// @name         New script\n// @namespace    orbit\n" +
            "// @version      0.1\n// @description  \n// @match        https://example.com/*\n" +
            "// @grant        none\n// ==/UserScript==\n\n(function () {\n  'use strict';\n\n})();\n"
    }
}
