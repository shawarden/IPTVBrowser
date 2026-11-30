package com.example.iptvbrowser

import android.os.Bundle
import java.util.Locale
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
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
    private lateinit var infoTracks: TextView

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
        infoTracks = findViewById(R.id.infoTracks)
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

            override fun onTracksChanged(tracks: Tracks) {
                updateTrackInfo()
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
        applySavedTrackChoices(p)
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

    // ------------------------------------------------------------------ subtitles and audio tracks

    /** Re-applies the subtitle / audio choices made earlier, so they carry over to other channels. */
    private fun applySavedTrackChoices(p: ExoPlayer) {
        val b = p.trackSelectionParameters.buildUpon()
        when (val sub = Repo.prefs.subtitleLang) {
            "" -> {}
            "off" -> b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else -> b.setPreferredTextLanguage(sub).setSelectUndeterminedTextLanguage(true)
        }
        Repo.prefs.audioLang.takeIf { it.isNotEmpty() }?.let { b.setPreferredAudioLanguage(it) }
        p.trackSelectionParameters = b.build()
    }

    private class TrackOption(val label: String, val group: Tracks.Group?, val index: Int, val selected: Boolean)

    private fun trackLabel(f: Format, n: Int, audio: Boolean): String {
        val lang = f.language?.takeIf { it.isNotBlank() && it != "und" }
            ?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.getDefault()).ifBlank { it } }
        val name = f.label?.takeIf { it.isNotBlank() } ?: lang ?: (if (audio) "Audio $n" else "Subtitles $n")
        val extra = ArrayList<String>()
        when (f.sampleMimeType) {
            MimeTypes.APPLICATION_CEA608 -> extra.add("CEA-608 captions")
            MimeTypes.APPLICATION_CEA708 -> extra.add("CEA-708 captions")
            MimeTypes.APPLICATION_DVBSUBS -> extra.add("DVB")
            MimeTypes.TEXT_VTT -> extra.add("WebVTT")
        }
        if (audio && f.channelCount > 0) extra.add(if (f.channelCount == 2) "stereo" else "${f.channelCount} ch")
        if (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0) extra.add("forced")
        return if (extra.isEmpty()) name else name + "  ·  " + extra.joinToString(", ")
    }

    private fun trackOptions(type: Int): List<TrackOption> {
        val p = player ?: return emptyList()
        val audio = type == C.TRACK_TYPE_AUDIO
        val out = ArrayList<TrackOption>()
        var n = 0
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                n++
                out.add(TrackOption(trackLabel(g.getTrackFormat(i), n, audio), g, i, g.isTrackSelected(i)))
            }
        }
        return out
    }

    /** One line in the banner: whether this stream has subtitles and whether one is showing. */
    private fun updateTrackInfo() {
        val subs = trackOptions(C.TRACK_TYPE_TEXT)
        val on = subs.firstOrNull { it.selected }
        infoTracks.text = when {
            subs.isEmpty() -> "Subtitles: none in this stream"
            on != null -> "Subtitles: ${on.label}"
            else -> "Subtitles: off (${subs.size} available, press ← or →)"
        }
    }

    /** Lists the stream's subtitle (or audio) tracks; the other kind is one button away. */
    private fun showTrackMenu(type: Int) {
        val player = player ?: return
        val subtitles = type == C.TRACK_TYPE_TEXT
        val options = trackOptions(type)
        val offSelected = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) ||
            options.none { it.selected }

        val labels = ArrayList<String>()
        if (subtitles) labels.add("Off")
        options.forEach { labels.add(it.label) }
        val checked = when {
            subtitles && offSelected -> 0
            else -> (options.indexOfFirst { it.selected }.takeIf { it >= 0 } ?: -1) + (if (subtitles) 1 else 0)
        }

        val b = AlertDialog.Builder(this).setTitle(if (subtitles) "Subtitles" else "Audio track")
        if (options.isEmpty()) {
            b.setMessage(if (subtitles) "This stream has no subtitles." else "This stream has only one audio track.")
        } else {
            b.setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val opt = if (subtitles) options.getOrNull(which - 1) else options.getOrNull(which)
                applyTrack(type, opt)
                dialog.dismiss()
            }
        }
        b.setNeutralButton(if (subtitles) "Audio…" else "Subtitles…") { _, _ ->
            showTrackMenu(if (subtitles) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT)
        }
        b.setNegativeButton("Close", null)
        b.show()
    }

    /** Switches to [opt] (null = subtitles off) and remembers the choice for other channels. */
    private fun applyTrack(type: Int, opt: TrackOption?) {
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon()
        val lang = opt?.group?.getTrackFormat(opt.index)?.language?.takeIf { it.isNotBlank() && it != "und" }
        if (opt == null) {
            b.clearOverridesOfType(type).setTrackTypeDisabled(type, true)
            Repo.prefs.subtitleLang = "off"
        } else {
            b.setTrackTypeDisabled(type, false)
                .setOverrideForType(TrackSelectionOverride(opt.group!!.mediaTrackGroup, opt.index))
            if (type == C.TRACK_TYPE_TEXT) {
                if (lang != null) b.setPreferredTextLanguage(lang)
                Repo.prefs.subtitleLang = lang ?: ""
            } else {
                if (lang != null) b.setPreferredAudioLanguage(lang)
                Repo.prefs.audioLang = lang ?: ""
            }
        }
        p.trackSelectionParameters = b.build()
        updateTrackInfo()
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
        updateTrackInfo()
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
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CAPTIONS -> {
                if (event.repeatCount == 0) showTrackMenu(C.TRACK_TYPE_TEXT)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> {
                if (event.repeatCount == 0) showTrackMenu(C.TRACK_TYPE_AUDIO)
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
