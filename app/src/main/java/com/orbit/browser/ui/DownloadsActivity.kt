package com.orbit.browser.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.orbit.browser.R
import com.orbit.browser.browser.ApkInstaller
import com.orbit.browser.downloads.DownloadCenter
import com.orbit.browser.downloads.DownloadItem

/** Orbit's downloads: progress, pause/resume/retry, open or install, delete. */
class DownloadsActivity : AppCompatActivity(), DownloadCenter.Listener {

    private lateinit var list: LinearLayout
    private lateinit var empty: TextView
    private var lastRefresh = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadCenter.init(this)
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = Toolbar(this)
        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (56 * density).toInt()))
        empty = TextView(this).apply {
            setText(R.string.downloads_empty)
            gravity = Gravity.CENTER
            setPadding((24 * density).toInt(), (32 * density).toInt(), (24 * density).toInt(), (32 * density).toInt())
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(
            ScrollView(this).apply {
                addView(LinearLayout(this@DownloadsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(empty)
                    addView(list)
                })
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setTitle(R.string.downloads_title)
        }
        toolbar.setNavigationOnClickListener { finish() }
        handleIntent(intent)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_CLEAR_FINISHED, 0, R.string.downloads_clear_finished)
        menu.add(0, MENU_CLEAR_ALL, 1, R.string.downloads_clear_all)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_CLEAR_FINISHED -> {
            DownloadCenter.clear(finishedOnly = true)
            refresh()
            true
        }
        MENU_CLEAR_ALL -> {
            AlertDialog.Builder(this)
                .setMessage(R.string.downloads_clear_all_confirm)
                .setPositiveButton(R.string.downloads_clear_all) { _, _ ->
                    DownloadCenter.clear(finishedOnly = false)
                    refresh()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A notification was tapped: open that file. */
    private fun handleIntent(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_OPEN, 0L) ?: 0L
        if (id > 0) DownloadCenter.get(id)?.let { open(it) }
    }

    override fun onStart() {
        super.onStart()
        DownloadCenter.addListener(this)
        refresh()
    }

    override fun onStop() {
        DownloadCenter.removeListener(this)
        super.onStop()
    }

    override fun onChanged() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh > 450) refresh()
    }

    override fun onFinished(item: DownloadItem) {
        refresh()
    }

    private fun refresh() {
        lastRefresh = System.currentTimeMillis()
        val items = DownloadCenter.snapshot()
        list.removeAllViews()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, (10 * density).toInt(), pad, (10 * density).toInt())
                isClickable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
            }
            row.addView(TextView(this).apply {
                text = item.fileName
                textSize = 16f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (item.state == DownloadItem.State.RUNNING || item.state == DownloadItem.State.PAUSED ||
                item.state == DownloadItem.State.QUEUED
            ) {
                row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    isIndeterminate = item.total <= 0 && item.state == DownloadItem.State.RUNNING
                    progress = if (item.total > 0) (item.done * 1000 / item.total).toInt() else 0
                })
            }
            row.addView(TextView(this).apply {
                text = describe(item)
                textSize = 12f
                alpha = 0.7f
            })
            val buttons = buttonsFor(item)
            if (buttons != null) row.addView(buttons)
            row.setOnClickListener { open(item) }
            row.setOnLongClickListener {
                confirmDelete(item)
                true
            }
            list.addView(row)
        }
    }

    private fun buttonsFor(item: DownloadItem): LinearLayout? {
        val actions = ArrayList<Pair<Int, () -> Unit>>()
        when (item.state) {
            DownloadItem.State.RUNNING, DownloadItem.State.QUEUED ->
                actions.add(R.string.download_pause to { DownloadCenter.pause(item.id) })
            DownloadItem.State.PAUSED ->
                actions.add(R.string.download_resume to { DownloadCenter.resume(item.id) })
            DownloadItem.State.FAILED ->
                actions.add(R.string.download_retry to { DownloadCenter.resume(item.id) })
            else -> Unit
        }
        if (actions.isEmpty()) return null
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((label, run) in actions) {
                addView(Button(this@DownloadsActivity).apply {
                    setText(label)
                    setOnClickListener { run(); refresh() }
                })
            }
        }
    }

    private fun describe(item: DownloadItem): String = when (item.state) {
        DownloadItem.State.DONE ->
            getString(R.string.download_done) + "  " + Formatter.formatShortFileSize(this, item.total.coerceAtLeast(item.done))
        DownloadItem.State.FAILED -> getString(R.string.download_failed) + ": " + item.error
        DownloadItem.State.PAUSED -> getString(R.string.download_paused) + "  " + sizeLine(item)
        DownloadItem.State.QUEUED -> getString(R.string.download_running)
        DownloadItem.State.RUNNING -> {
            val conn = if (item.segments.size > 1) "  ×" + item.connections else ""
            getString(R.string.download_running) + "  " + sizeLine(item) + conn
        }
    }

    private fun sizeLine(item: DownloadItem): String {
        val done = Formatter.formatShortFileSize(this, item.done)
        if (item.total <= 0) return done
        return done + " / " + Formatter.formatShortFileSize(this, item.total) +
            "  " + (item.done * 100 / item.total) + "%"
    }

    private fun open(item: DownloadItem) {
        if (item.state != DownloadItem.State.DONE) return
        val uri = DownloadCenter.shareUri(item) ?: run {
            Toast.makeText(this, R.string.download_missing, Toast.LENGTH_SHORT).show()
            return
        }
        if (ApkInstaller.isApk(item.mime, item.fileName)) {
            ApkInstaller.install(this, uri)
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, item.mime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.download_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(item: DownloadItem) {
        val labels = arrayOf(getString(R.string.us_delete), getString(R.string.download_delete_file))
        AlertDialog.Builder(this)
            .setTitle(item.fileName)
            .setItems(labels) { _, which ->
                DownloadCenter.remove(item.id, deleteFile = which == 1)
                refresh()
            }
            .show()
    }

    companion object {
        private const val MENU_CLEAR_FINISHED = 1
        private const val MENU_CLEAR_ALL = 2

        const val EXTRA_OPEN = "open_download"
    }
}
