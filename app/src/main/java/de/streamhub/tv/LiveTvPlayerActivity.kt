package de.streamhub.tv

import android.app.Activity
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
    private val catalog by lazy { LiveTvCatalog(this) }
    private val watch by lazy { WatchStateStore(this) }
    private var historyId = ""
    private var historyKind = "itv"
    private var currentChannelId = ""
    private var directUrl = ""
    private var directTitle = ""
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
        directIsLive = intent.getBooleanExtra("direct_stream_is_live", false)
        allowDirectHttp = intent.getBooleanExtra("direct_allow_http", false)
        historyId = intent.getStringExtra("history_id").orEmpty()
        historyKind = intent.getStringExtra("history_kind").orEmpty()
            .ifBlank { if (directIsLive) "itv" else "vod" }
        val root = Ui.vertical(this).apply { setBackgroundColor(Color.BLACK) }
        val header = Ui.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(8), dp(16), dp(7))
            setBackgroundColor(0xFF10192A.toInt())
        }
        nowPlaying = Ui.text(this, "📺  LIVE TV", 22f, Ui.TEXT, true)
        header.addView(nowPlaying, LinearLayout.LayoutParams(0, dp(52), 1f))
        if (directUrl.isBlank()) {
            header.addView(Ui.button(this, "‹  Sender", true) { switchChannel(-1) },
                Ui.lp(dp(135), dp(49)).apply { rightMargin = dp(8) })
            header.addView(Ui.button(this, "Sender  ›", true) { switchChannel(1) },
                Ui.lp(dp(135), dp(49)).apply { rightMargin = dp(8) })
        }
        header.addView(Ui.button(this, "↻ Neu laden", true) {
            player?.apply { prepare(); playWhenReady = true }
        }, Ui.lp(dp(139), dp(49)).apply { rightMargin = dp(8) })
        header.addView(Ui.button(this, "⚙ Player", true) { showSettings() },
            Ui.lp(dp(110), dp(49)).apply { rightMargin = dp(8) })
        header.addView(Ui.button(this, "✕ Zurück", true) { finish() },
            Ui.lp(dp(135), dp(49)))
        root.addView(header, Ui.lp(-1, dp(70)))

        val container = FrameLayout(this)
        view = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            useController = true
            controllerAutoShow = true
            controllerShowTimeoutMs = 6500
            setShowSubtitleButton(true)
            isFocusable = true
        }
        container.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        status = Ui.text(this, "LIVE · Lade Sender …", 13f, Ui.SOFT).apply {
            setPadding(dp(20), 0, dp(20), 0)
            setBackgroundColor(0xFF10192A.toInt())
        }
        root.addView(status, Ui.lp(-1, dp(41)))
        setContentView(root)
        view.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        channels = catalog.channels()
        if (directUrl.isBlank() && channels.isEmpty()) {
            status.text = "Keine Sender eingerichtet."
            return
        }
        val buffer = preset()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(buffer.min, buffer.max, buffer.startup, buffer.rebuffer)
            .build()
        val instance = ExoPlayer.Builder(this).setLoadControl(loadControl).build()
        player = instance
        view.player = instance
        session = MediaSession.Builder(this, instance).build()
        handler.removeCallbacks(checkpoint)
        handler.postDelayed(checkpoint, 15_000L)
        instance.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                status.text = "Stream nicht abspielbar: " + error.errorCodeName +
                    ". Prüfe die Stream-Adresse oder Rechte."
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        reachedReady = true
                        status.text = if (directUrl.isNotBlank() && !directIsLive)
                            "▶ Video on Demand · " + buffer.label
                        else "● LIVE · " + buffer.label
                    }
                    Player.STATE_BUFFERING -> status.text = "Puffere Medien …"
                    Player.STATE_ENDED -> {
                        persistProgress()
                        status.text = "Wiedergabe beendet"
                    }
                }
            }
        })
        if (directUrl.isNotBlank()) {
            val acceptable = directUrl.startsWith("https://") ||
                (allowDirectHttp && directUrl.startsWith("http://"))
            if (!acceptable || Uri.parse(directUrl).host.isNullOrBlank()) {
                status.text = "Ungültiger oder nicht freigegebener Stream-Link."
                return
            }
            nowPlaying.text = "▶  " + directTitle.ifBlank { "IPTV Stream" }
            playUri(directUrl)
        } else {
            val stream = channels.find { it.id == currentChannelId } ?: channels.first()
            play(stream)
        }
    }

    private fun play(channel: LiveChannel) {
        if (!LiveTvCatalog.validHttpsUrl(channel.url)) {
            status.text = "Ungültige HTTPS-Stream-Adresse."
            return
        }
        currentChannelId = channel.id
        historyId = "m3u:" + channel.id
        historyKind = "itv"
        nowPlaying.text = "●  " + channel.name
        status.text = "Sender wird geladen …"
        playUri(channel.url)
    }

    private fun playUri(url: String) {
        reachedReady = false
        lastCheckpoint = -1L
        val mediaUri = Uri.parse(url)
        val path = mediaUri.path.orEmpty().lowercase(java.util.Locale.ROOT)
        val item = MediaItem.Builder().setUri(mediaUri).apply {
            if (path.endsWith(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
            if (path.endsWith(".mpd")) setMimeType(MimeTypes.APPLICATION_MPD)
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
