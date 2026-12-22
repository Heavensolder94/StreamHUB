package de.streamhub.tv

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.session.MediaSession
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.text.TextUtils
import android.graphics.drawable.GradientDrawable
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.ui.PlayerView
import android.net.Uri

/** Native Android TV player. No Kodi or xVAULT runtime is used here. */
@UnstableApi
class LiveTvPlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var reachedReady = false
    private var lastCheckpoint = -1L
    private val handler = Handler(Looper.getMainLooper())
    private val playerPrefs by lazy { getSharedPreferences("streamhub_player_settings_v32", MODE_PRIVATE) }
    private val checkpoint = object : Runnable {
        override fun run() {
            if (player != null) {
                persistProgress()
                handler.postDelayed(this, 15_000L)
            }
        }
    }
    private enum class BufferPreset(val label: String, val min: Int, val max: Int, val startup: Int, val rebuffer: Int) {
        LOW_LATENCY("Schneller Start", 5_000, 20_000, 1_000, 2_000),
        BALANCED("Ausgewogen", 15_000, 60_000, 2_500, 5_000),
        STABLE("Stabile Verbindung", 30_000, 90_000, 3_000, 8_000)
    }
    private fun preset(): BufferPreset = BufferPreset.entries.firstOrNull {
        it.name == playerPrefs.getString("buffer", BufferPreset.BALANCED.name)
    } ?: BufferPreset.BALANCED
    private lateinit var view: PlayerView
    private lateinit var nowPlaying: TextView
    private lateinit var status: TextView
    private lateinit var chrome: LinearLayout
    private var keepStatusVisible = true
    private var controlsVisible = true
    private var revealKey = KeyEvent.KEYCODE_UNKNOWN
    private lateinit var playerSettingsButton: TextView
    private val catalog by lazy { LiveTvCatalog(this) }
    private val watch by lazy { WatchStateStore(this) }
    private var historyId = ""
    private var historyKind = "itv"
    private var currentChannelId = ""
    private var directUrl = ""
    private var directTitle = ""
    private var directMime: String? = null
    private var directIsLive = false
    private var allowDirectHttp = false
    private var channels: List<LiveChannel> = emptyList()
    private fun dp(n: Int) = (resources.displayMetrics.density * n + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        currentChannelId = intent.getStringExtra("channel_id").orEmpty()
        directUrl = intent.getStringExtra("direct_stream_url").orEmpty()
        directTitle = intent.getStringExtra("direct_stream_title").orEmpty()
        directMime = PortalFeedPolicy.videoMime(intent.getStringExtra("direct_stream_mime").orEmpty())
        directIsLive = intent.getBooleanExtra("direct_stream_is_live", false)
        allowDirectHttp = intent.getBooleanExtra("direct_allow_http", false)
        historyId = intent.getStringExtra("history_id").orEmpty()
        historyKind = intent.getStringExtra("history_kind").orEmpty()
            .ifBlank { if (directIsLive) "itv" else "vod" }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        view = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            useController = true
            controllerAutoShow = true
            controllerShowTimeoutMs = 6500
            setShowSubtitleButton(true)
            isFocusable = true
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))

        // Floating title and tools above the video; no permanent bars crop the picture.
        chrome = Ui.vertical(this).apply {
            setPadding(dp(20), dp(10), dp(20), dp(18))
            background = Ui.gradient(this@LiveTvPlayerActivity,
                intArrayOf(0xF0000000.toInt(), 0xD0000000.toInt(), 0x00000000),
                0f, GradientDrawable.Orientation.TOP_BOTTOM)
            clipChildren = false
        }
        val header = Ui.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        nowPlaying = Ui.text(this, "StreamHUB", 23f, Ui.TEXT, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(nowPlaying, LinearLayout.LayoutParams(0, dp(44), 1f))
        val close = Ui.button(this, "✕ Zurück", true) { finish() }.apply {
            id = View.generateViewId()
        }
        val settings = Ui.button(this, "⚙ Player", true) { showSettings() }.apply {
            id = View.generateViewId()
        }
        playerSettingsButton = settings
        header.addView(settings, Ui.lp(dp(106), dp(42)).apply { rightMargin = dp(8) })
        header.addView(close, Ui.lp(dp(98), dp(42)))
        chrome.addView(header, Ui.lp(-1, dp(52)))
        val tools = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        if (directUrl.isBlank()) {
            tools.addView(Ui.button(this, "‹ Sender", true) { switchChannel(-1) },
                Ui.lp(dp(112), dp(40)).apply { rightMargin = dp(8) })
            tools.addView(Ui.button(this, "Sender ›", true) { switchChannel(1) },
                Ui.lp(dp(112), dp(40)).apply { rightMargin = dp(8) })
        }
        tools.addView(Ui.button(this, "↻ Neu laden", true) {
            player?.apply { prepare(); playWhenReady = true }
        }, Ui.lp(dp(120), dp(40)))
        chrome.addView(tools, Ui.lp(-1, dp(46)))
        root.addView(chrome, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        status = Ui.text(this, "Medien werden geladen …", 13f, Ui.TEXT).apply {
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = Ui.bg(0xD9151D26.toInt(), 9f, context = this@LiveTvPlayerActivity)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(20)
            rightMargin = dp(20)
            topMargin = dp(114)
        })
        setContentView(root)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            controlsVisible = visibility == View.VISIBLE
            // Return focus to the video when the floating tools time out.
            if (!controlsVisible && chrome.hasFocus()) view.requestFocus()
            updateChrome()
        })
        view.requestFocus()
        view.showController()
    }

    private fun updateChrome() {
        chrome.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        status.visibility = if (controlsVisible || keepStatusVisible) View.VISIBLE else View.GONE
    }

    private fun playerStatus(message: String, persistent: Boolean = true) {
        keepStatusVisible = persistent
        status.text = message
        updateChrome()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (revealKey != KeyEvent.KEYCODE_UNKNOWN && event.keyCode == revealKey) {
            if (event.action == KeyEvent.ACTION_UP) revealKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            view.showController()
            showSettings()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && !controlsVisible &&
            event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_ENTER)) {
            view.showController()
            revealKey = event.keyCode
            // The first remote press reveals controls, rather than activating a hidden button.
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            !chrome.hasFocus() && (currentFocus === view || currentFocus?.focusSearch(View.FOCUS_UP) == null)) {
            view.showController()
            if (playerSettingsButton.requestFocus()) return true
        }
        // Refresh the timeout during remote interaction with the floating tools.
        if (event.action == KeyEvent.ACTION_DOWN && chrome.hasFocus()) view.showController()
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        channels = catalog.channels()
        if (directUrl.isBlank() && channels.isEmpty()) {
            playerStatus("Keine Sender eingerichtet.")
            return
        }
        val buffer = preset()
        val lowRam = (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
        val maxBuffer = if (lowRam) minOf(buffer.max, 30_000) else buffer.max
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minOf(buffer.min,maxBuffer), maxBuffer, buffer.startup, buffer.rebuffer)
            .apply { if (lowRam) setTargetBufferBytes(24 * 1024 * 1024) }
            .build()
        val instance = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        player = instance
        view.player = instance
        session = MediaSession.Builder(this, instance).build()
        handler.removeCallbacks(checkpoint)
        handler.postDelayed(checkpoint, 15_000L)
        instance.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                playerStatus("Stream nicht abspielbar: " + error.errorCodeName +
                    ". Prüfe die Stream-Adresse oder Rechte.")
                view.showController()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        reachedReady = true
                        playerStatus(if (directUrl.isNotBlank() && !directIsLive)
                            "Video on Demand · " + buffer.label
                        else "● LIVE · " + buffer.label, persistent = false)
                    }
                    Player.STATE_BUFFERING -> playerStatus("Puffere Medien …")
                    Player.STATE_ENDED -> {
                        persistProgress()
                        playerStatus("Wiedergabe beendet")
                        view.showController()
                    }
                }
            }
        })
        if (directUrl.isNotBlank()) {
            val acceptable = directUrl.startsWith("https://") ||
                (allowDirectHttp && directUrl.startsWith("http://"))
            if (!acceptable || Uri.parse(directUrl).host.isNullOrBlank()) {
                playerStatus("Ungültiger oder nicht freigegebener Stream-Link.")
                return
            }
            nowPlaying.text = "▶  " + directTitle.ifBlank { "IPTV Stream" }
            playUri(directUrl)
        } else {
            val stream = if (currentChannelId.isBlank()) channels.firstOrNull() else channels.find { it.id == currentChannelId }
            if (stream == null) playerStatus("Der ausgewählte Sender ist nicht mehr in der Liste.") else play(stream)
        }
    }

    private fun play(channel: LiveChannel) {
        if (!LiveTvCatalog.validHttpsUrl(channel.url)) {
            playerStatus("Ungültige HTTPS-Stream-Adresse.")
            return
        }
        currentChannelId = channel.id
        historyId = "m3u:" + channel.id
        historyKind = "itv"
        nowPlaying.text = "●  " + channel.name
        playerStatus("Sender wird geladen …")
        playUri(channel.url)
    }

    private fun playUri(url: String) {
        reachedReady = false
        lastCheckpoint = -1L
        playerStatus("Medien werden geladen …")
        val mediaUri = Uri.parse(url)
        val path = mediaUri.path.orEmpty().lowercase(java.util.Locale.ROOT)
        val item = MediaItem.Builder().setUri(mediaUri).apply {
            val mime = if (url == directUrl) directMime else null
            when {
                path.endsWith(".m3u8") || mime == "application/x-mpegURL" -> setMimeType(MimeTypes.APPLICATION_M3U8)
                path.endsWith(".mpd") || mime == "application/dash+xml" -> setMimeType(MimeTypes.APPLICATION_MPD)
                mime != null -> setMimeType(mime)
            }
        }.build()
        player?.apply {
            setMediaItem(item)
            if (!directIsLive && directUrl.isNotBlank() && historyId.isNotBlank()) {
                val progress = watch.get(historyId)?.positionMs ?: 0L
                val resume = PlaybackProgressPolicy.resumePosition(progress)
                if (resume > 0L) seekTo(resume)
            }
            prepare()
            playWhenReady = true
        }
    }

    private fun switchChannel(change: Int) {
        if (directUrl.isNotBlank() || channels.isEmpty()) return
        persistProgress()
        val idx = channels.indexOfFirst { it.id == currentChannelId }.coerceAtLeast(0)
        val next = (idx + change + channels.size) % channels.size
        play(channels[next])
    }

    private fun showSettings() {
        AlertDialog.Builder(this).setTitle("Player-Einstellungen")
            .setItems(arrayOf("Pufferprofil · " + preset().label, "Tonspur wählen",
                "Untertitel wählen", "Wiedergabegeschwindigkeit", "Von vorne starten")) { _, which ->
                when (which) {
                    0 -> chooseBuffer()
                    1 -> chooseTracks(C.TRACK_TYPE_AUDIO)
                    2 -> chooseTracks(C.TRACK_TYPE_TEXT)
                    3 -> chooseSpeed()
                    4 -> {
                        if (!directIsLive && directUrl.isNotBlank()) {
                            player?.seekTo(0L)
                            lastCheckpoint = -1L
                        } else Toast.makeText(this, "Bei Live TV nicht möglich.", Toast.LENGTH_SHORT).show()
                    }
                }
            }.setNegativeButton("Zurück", null).show()
    }

    private fun chooseBuffer() {
        val options = BufferPreset.entries
        AlertDialog.Builder(this).setTitle("Pufferprofil")
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), options.indexOf(preset())) { dialog, n ->
                playerPrefs.edit().putString("buffer", options[n].name).apply()
                Toast.makeText(this, "Gilt ab dem nächsten Player-Start.", Toast.LENGTH_LONG).show()
                dialog.dismiss()
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun chooseSpeed() {
        val instance = player ?: return
        if (directIsLive || directUrl.isBlank()) {
            Toast.makeText(this, "Nur bei Video on Demand verfügbar.", Toast.LENGTH_SHORT).show()
            return
        }
        val rates = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        AlertDialog.Builder(this).setTitle("Geschwindigkeit")
            .setSingleChoiceItems(rates.map { "${it}×" }.toTypedArray(),
                rates.indexOfFirst { it == instance.playbackParameters.speed }) { dialog, n ->
                if (player === instance) instance.setPlaybackSpeed(rates[n])
                dialog.dismiss()
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun chooseTracks(type: Int) {
        val instance = player ?: return
        val tracks = instance.currentTracks.groups.filter { it.type == type }
        val labels = mutableListOf("Automatisch")
        val overrides = mutableListOf<TrackSelectionOverride?>(null)
        if (type == C.TRACK_TYPE_TEXT) {
            labels.add("Aus")
            overrides.add(null)
        }
        for (group in tracks) {
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index)) continue
                val format = group.getTrackFormat(index)
                val label = listOfNotNull(format.label, format.language)
                    .filter { it.isNotBlank() }.distinct().joinToString(" · ")
                    .ifBlank { "Spur " + labels.size }
                labels.add(if (group.isTrackSelected(index)) "✓ $label" else label)
                overrides.add(TrackSelectionOverride(group.mediaTrackGroup, index))
            }
        }
        AlertDialog.Builder(this).setTitle(if (type == C.TRACK_TYPE_AUDIO) "Tonspur" else "Untertitel")
            .setItems(labels.toTypedArray()) { _, n ->
                if (player !== instance) return@setItems
                val builder = instance.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(type)
                    .setTrackTypeDisabled(type, type == C.TRACK_TYPE_TEXT && n == 1)
                overrides[n]?.let { builder.addOverride(it) }
                instance.trackSelectionParameters = builder.build()
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun persistProgress() {
        val instance = player ?: return
        // Do not wipe a saved position if a connection failed before playback.
        if (!reachedReady || historyId.isBlank()) return
        val vod = directUrl.isNotBlank() && !directIsLive
        val position = if (vod) instance.currentPosition.coerceAtLeast(0L) else 0L
        val duration = if (vod) instance.duration.coerceAtLeast(0L) else 0L
        if (!PlaybackProgressPolicy.shouldCheckpoint(lastCheckpoint, position,
                instance.playbackState == Player.STATE_ENDED)) return
        watch.record(historyId,
            if (directUrl.isNotBlank()) directTitle.ifBlank { "IPTV" }
            else channels.firstOrNull { it.id == currentChannelId }?.name.orEmpty(),
            historyKind, position, duration)
        lastCheckpoint = position
    }

    override fun onStop() {
        handler.removeCallbacks(checkpoint)
        persistProgress()
        session?.release()
        session = null
        view.player = null
        player?.release()
        player = null
        super.onStop()
    }
}
