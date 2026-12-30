package com.orbit.browser.media

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.orbit.browser.newpipe.DownloaderImpl
import okhttp3.Request

/**
 * The CC button and caption drawing. Captions are fetched and timed here, outside the player,
 * so a bad or refused caption file can never stop the video.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class SubtitleOverlay(private val view: PlayerView, private val service: () -> PlaybackService?) {

    val button = TextView(view.context).apply {
        text = "CC"
        setTextColor(Color.WHITE)
        textSize = 15f
        gravity = Gravity.CENTER
        visibility = View.GONE
        alpha = 0.6f
        setOnClickListener { choose() }
    }

    private var lines: List<SubtitleParser.Line> = emptyList()
    private var key: String? = null
    private var shown: String? = null
    private var request = 0

    private val tick = object : Runnable {
        override fun run() {
            update()
            view.postDelayed(this, 200)
        }
    }

    init {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                view.post(tick)
            }

            override fun onViewDetachedFromWindow(v: View) {
                view.removeCallbacks(tick)
            }
        })
    }

    private fun tracks() = service()?.subtitles.orEmpty().filter { it.mime != "application/ttml+xml" }

    private fun update() {
        val s = service() ?: return
        if (s.playingKey != key) {
            key = s.playingKey
            clear()
        }
        button.visibility = if (tracks().isEmpty()) View.GONE else View.VISIBLE
        if (lines.isEmpty()) return
        val text = SubtitleParser.at(lines, s.player.currentPosition)
        shown = text
        view.subtitleView?.setCues(if (text == null) emptyList() else listOf(Cue.Builder().setText(text).build()))
    }

    private fun clear() {
        request++
        lines = emptyList()
        button.alpha = 0.6f
        if (shown != null) view.subtitleView?.setCues(emptyList())
        shown = null
    }

    private fun choose() {
        val list = tracks()
        val names = arrayOf("Off") + list.map { it.label }.toTypedArray()
        AlertDialog.Builder(view.context)
            .setItems(names) { _, i ->
                clear()
                if (i > 0) load(list[i - 1])
            }
            .show()
    }

    private fun load(sub: StreamResolver.Subtitle) {
        val mine = request
        Thread {
            var error = ""
            val parsed = try {
                val req = Request.Builder().url(sub.url).header("User-Agent", DownloaderImpl.USER_AGENT).build()
                DownloaderImpl.getInstance().client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error = "HTTP ${resp.code}"
                    SubtitleParser.parse(resp.body?.string().orEmpty())
                }
            } catch (e: Exception) {
                error = e.message.orEmpty()
                emptyList<SubtitleParser.Line>()
            }
            view.post {
                if (mine != request) return@post
                if (parsed.isEmpty() || error.isNotEmpty()) {
                    val why = error.ifEmpty { "empty reply" }
                    Toast.makeText(view.context, "Subtitle unavailable: $why", Toast.LENGTH_LONG).show()
                } else {
                    lines = parsed
                    button.alpha = 1f
                }
            }
        }.start()
    }
}
