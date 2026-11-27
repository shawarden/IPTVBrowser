package com.example.iptvbrowser

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen playback. OK shows/hides the channel banner with its programme guide;
 * Up/Down (or channel +/-) switch channel within the list the user was browsing.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var overlay: View
    private lateinit var infoTitle: TextView
    private lateinit var infoBody: TextView
    private lateinit var statusText: TextView

    private var index = 0
    private var triedHls = false
    private var infoJob: Job? = null
    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Repo.queue.isEmpty()) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        overlay = findViewById(R.id.overlay)
        infoTitle = findViewById(R.id.infoTitle)
        infoBody = findViewById(R.id.infoBody)
        statusText = findViewById(R.id.status)
        index = Repo.queueIndex.coerceIn(0, Repo.queue.lastIndex)
    }

    override fun onStart() {
        super.onStart()
        if (Repo.queue.isEmpty()) return
        val p = ExoPlayer.Builder(this).build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> showStatus("Buffering…")
                    Player.STATE_READY -> statusText.visibility = View.GONE
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Streams without a recognisable extension are tried once more as HLS.
                if (!triedHls && error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
                    play(index, hls = true)
                    return
                }
                showStatus("Can't play this stream (${error.errorCodeName}).\nUp/Down: change channel")
            }
        })
        playerView.player = p
        player = p
        play(index)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(hideOverlay)
        playerView.player = null
        player?.release()
        player = null
    }

    private fun play(i: Int, hls: Boolean = false) {
        val p = player ?: return
        val queue = Repo.queue
        if (queue.isEmpty()) return
        index = ((i % queue.size) + queue.size) % queue.size
        Repo.queueIndex = index
        triedHls = hls
        val ch = queue[index]

        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent(ch.userAgent ?: Net.UA)
        ch.referrer?.let { http.setDefaultRequestProperties(mapOf("Referer" to it)) }

        val item = MediaItem.Builder()
            .setUri(ch.url)
            .apply { if (hls) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .build()
        val source = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)).createMediaSource(item)
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        showStatus("Loading ${ch.name}…")
        showInfo(autoHideMs = 6_000)
    }

    private fun showStatus(msg: String) {
        statusText.text = msg
        statusText.visibility = View.VISIBLE
    }

    private fun showInfo(autoHideMs: Long) {
        val queue = Repo.queue
        val ch = queue.getOrNull(index) ?: return
        infoTitle.text = "${index + 1}/${queue.size}   ${ch.name}"
        infoBody.text = "Loading guide…"
        overlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideOverlay)
        if (autoHideMs > 0) handler.postDelayed(hideOverlay, autoHideMs)

        infoJob?.cancel()
        infoJob = lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val list = withContext(Dispatchers.IO) {
                Repo.epg.forChannel(ch.epgKey, now, now + 12 * 3_600_000L)
            }.take(6)
            infoBody.text = if (list.isEmpty()) {
                if (Repo.epg.count() == 0 && !Repo.hasGuideSource()) "No programme guide configured (Settings)"
                else "No guide data for this channel"
            } else {
                list.joinToString("\n") { p ->
                    (if (p.start <= now) "NOW   " else "") +
                        Fmt.time(this@PlayerActivity, p.start) + "–" + Fmt.time(this@PlayerActivity, p.stop) +
                        "   " + p.title
                }
            }
        }
    }

    private fun toggleInfo() {
        if (overlay.visibility == View.VISIBLE) {
            handler.removeCallbacks(hideOverlay)
            overlay.visibility = View.GONE
        } else {
            showInfo(autoHideMs = 12_000)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_MENU -> {
                if (event.repeatCount == 0) toggleInfo()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> {
                play(index + 1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                play(index - 1)
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (overlay.visibility == View.VISIBLE) {
                    handler.removeCallbacks(hideOverlay)
                    overlay.visibility = View.GONE
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
