package com.orbit.browser.media

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.orbit.browser.R

/**
 * Orbit Player screen. The player itself lives in [PlaybackService]: this screen only shows it.
 * Controller: play/pause, 10 s skip, seek bar, speed / quality / subtitles (gear), fullscreen.
 * Top-right: sleep timer, audio only, repeat. Home / screen off: the sound continues (video track
 * off, media notification). Back / closing the PiP window stops playback, unless audio only.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var view: PlayerView
    private lateinit var bar: LinearLayout
    private lateinit var timerLabel: TextView
    private lateinit var btnTimer: ImageButton
    private lateinit var btnAudio: ImageButton
    private lateinit var btnLoop: ImageButton
    private lateinit var btnQuality: ImageButton
    private lateinit var btnClose: ImageButton
    private var svc: PlaybackService? = null
    private lateinit var holdLayout: HoldSpeedLayout
    private val ui = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            syncButtons()
            ui.postDelayed(this, 1000)
        }
    }

    private val attach: (PlaybackService) -> Unit = { s ->
        svc = s
        view.player = s.player
        s.setVideoEnabled(!s.audioOnly)
        syncButtons()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        view = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            controllerShowTimeoutMs = 3000
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setShowRewindButton(true)
            // One video plays: no next / previous.
            setShowNextButton(false)
            setShowPreviousButton(false)
            setShowSubtitleButton(false)
            setShowFastForwardButton(true)
            setFullscreenButtonClickListener { fullscreen ->
                requestedOrientation =
                    if (fullscreen) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
                bar.visibility = v
                btnClose.visibility = v
            })
        }
        val d = resources.displayMetrics.density
        timerLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding((8 * d).toInt(), 0, (2 * d).toInt(), 0)
        }
        btnQuality = barButton(R.drawable.ic_quality, R.string.player_quality) { pickQuality() }
        btnQuality.visibility = View.GONE
        btnTimer = barButton(R.drawable.ic_timer, R.string.sleep_title) { pickTimer() }
        btnAudio = barButton(R.drawable.ic_audio, R.string.media_audio) {
            svc?.let { it.setAudioOnly(!it.audioOnly) }
            syncButtons()
        }
        btnLoop = barButton(R.drawable.ic_repeat, R.string.player_loop) {
            svc?.player?.let {
                it.repeatMode = if (it.repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
            }
            syncButtons()
        }
        val captions = SubtitleOverlay(view) { svc }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timerLabel)
            addView(captions.button, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
            addView(btnQuality, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
            addView(btnTimer, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
            addView(btnAudio, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
            addView(btnLoop, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
        }
        btnClose = barButton(R.drawable.ic_close, R.string.player_close) { finish() }
        btnClose.alpha = 1f
        val root = HoldSpeedLayout(this) { on -> svc?.speedHold(on) }.also { holdLayout = it }.apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(
                bar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { topMargin = (8 * d).toInt() }
            )
            addView(
                btnClose,
                FrameLayout.LayoutParams((48 * d).toInt(), (48 * d).toInt(), Gravity.TOP or Gravity.START)
                    .apply { topMargin = (8 * d).toInt(); marginStart = (4 * d).toInt() }
            )
        }
        setContentView(root)
        root.exclude = listOf(bar, btnClose)
        root.attachHint()
        WindowInsetsControllerCompat(window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun barButton(icon: Int, desc: Int, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        setBackgroundColor(Color.TRANSPARENT)
        contentDescription = getString(desc)
        alpha = 0.6f
        setOnClickListener { onClick() }
    }

    /** Video sizes (or audio bitrates when playing audio only); the button hides when there is no choice. */
    private fun pickQuality() {
        val s = svc ?: return
        if (isFinishing || isDestroyed) return
        val opts = s.qualityOptions()
        if (opts.size < 2) return
        val audio = s.audioOnly
        val cur = s.currentQuality()
        val labels = opts.map {
            if (audio) getString(R.string.quality_kbps, it.bitrate, it.ext) else "${it.height}p"
        }.toTypedArray()
        val checked = opts.indexOfFirst {
            if (audio) it.bitrate == cur?.bitrate && it.ext == cur?.ext else it.height == cur?.height
        }.coerceAtLeast(0)
        try {
            AlertDialog.Builder(this)
                .setTitle(if (audio) R.string.quality_audio_title else R.string.quality_video_title)
                .setSingleChoiceItems(labels, checked) { d, i ->
                    d.dismiss()
                    s.selectQuality(opts[i])
                    syncButtons()
                }
                .show()
        } catch (_: Throwable) {
        }
    }

    private fun pickTimer() {
        val s = svc ?: return
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90, -1)
        val labels = ArrayList<String>()
        labels.add(getString(R.string.sleep_off))
        for (m in intArrayOf(15, 30, 45, 60, 90)) labels.add(getString(R.string.sleep_minutes, m))
        labels.add(getString(R.string.sleep_end))
        AlertDialog.Builder(this)
            .setTitle(R.string.sleep_title)
            .setItems(labels.toTypedArray()) { _, i ->
                s.setSleepTimer(minutes[i])
                syncButtons()
            }
            .show()
    }

    /** Timer text and the on/off look of the three buttons. Runs every second while the screen is visible. */
    private fun syncButtons() {
        val s = svc
        val left = s?.sleepLeftMs() ?: 0L
        val atEnd = s?.sleepAtEnd == true
        timerLabel.text = when {
            left > 0 -> {
                val t = left / 1000
                if (t >= 3600) String.format("%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
                else String.format("%d:%02d", t / 60, t % 60)
            }
            atEnd -> getString(R.string.sleep_end_short)
            else -> ""
        }
        btnTimer.alpha = if (left > 0 || atEnd) 1f else 0.6f
        btnQuality.visibility = if ((s?.qualityOptions()?.size ?: 0) > 1) View.VISIBLE else View.GONE
        btnAudio.alpha = if (s?.audioOnly == true) 1f else 0.6f
        btnLoop.alpha = if (s?.player?.repeatMode == Player.REPEAT_MODE_ONE) 1f else 0.6f
    }

    override fun onStart() {
        super.onStart()
        PlaybackService.whenReady(attach)
        ui.post(tick)
    }

    override fun onStop() {
        ui.removeCallbacks(tick)
        holdLayout.endHold()
        PlaybackService.cancelWaiting(attach)
        view.player = null
        // Still playing in the background: the video track is switched off, the sound goes on.
        svc?.setVideoEnabled(false)
        svc = null
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) {
            PlaybackService.instance?.let { if (!it.audioOnly) it.stopPlayback() }
        }
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (svc?.player?.isPlaying == true) enterPip()
    }

    private fun enterPip() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        val vs = svc?.player?.videoSize
        val ratio = if (vs != null && vs.width > 0 && vs.height > 0) {
            (vs.width.toFloat() / vs.height).coerceIn(0.42f, 2.39f)
        } else 16f / 9f
        runCatching {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000)).build()
            )
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        view.useController = !isInPictureInPictureMode
        bar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        btnClose.visibility = bar.visibility
    }
}

/**
 * Press and hold on the picture (not on the buttons or the seek bar): [onHold] true after 400 ms, false when the
 * finger lifts. The release is not passed on, so it does not also toggle the controls.
 */
private class HoldSpeedLayout(context: Context, private val onHold: (Boolean) -> Unit) : FrameLayout(context) {
    var exclude: List<View> = emptyList()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downY = 0f
    private var holding = false

    private val hint = TextView(context).apply {
        text = "2× ▶▶"
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        val d = resources.displayMetrics.density
        setPadding((14 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 20 * d
            setColor(0x99000000.toInt())
        }
        visibility = View.GONE
    }

    private val start = Runnable {
        holding = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        hint.visibility = View.VISIBLE
        onHold(true)
        // Whatever was being touched must not take the release for a tap.
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, downX, downY, 0)
        superDispatch(cancel)
        cancel.recycle()
    }

    private fun superDispatch(e: MotionEvent) = super.dispatchTouchEvent(e)

    /** Added last so it sits above the video. */
    fun attachHint() {
        val d = resources.displayMetrics.density
        addView(hint, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = (56 * d).toInt() })
    }

    fun endHold() {
        handler.removeCallbacks(start)
        if (!holding) return
        holding = false
        hint.visibility = View.GONE
        onHold(false)
    }

    private fun inExcluded(x: Float, y: Float): Boolean {
        if (y > height * 0.78f) return true // the seek bar and the buttons under it
        val r = Rect()
        return exclude.any { it.visibility == View.VISIBLE && run { it.getHitRect(r); r.contains(x.toInt(), y.toInt()) } }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                handler.removeCallbacks(start)
                if (!inExcluded(ev.x, ev.y)) handler.postDelayed(start, 400L)
            }
            MotionEvent.ACTION_MOVE ->
                if (!holding && (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop)) handler.removeCallbacks(start)
            MotionEvent.ACTION_POINTER_DOWN -> handler.removeCallbacks(start)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(start)
                if (holding) {
                    endHold()
                    return true
                }
            }
        }
        return if (holding) true else super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        endHold()
        super.onDetachedFromWindow()
    }
}
