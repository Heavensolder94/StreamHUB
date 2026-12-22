package de.streamhub.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * StreamHUB V2.9 native-first home.
 * Browsing and source picking are Android TV-native; provider WebViews remain optional.
 * TMDB metadata is separate from confirmed provider playback eligibility.
 */
class NativeHubActivity : Activity() {
    private enum class Page(val title: String) {
        HOME("Deine Streamingwelt"), MOVIES("Filme"), SERIES("Serien"),
        ANIME("Anime"), LIVE("Live TV"), SEARCH("Suche"),
        WATCHLIST("Meine Liste"), RECENT("Weiterschauen"), SOURCES("Meine Quellen"), WEB("Webquellen")
    }
    private val tmdb by lazy { TmdbClient(this) }
    private val watch by lazy { WatchStateStore(this) }
    private val directSources by lazy { DirectTitleSourceStore(this) }
    private val sites by lazy { SiteStore(this) }
    private val covers by lazy { WebsiteCovers(this) }
    private val io = Executors.newSingleThreadExecutor()
    private val resolving = AtomicBoolean(false)
    private var page = Page.HOME
    private var currentTitle: CatalogTitle? = null
    private var nativeDetailVisible = false
    private var sourcePickerVisible = false
    private var currentNative: NativeMediaSource? = null
    private val updater by lazy { GithubUpdateManager(this) }
    private var generation = 0
    private var searchText = ""
    private var snapshot: NativeCatalogSnapshot? = null
    private var waitingSources = false
    private var catalogRequestId = 0
    private var limit = 48
    private lateinit var content: LinearLayout
    private lateinit var heading: TextView
    private lateinit var focusLabel: TextView
    private var feedItems = emptyList<PublicFeedEntry>()
    /** Return to the same movie after closing a detail screen with the Back key. */
    private var returnFocusTag: String? = null
    private var detailPrimaryAction: View? = null
    private fun dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN)
        showPage(Page.HOME)
        updater.check(manual = false)
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized) {
            reloadIndex(false)
            loadFeeds(false)
        }
    }

    private fun loadFeeds(force: Boolean) {
        PublicFeedAdapter.refresh(this, force) { entries, _ ->
            if (isDestroyed || isFinishing) return@refresh
            if (feedItems != entries) {
                feedItems = entries
                if (sourcePickerVisible) return@refresh
                if (currentTitle == null && currentNative == null) {
                    rememberFocusedCard()
                    showPage(page)
                } else if (currentTitle != null) showDetail(currentTitle!!)
                else currentNative?.let { showNativeDetail(it) }
            }
        }
    }

    private fun reloadIndex(force: Boolean) {
        if (waitingSources && force) return
        val requestId = ++catalogRequestId
        waitingSources = true
        NativeSourceIndex.refresh(this, force) { result ->
            if (isDestroyed || isFinishing || requestId != catalogRequestId) return@refresh
            waitingSources = false
            snapshot = result
            when {
                sourcePickerVisible -> Unit // Picker keeps control until Back.
                currentTitle != null -> showDetail(currentTitle!!)
                currentNative != null -> showNativeDetail(currentNative!!)
                else -> {
                    rememberFocusedCard()
                    showPage(page)
                }
            }
        }
    }

    private fun rememberFocusedCard() {
        val identifier = currentFocus?.tag as? String ?: return
        if (identifier.startsWith("tmdb:") || identifier.startsWith("native:")) {
            returnFocusTag = identifier
        }
    }

    private fun showPage(next: Page, keepLimit: Boolean = false) {
        if (next != page) returnFocusTag = null
        page = next
        currentTitle = null
        currentNative = null
        nativeDetailVisible = false
        sourcePickerVisible = false
        detailPrimaryAction = null
        generation++
        if (!keepLimit) limit = if (next == Page.LIVE) 80 else 48
        shell()
        when (page) {
            Page.HOME -> home()
            Page.MOVIES -> discovery("vod")
            Page.SERIES -> discovery("series")
            Page.ANIME -> discovery("anime")
            Page.LIVE -> liveTv()
            Page.SEARCH -> search()
            Page.WATCHLIST -> saved(true)
            Page.RECENT -> saved(false)
            Page.SOURCES -> sourceDashboard()
            Page.WEB -> websites()
        }
        restoreCardFocus()
    }

    private fun restoreCardFocus() {
        val tag = returnFocusTag ?: return
        content.findViewWithTag<View>(tag)?.let { target ->
            returnFocusTag = null
            target.post {
                if (!isFinishing && !isDestroyed && target.isAttachedToWindow) {
                    target.requestFocus()
                }
            }
        }
    }

    private fun focusDetailAction(view: View) {
        detailPrimaryAction = view
        view.post {
            if (!isFinishing && !isDestroyed && view === detailPrimaryAction &&
                view.isAttachedToWindow) {
                view.requestFocus()
            }
        }
    }

    private fun shell() {
        val root = Ui.horizontal(this).apply { setBackgroundColor(Ui.BG) }
        setContentView(root)
        val side = Ui.vertical(this).apply {
            setPadding(dp(14), dp(21), dp(14), dp(16))
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xFF14263D.toInt(), 0xFF090E19.toInt()), 0f)
        }
        root.addView(side, Ui.lp(dp(207), -1))
        side.addView(Ui.text(this, "▶ STREAMHUB", 21f, Ui.TEXT, true),
            Ui.lp(-1, dp(49)))
        side.addView(Ui.text(this, "PREMIUM · V3.2", 10f, Ui.FOCUS, true),
            Ui.lp(-1, dp(42)))
        val menu = ScrollView(this).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
        }
        val items = Ui.vertical(this)
        menu.addView(items)
        side.addView(menu, LinearLayout.LayoutParams(-1, 0, 1f))
        val labels = listOf(
            Page.HOME to "⌂  Startseite",
            Page.MOVIES to "▣  Filme",
            Page.SERIES to "▤  Serien",
            Page.ANIME to "✦  Anime",
            Page.LIVE to "📺  Live TV",
            Page.SEARCH to "⌕  Suche",
            Page.WATCHLIST to "♥  Meine Liste",
            Page.RECENT to "↺  Weiterschauen",
            Page.SOURCES to "◉  Meine Quellen",
            Page.WEB to "↗  Webseiten"
        )
        var selectedButton: TextView? = null
        labels.forEach { (screen, label) ->
            val button = Ui.button(this, label, true) { showPage(screen) }
            if (screen == page) {
                button.setTextColor(Ui.FOCUS)
                button.background = Ui.bg(0xFF1B3853.toInt(), 11f, Ui.FOCUS, this)
                selectedButton = button
            }
            items.addView(button, Ui.lp(-1, dp(46)).apply {
                bottomMargin = dp(7)
            })
        }
        side.addView(Ui.button(this, "⚙  Quellen & Setup", true) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("native_entry", true))
        }, Ui.lp(-1, dp(45)))
        side.addView(Ui.text(this, "Steuerkreuz · OK · Zurück", 10f, Ui.MUTED),
            Ui.lp(-1, dp(36)))

        val right = Ui.vertical(this).apply {
            setPadding(dp(26), dp(15), dp(21), 0)
            clipChildren = false
            clipToPadding = false
        }
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        val top = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
        heading = Ui.text(this, page.title, 27f, Ui.TEXT, true)
        top.addView(heading, LinearLayout.LayoutParams(0, dp(55), 1f))
        top.addView(Ui.button(this, "⌕ Suchen", true) { showPage(Page.SEARCH) },
            Ui.lp(dp(129), dp(46)).apply { rightMargin = dp(9) })
        top.addView(Ui.button(this, "↻ Quellen", true) {
            reloadIndex(true)
            loadFeeds(true)
            Toast.makeText(this, "Aktualisiere verbundene Kataloge …",
                Toast.LENGTH_SHORT).show()
        }, Ui.lp(dp(128), dp(46)))
        right.addView(top, Ui.lp(-1, dp(66)))
        focusLabel = Ui.text(this,
            "●  TV-MODUS  ·  Mit dem Steuerkreuz auswählen und OK drücken.",
            12f, Ui.FOCUS, true)
        focusLabel.setPadding(dp(14), 0, dp(14), 0)
        focusLabel.background = Ui.bg(0xFF142B43.toInt(), 8f,
            0xFF26577B.toInt(), this)
        right.addView(focusLabel, Ui.lp(-1, dp(37)).apply { bottomMargin = dp(8) })
        val pane = ScrollView(this).apply {
            isFocusable = false
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        content = Ui.vertical(this).apply {
            setPadding(dp(4), dp(8), dp(13), dp(45))
            clipChildren = false
            clipToPadding = false
        }
        pane.addView(content)
        right.addView(pane, LinearLayout.LayoutParams(-1, 0, 1f))
        selectedButton?.requestFocus()
    }

    private fun text(value: String, size: Float = 14f, color: Int = Ui.SOFT, height: Int = 55) {
        content.addView(Ui.text(this, value, size, color), Ui.lp(-1, dp(height)))
    }

    private fun section(value: String) {
        content.addView(Ui.text(this, value, 22f, Ui.TEXT, true),
            Ui.lp(-1, dp(57)).apply { topMargin = dp(7) })
    }

    private fun home() {
        // Make the first playable catalog item the hero when one is configured.
        // When no provider is connected, use a useful onboarding state instead
        // of pretending that an arbitrary movie can be watched.
        val featured = snapshot?.entries?.firstOrNull { it.kind == "vod" }
            ?: snapshot?.entries?.firstOrNull { it.kind == "series" }
        val hero = FrameLayout(this).apply {
            background = Ui.bg(0xFF142336.toInt(), 20f,
                context = this@NativeHubActivity)
            clipToOutline = true
        }
        hero.addView(CinematicArtwork(this,
            featured?.title ?: "StreamHUB", "Filme", hero = true),
            FrameLayout.LayoutParams(-1, -1))
        val mediaArt = featured?.mac?.image.orEmpty().ifBlank {
            featured?.xtream?.raw?.optString("cover").orEmpty().ifBlank {
                featured?.xtream?.raw?.optString("stream_icon").orEmpty()
            }
        }
        if (mediaArt.startsWith("https://")) {
            val backdrop = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            hero.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
            covers.loadInto(backdrop, mediaArt)
        }
        hero.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xFA07101F.toInt(), 0xF0091930.toInt(), 0x33102340),
                20f)
        }, FrameLayout.LayoutParams(-1, -1))
        val heroText = Ui.vertical(this).apply {
            setPadding(dp(29), dp(19), dp(22), dp(13))
        }
        heroText.addView(Ui.text(this,
            if (featured == null) "STREAMHUB ORIGINAL · DEINE MEDIATHEK"
            else "●  AUS DEINEN VERBUNDENEN QUELLEN  ·  " +
                (if (featured.kind == "vod") "FILM" else "SERIE"),
            12f, Ui.FOCUS, true), Ui.lp(-1, dp(32)))
        val title = Ui.text(this,
            featured?.title ?: "Filme. Serien.\nEine App.", 36f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroText.addView(title, Ui.lp(-1, dp(103)))
        val subline = when {
            featured != null -> featured.provider +
                "  ·  Quelle auswählen und im StreamHUB-Player öffnen"
            snapshot == null -> "Wir verbinden deine Mediathek mit deinen IPTV-Quellen."
            else -> "Entdecke Inhalte oder verbinde deine eigenen Anbieter."
        }
        heroText.addView(Ui.text(this, subline, 15f, Ui.SOFT).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(48)))
        val actions = Ui.horizontal(this)
        val primary = Ui.button(this,
            if (featured != null) "▶  QUELLE WÄHLEN" else "▶  FILME ENTDECKEN", true) {
            if (featured == null) showPage(Page.MOVIES)
            else {
                returnFocusTag = "native:" + featured.key
                showNativeDetail(featured)
            }
        }
        actions.addView(primary, Ui.lp(dp(209), dp(53)).apply {
            rightMargin = dp(12)
        })
        actions.addView(Ui.button(this,
            if (featured != null) "♥  MERKEN" else "＋  QUELLEN VERBINDEN", true) {
            if (featured == null) {
                showPage(Page.SOURCES)
            } else {
                val marked = watch.setFavorite(
                    featured.key, featured.title, featured.kind)
                Toast.makeText(this,
                    if (marked) "In Meine Liste gespeichert" else "Aus Meine Liste entfernt",
                    Toast.LENGTH_SHORT).show()
            }
        }, Ui.lp(dp(225), dp(53)).apply { rightMargin = dp(12) })
        actions.addView(Ui.button(this, "⌕  SUCHE", true) {
            showPage(Page.SEARCH)
        }, Ui.lp(dp(127), dp(53)))
        heroText.addView(actions, Ui.lp(-1, dp(61)))
        hero.addView(heroText, FrameLayout.LayoutParams(-1, -1))
        content.addView(hero, Ui.lp(-1, dp(293)).apply {
            bottomMargin = dp(13)
        })
        val loaded = snapshot
        val films = loaded?.entries?.count { it.kind == "vod" } ?: 0
        val series = loaded?.entries?.count { it.kind == "series" } ?: 0
        val channels = loaded?.entries?.count { it.kind == "itv" } ?: 0
        text(if (loaded == null)
            "◌  Lade deine verbundenen Quellen …"
        else "●  DEINE KATALOGE      " + films + " Filme   ·   " +
            series + " Serien   ·   " + channels + " TV-Sender",
            12f, Ui.FOCUS, 40)

        val saved = watch.recent(8)
        if (saved.isNotEmpty()) {
            section("Weitersehen")
            val grouped = saved.mapNotNull { entry ->
                loaded?.entries?.firstOrNull { it.key == entry.id }
            }
            if (grouped.isNotEmpty()) nativeRail(grouped, 8)
            else text("Deinen letzten Titel findest du über »Weiterschauen«.", 13f)
        }
        sourcesShelf()
        if (tmdb.hasCredential()) {
            tmdbShelf("Filme entdecken", "/movie/popular", "movie")
            tmdbShelf("Serien für dich", "/tv/popular", "tv")
            tmdbShelf("Anime entdecken", "/discover/tv", "tv",
                mapOf("with_genres" to "16", "with_original_language" to "ja",
                    "sort_by" to "popularity.desc", "include_adult" to "false"))
        } else tmdbKeyNotice()

        if (feedItems.isNotEmpty()) {
            section("Weitere Inhalte aus deinen Feeds")
            feedRail(feedItems.take(12))
        }
        val previews = sites.sites().asSequence()
            .filter { SourceSearchRouter.validHomepage(it) != null }
            .flatMap { site ->
                covers.cachedPreview(site)?.entries.orEmpty().asSequence()
                    .map { site to it }
            }.take(8).toList()
        if (previews.isNotEmpty()) {
            section("Vorschau externer Anbieter")
            val host = Ui.vertical(this)
            content.addView(host)
            showWebPreviews(host, previews)
        }
        text("TMDB liefert Metadaten und Poster. Film-Verfügbarkeit und " +
            "Wiedergabe hängen von deinen tatsächlichen Quellen ab.",
            12f, Ui.MUTED, 64)
    }

    private fun sourcesShelf() {
        section("Deine Streamingquellen")
        val snapshot = snapshot
        if (snapshot == null) {
            text("Lese deine konfigurierten IPTV-Kataloge …", 13f, Ui.MUTED)
            return
        }
        if (snapshot.entries.isEmpty()) {
            text("Noch keine Inhalte geladen. Verbinde in »Einstellungen« ein " +
                "M3U-, Xtream- oder MAC-Portal.", 14f, Ui.SOFT, 80)
        } else {
            val films = uniqueOffers(snapshot.byKind("vod")).take(12)
            val series = uniqueOffers(snapshot.byKind("series")).take(12)
            if (films.isNotEmpty()) {
                section("Filme deiner Anbieter")
                nativeRail(films, 12)
            }
            if (series.isNotEmpty()) {
                section("Serien deiner Anbieter")
                nativeRail(series, 12)
            }
            val channels = snapshot.byKind("itv").take(12)
            if (channels.isNotEmpty()) {
                section("Deine Live-TV-Sender")
                nativeRail(channels, 12)
            }
        }
        if (snapshot.errors.isNotEmpty()) {
            text("Einige Quellen waren nicht erreichbar: " +
                snapshot.errors.take(2).joinToString(" · ").take(150),
                12f, Ui.MUTED, 76)
        }
    }

    private fun tmdbKeyNotice() {
        section("Filme und Poster aktivieren")
        text("Ein eigener TMDB API-Key aktiviert Filmcover, Beschreibungen und " +
            "Katalogentdeckung. Deine verbundenen IPTV-Kataloge funktionieren " +
            "auch ohne TMDB-Key.", 14f, Ui.SOFT, 84)
        content.addView(Ui.button(this, "TMDB API-Key einrichten", true) {
            keyDialog()
        }, Ui.lp(dp(255), dp(48)).apply { bottomMargin = dp(12) })
    }

    private fun keyDialog() {
        val field = EditText(this).apply {
            hint = "TMDB API-Key oder Read Access Token"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(tmdb.credential())
        }
        val form = Ui.vertical(this).apply { setPadding(dp(18), dp(8), dp(18), dp(9)) }
        form.addView(field, Ui.lp(-1, dp(60)))
        AlertDialog.Builder(this).setTitle("TMDB für Poster & Kataloge")
            .setView(form).setNegativeButton("Abbrechen", null)
            .setPositiveButton("Speichern") { _, _ ->
                tmdb.saveCredential(field.text.toString().trim())
                showPage(page)
            }.show()
    }

    private fun discovery(kind: String) {
        val bucket = if (kind == "anime") "series"
            else kind
        section(if (kind == "anime") "Anime entdecken" else
            if (kind == "vod") "Deine Filme" else "Deine Serien")
        val candidates = snapshot?.entries?.filter {
            it.kind == bucket && kind != "anime"
        }.orEmpty()
        if (kind == "anime") {
            text("Anime aus TMDB entdecken; IPTV-Inhalte werden nur bei " +
                "eindeutigen Titeltreffern zugeordnet. Nicht jeder Anbieter " +
                "markiert Anime gesondert.", 13f, Ui.MUTED, 74)
        }
        if (candidates.isNotEmpty()) {
            nativeGrid(candidates.distinctBy { NativeSourceIndex.normalized(it.title) },
                limit)
        } else if (snapshot == null) text("Lade verbundene Anbieter …", 14f)
        else if (kind != "anime") text("In deinen verbundenen Portalen wurden " +
            "hier noch keine Inhalte geladen.", 14f)
        if (tmdb.hasCredential()) {
            val path = when (kind) {
                "vod" -> "/movie/popular"
                "series" -> "/tv/popular"
                else -> "/discover/tv"
            }
            val options = if (kind == "anime")
                mapOf("with_genres" to "16", "with_original_language" to "ja",
                    "sort_by" to "popularity.desc", "include_adult" to "false")
                else emptyMap()
            tmdbShelf("Entdecken · TMDB (Verfügbarkeit separat prüfen)",
                path, if (kind == "vod") "movie" else "tv", options)
        } else tmdbKeyNotice()
    }

    private fun liveTv() {
        section("Sender aus deinen IPTV-Zugängen")
        content.addView(Ui.button(this, "↗ Live-TV-Verwaltung & EPG", true) {
            startActivity(Intent(this, LiveTvActivity::class.java))
        }, Ui.lp(dp(290), dp(46)).apply { bottomMargin = dp(13) })
        val items = snapshot?.byKind("itv").orEmpty()
        if (items.isEmpty()) text("Noch keine TV-Kanäle eingelesen oder Anbieter nicht erreichbar.",
            14f, Ui.SOFT, 92)
        else nativeGrid(items, limit)
    }

    private fun search() {
        section("Alles in einer Suche")
        val input = EditText(this).apply {
            hint = "Film, Serie, Anime oder Sender"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setText(searchText)
        }
        val form = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
        form.addView(input, LinearLayout.LayoutParams(0, dp(56), 1f).apply {
            rightMargin = dp(12)
        })
        form.addView(Ui.button(this, "⌕ Jetzt suchen", true) {
            searchText = input.text.toString().trim().take(90)
            showPage(Page.SEARCH)
        }, Ui.lp(dp(195), dp(50)))
        content.addView(form, Ui.lp(-1, dp(70)))
        text("Suche lokal im geladenen IPTV-Katalog und optional im TMDB-Katalog. " +
            "Externe Webseiten werden nicht als bestätigte Streamingquellen ausgegeben.",
            12f, Ui.MUTED, 65)
        if (searchText.length < 2) return
        val query = NativeSourceIndex.normalized(searchText)
        val matches = snapshot?.entries?.filter {
            NativeSourceIndex.normalized(it.title).contains(query)
        }.orEmpty()
        if (matches.isNotEmpty()) {
            section("Treffer deiner IPTV-Anbieter")
            nativeGrid(uniqueOffers(matches), 48)
        } else text("Keine Treffer im derzeit geladenen IPTV-Ausschnitt.", 13f, Ui.MUTED)
        val feedHits = feedItems.filter {
            NativeSourceIndex.normalized(it.title).contains(query)
        }.take(24)
        if (feedHits.isNotEmpty()) {
            section("Treffer aus deinen öffentlichen Anbieter-Feeds")
            feedRail(feedHits)
        }
        val webHits = sites.sites().asSequence()
            .filter { SourceSearchRouter.validHomepage(it) != null }
            .flatMap { site ->
                covers.cachedPreview(site)?.entries.orEmpty().asSequence()
                    .filter { NativeSourceIndex.normalized(it.title).contains(query) }
                    .map { site to it }
            }.take(16).toList()
        if (webHits.isNotEmpty()) {
            section("Öffentliche Webseiten-Vorschauen · kein bestätigter Stream")
            webHits.forEach { (site, preview) ->
                content.addView(Ui.button(this,
                    "↗ " + preview.title.take(74) + " · " + site.name, true) {
                    openPreview(site, preview)
                }, Ui.lp(-1, dp(52)).apply { bottomMargin = dp(8) })
            }
        }
        if (tmdb.hasCredential()) tmdbShelf(
            "Titel aus TMDB", "/search/multi", "",
            mapOf("query" to searchText, "include_adult" to "false"))
        else tmdbKeyNotice()
        content.addView(Ui.button(this, "Weitere Portal-Katalogseiten durchsuchen", true) {
            startActivity(Intent(this, UnifiedSearchActivity::class.java)
                .putExtra("prefill_query", searchText))
        }, Ui.lp(dp(340), dp(48)))
    }

    private fun saved(favorite: Boolean) {
        section(if (favorite) "♥ Gemerkte IPTV-Titel" else "↺ Zuletzt angesehen")
        val entries = if (favorite) watch.favorites() else watch.recent()
        if (entries.isEmpty()) {
            text("Noch keine Einträge. Öffne einen IPTV-Titel und wähle »Merken« " +
                "oder starte einen Film.", 14f, Ui.SOFT, 106)
            return
        }
        entries.take(60).forEach { entry ->
            val offer = snapshot?.entries?.firstOrNull { it.key == entry.id }
            content.addView(Ui.button(this,
                "▶ " + entry.title + if (offer == null) "  ·  neu suchen" else
                    if (entry.durationMs > 0L)
                        "  ·  " + (entry.positionMs * 100 / entry.durationMs) + "%" else "", true) {
                if (offer != null) showNativeDetail(offer)
                else {
                    searchText = entry.title
                    showPage(Page.SEARCH)
                }
            }, Ui.lp(-1, dp(56)).apply { bottomMargin = dp(8) })
        }
    }

    private fun sourceDashboard() {
        val states = snapshot?.providers.orEmpty()
        section("Verbundene Medienquellen")
        fun tile(title: String, description: String, button: String, action: () -> Unit) {
            val card = Ui.vertical(this).apply {
                setPadding(dp(18), dp(12), dp(18), dp(12))
                background = Ui.bg(Ui.PANEL, 14f, Ui.BORDER, this@NativeHubActivity)
            }
            card.addView(Ui.text(this, title, 22f, Ui.TEXT, true), Ui.lp(-1, dp(36)))
            card.addView(Ui.text(this, description, 14f, Ui.SOFT).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(52)))
            card.addView(Ui.button(this, button, true, action), Ui.lp(-1, dp(48)))
            content.addView(card, Ui.lp(-1, -2).apply { bottomMargin = dp(12) })
        }
        fun catalogStatus(id: String): String {
            val record = states.firstOrNull { it.id == id || it.id.startsWith(id + ":") }
            if (record == null) return if (waitingSources) "Katalog wird geprüft …" else "Nicht verbunden"
            val state = if (record.failed) "Teilweise verfügbar / Fehler" else "Katalog geladen"
            return state + " · " + record.movies + " Filme · " + record.series +
                " Serien · " + record.channels + " Sender"
        }
        tile("Live TV · M3U", catalogStatus("m3u"), "Senderlisten & EPG verwalten") {
            startActivity(Intent(this, LiveTvActivity::class.java))
        }
        tile("MAC / Stalker", catalogStatus("mac"), "Portal-Profile verwalten") {
            startActivity(Intent(this, MacPortalProfilesActivity::class.java))
        }
        tile("Xtream Codes", catalogStatus("xtream"), "Xtream-Zugang verwalten") {
            startActivity(Intent(this, XtreamActivity::class.java))
        }
        val feeds = PublicFeedStore(this).profiles()
        tile("Native Feeds", feeds.count { it.enabled }.toString() + " aktiv · " +
            feedItems.size + " geladene Titel", "RSS / Atom / JSON-Feeds verwalten") {
            startActivity(Intent(this, PublicFeedActivity::class.java))
        }
        tile("TMDB", if (tmdb.hasCredential()) "Metadaten verbunden" else "Noch kein API-Zugang",
            "TMDB Zugang einrichten") { keyDialog() }
        tile("Webseiten", "Lesezeichen und öffentliche Vorschaubilder, keine garantierte Wiedergabe.",
            "Webquellen öffnen") { showPage(Page.WEB) }
        tile("App & Updates", "Offizielle StreamHUB-Updates und weitere Einstellungen",
            "Weitere Einstellungen") {
            startActivity(Intent(this, MainActivity::class.java).putExtra("native_entry", true))
        }
    }

    private fun websites() {
        section("Deine externen Dienste und Webseiten")
        content.addView(Ui.button(this, "＋  Native RSS-/Atom-/JSON-Feeds verwalten", true) {
            startActivity(Intent(this, PublicFeedActivity::class.java))
        }, Ui.lp(dp(375), dp(52)).apply { bottomMargin = dp(14) })
        if (feedItems.isNotEmpty()) {
            section("Katalog aus deinen eingebundenen Feeds")
            feedRail(feedItems.take(24))
        }
        text("Diese Quellen sind in StreamHUB verwaltet. Ihre Inhalte können nur " +
            "bei geeigneten, zugänglichen Schnittstellen nativ angezeigt werden. " +
            "Ein gespeicherter Webseiten-Link bestätigt keine Filmverfügbarkeit.",
            14f, Ui.SOFT, 92)
        val list = sites.sites().filter { SourceSearchRouter.validHomepage(it) != null }
            .sortedWith(compareByDescending<Site> { it.favorite }
                .thenBy { it.section.ordinal }.thenBy { it.name })
        section("Öffentliche Cover-Vorschauen")
        val previews = Ui.vertical(this)
        content.addView(previews)
        val already = list.flatMap { site ->
            covers.cachedPreview(site)?.entries.orEmpty().map { site to it }
        }.take(20)
        if (already.isNotEmpty()) showWebPreviews(previews, already)
        previews.addView(Ui.button(this, "↻  Webseiten-Vorschauen aktualisieren", true) {
            fetchWebPreviews(previews, list.take(6))
        }, Ui.lp(dp(315), dp(49)).apply { bottomMargin = dp(18) })
        text("Cover stammen aus öffentlich sichtbaren Seiten-Metadaten; " +
            "es findet keine automatische Stream-Extraktion statt.",
            12f, Ui.MUTED, 69)
        for (group in list.groupBy { it.section }) {
            section(group.key.label)
            group.value.chunked(4).forEach { chunk ->
                val row = Ui.horizontal(this).apply {
                    clipChildren = false
                    clipToPadding = false
                }
                chunk.forEach { site ->
                    row.addView(webCard(site), LinearLayout.LayoutParams(0, dp(161), 1f)
                        .apply { rightMargin = dp(12); bottomMargin = dp(12) })
                }
                repeat(4 - chunk.size) {
                    row.addView(View(this),
                        LinearLayout.LayoutParams(0, dp(161), 1f).apply {
                            rightMargin = dp(12)
                        })
                }
                content.addView(row, Ui.lp(-1, dp(177)))
            }
        }
    }

    private fun fetchWebPreviews(host: LinearLayout, selections: List<Site>) {
        host.removeAllViews()
        host.addView(Ui.text(this, "Lade öffentliche Cover-Vorschauen …", 13f, Ui.SOFT),
            Ui.lp(-1, dp(54)))
        if (selections.isEmpty()) return
        val request = generation
        val gathered = mutableListOf<Pair<Site, DiscoveredCover>>()
        var remaining = selections.size
        selections.forEach { site ->
            covers.request(site) { result ->
                if (request != generation || isDestroyed || isFinishing) return@request
                gathered.addAll(result.entries.take(8).map { site to it })
                remaining--
                if (remaining == 0) {
                    host.removeAllViews()
                    val found = gathered.distinctBy { it.second.pageUrl }.take(24)
                    if (found.isNotEmpty()) showWebPreviews(host, found)
                    else host.addView(Ui.text(this,
                        "Diese Seiten haben keine unterstützten öffentlichen Coverdaten geliefert.",
                        13f, Ui.MUTED), Ui.lp(-1, dp(66)))
                    host.addView(Ui.button(this, "↻ Erneut prüfen", true) {
                        fetchWebPreviews(host, selections)
                    }, Ui.lp(dp(215), dp(48)).apply { bottomMargin = dp(14) })
                }
            }
        }
    }

    private fun showWebPreviews(
        host: LinearLayout, items: List<Pair<Site, DiscoveredCover>>
    ) {
        val rail = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipToPadding = false
        }
        val row = Ui.horizontal(this).apply {
            setPadding(dp(5), dp(7), dp(6), dp(15))
            clipChildren = false
            clipToPadding = false
        }
        items.take(24).forEach { (site, preview) ->
            val card = FrameLayout(this).apply {
                background = Ui.bg(Ui.PANEL, 13f, context = this@NativeHubActivity)
            }
            card.addView(CinematicArtwork(this, preview.title, site.section.label),
                FrameLayout.LayoutParams(-1, -1))
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            card.addView(image, FrameLayout.LayoutParams(-1, -1))
            covers.loadInto(image, preview.imageUrl)
            card.addView(View(this).apply {
                background = Ui.gradient(this@NativeHubActivity,
                    intArrayOf(0x150A0F1D, 0xDD090E19.toInt()),
                    13f, GradientDrawable.Orientation.TOP_BOTTOM)
            }, FrameLayout.LayoutParams(-1, -1))
            val labels = Ui.vertical(this).apply {
                setPadding(dp(9), dp(7), dp(9), dp(10))
            }
            labels.addView(Ui.text(this, preview.title, 15f, Ui.TEXT, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(51)))
            labels.addView(Ui.text(this, "↗ " + site.name + " · WEB", 10f, Ui.FOCUS),
                Ui.lp(-1, dp(26)))
            card.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            Ui.focusCard(card, 13f)
            card.setOnClickListener { openPreview(site, preview) }
            row.addView(card, Ui.lp(dp(159), dp(228)).apply { rightMargin = dp(13) })
        }
        rail.addView(row)
        host.addView(rail, Ui.lp(-1, dp(262)))
    }

    private fun openPreview(site: Site, preview: DiscoveredCover) {
        sites.addVisit(site.name, preview.pageUrl)
        startActivity(Intent(this, BrowserActivity::class.java).apply {
            putExtra("name", preview.title.take(100))
            putExtra("url", preview.pageUrl)
            putExtra("site_id", site.id)
        })
    }

    private fun webCard(site: Site): View {
        val tile = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 15f, context = this@NativeHubActivity)
        }
        tile.addView(CinematicArtwork(this, site.name, site.section.label),
            FrameLayout.LayoutParams(-1, -1))
        tile.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x44101026, 0xF1080E1A.toInt()), 15f,
                GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val labels = Ui.vertical(this).apply {
            setPadding(dp(13), dp(13), dp(12), dp(12))
        }
        labels.addView(Ui.text(this, site.name, 19f, Ui.TEXT, true),
            Ui.lp(-1, dp(60)))
        labels.addView(Ui.text(this, "↗  WEBQUELLE", 12f, Ui.FOCUS, true),
            Ui.lp(-1, dp(28)))
        tile.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        Ui.focusCard(tile, 15f)
        tile.setOnClickListener {
            openBrowser(site)
        }
        return tile
    }

    private fun openBrowser(site: Site) {
        sites.addVisit(site.name, site.url)
        startActivity(Intent(this, BrowserActivity::class.java).apply {
            putExtra("site_id", site.id)
            putExtra("name", site.name)
            putExtra("url", site.url)
        })
    }

    private fun tmdbShelf(
        heading: String, path: String, kind: String,
        params: Map<String, String> = emptyMap()
    ) {
        val current = generation
        val host = Ui.vertical(this)
        section(heading)
        content.addView(host)
        host.addView(Ui.text(this, "Lade Filmdaten …", 13f, Ui.MUTED),
            Ui.lp(-1, dp(60)))
        tmdb.request(path, params) { outcome ->
            if (current != generation || isDestroyed || isFinishing) return@request
            host.removeAllViews()
            outcome.fold(onSuccess = { response ->
                val titles = TmdbClient.entries(response, kind)
                if (titles.isEmpty()) {
                    host.addView(Ui.text(this, "Keine Titel gefunden.", 13f, Ui.MUTED),
                        Ui.lp(-1, dp(60)))
                } else tmdbRail(host, titles)
            }, onFailure = { error ->
                host.addView(Ui.text(this,
                    "TMDB: " + (error.message ?: "Katalog nicht erreichbar"),
                    13f, Ui.MUTED), Ui.lp(-1, dp(68)))
            })
        }
    }

    private fun tmdbRail(host: LinearLayout, titles: List<CatalogTitle>) {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = Ui.horizontal(this).apply {
            setPadding(dp(5), dp(6), dp(6), dp(16))
            clipToPadding = false
            clipChildren = false
        }
        titles.take(24).forEach { film ->
            row.addView(tmdbCard(film), Ui.lp(dp(163), dp(246)).apply {
                rightMargin = dp(15)
            })
        }
        scroll.addView(row)
        host.addView(scroll, Ui.lp(-1, dp(283)))
        restoreCardFocus()
    }

    private fun tmdbCard(item: CatalogTitle): View {
        val card = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 14f, context = this@NativeHubActivity)
            clipToOutline = false
        }
        card.addView(CinematicArtwork(this, item.name,
            if (item.kind == "tv") "Serien" else "Filme"),
            FrameLayout.LayoutParams(-1, -1))
        val poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(poster, FrameLayout.LayoutParams(-1, -1))
        TmdbArtwork.load(poster, item.poster)
        card.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x080A1020, 0x6608101D, 0xF2090E18.toInt()),
                14f, GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val text = Ui.vertical(this).apply {
            setPadding(dp(11), 0, dp(9), dp(11))
        }
        text.addView(Ui.text(this, item.name, 16f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(52)))
        text.addView(Ui.text(this, item.year + " · TMDB",
            11f, Ui.SOFT), Ui.lp(-1, dp(24)))
        card.addView(text, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        card.tag = "tmdb:" + item.identity
        Ui.focusCard(card, 14f, 1.085f) { focused ->
            if (focused && ::focusLabel.isInitialized) {
                focusLabel.text = "●  AUSGEWÄHLT: " + item.name.take(57) +
                    "  ·  Filmdetails mit OK öffnen"
            }
        }
        card.setOnClickListener {
            returnFocusTag = card.tag as String
            showDetail(item)
        }
        return card
    }

    private fun uniqueOffers(items: List<NativeMediaSource>): List<NativeMediaSource> =
        items.distinctBy { it.kind + ":" + NativeSourceIndex.normalized(it.title) }

    private fun feedRail(entries: List<PublicFeedEntry>) {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val line = Ui.horizontal(this).apply {
            setPadding(dp(6), dp(8), dp(8), dp(16))
            clipChildren = false
            clipToPadding = false
        }
        entries.take(24).forEach { entry ->
            val card = FrameLayout(this).apply {
                background = Ui.bg(Ui.PANEL, 15f, context = this@NativeHubActivity)
            }
            card.addView(CinematicArtwork(this, entry.title, "Filme"),
                FrameLayout.LayoutParams(-1, -1))
            val poster = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            card.addView(poster, FrameLayout.LayoutParams(-1, -1))
            covers.loadInto(poster, entry.coverUrl)
            card.addView(View(this).apply {
                background = Ui.gradient(this@NativeHubActivity,
                    intArrayOf(0x180A111F, 0xE8080F1B.toInt()), 15f,
                    GradientDrawable.Orientation.TOP_BOTTOM)
            }, FrameLayout.LayoutParams(-1, -1))
            val data = Ui.vertical(this).apply {
                setPadding(dp(11), 0, dp(9), dp(11))
            }
            data.addView(Ui.text(this, entry.title, 16f, Ui.TEXT, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(54)))
            data.addView(Ui.text(this,
                (if (entry.videoUrl.isBlank()) "↗ ANBIETER" else "▶ DIREKT") +
                    " · " + entry.provider, 10f, Ui.FOCUS, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(25)))
            card.addView(data, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            Ui.focusCard(card, 15f, 1.085f) { focus ->
                if (focus && ::focusLabel.isInitialized) {
                    focusLabel.text = "●  AUSGEWÄHLT: " + entry.title.take(56) +
                        " · " + entry.provider + " · OK für Details"
                }
            }
            card.setOnClickListener { openFeedEntry(entry) }
            line.addView(card, Ui.lp(dp(170), dp(222)).apply {
                rightMargin = dp(16)
            })
        }
        scroll.addView(line)
        content.addView(scroll, Ui.lp(-1, dp(257)))
    }

    private fun openFeedEntry(entry: PublicFeedEntry) {
        val labels = if (entry.videoUrl.isBlank())
            arrayOf("↗ Original beim Anbieter öffnen")
        else arrayOf("▶ Video direkt in StreamHUB abspielen",
            "↗ Original beim Anbieter öffnen")
        AlertDialog.Builder(this).setTitle(entry.title)
            .setMessage(entry.description.ifBlank {
                "Öffentliche Feed-Quelle: " + entry.provider
            } + "\n\nEs wird keine Verfügbarkeit aus anderen Webseiten behauptet.")
            .setItems(labels) { _, index ->
                if (index == 0 && entry.videoUrl.isNotBlank()) {
                    startActivity(Intent(this, LiveTvPlayerActivity::class.java).apply {
                        putExtra("direct_stream_url", entry.videoUrl)
                        putExtra("direct_stream_title", entry.title)
                        putExtra("direct_stream_is_live", false)
                        putExtra("direct_allow_http", false)
                        putExtra("history_id", "feed:" + entry.id)
                        putExtra("history_kind", "vod")
                    })
                } else {
                    startActivity(Intent(this, BrowserActivity::class.java).apply {
                        putExtra("name", entry.provider + " · " + entry.title)
                        putExtra("url", entry.pageUrl)
                    })
                }
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun feedMatches(name: String): List<PublicFeedEntry> {
        val target = NativeSourceIndex.normalized(name)
        return feedItems.filter {
            NativeSourceIndex.normalized(it.title) == target
        }.take(8)
    }

    private fun addFeedOffers(name: String) {
        val matches = feedMatches(name)
        if (matches.isEmpty()) return
        section("◉ Öffentliche Feed-Angebote mit diesem Titel")
        text("Die Übereinstimmung des Titels ist keine Bestätigung, " +
            "dass es sich um denselben Film handelt oder er abspielbar ist.",
            12f, Ui.MUTED, 65)
        matches.forEach { offer ->
            content.addView(Ui.button(this,
                (if (offer.videoUrl.isNotBlank()) "▶ VIDEO" else "↗ WEBSITE") +
                    " · " + offer.provider + " · " + offer.title.take(48), true) {
                openFeedEntry(offer)
            }, Ui.lp(-1, dp(54)).apply { bottomMargin = dp(8) })
        }
    }

    private fun nativeRail(items: List<NativeMediaSource>, count: Int = 12) {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = Ui.horizontal(this).apply {
            setPadding(dp(5), dp(6), dp(5), dp(16))
            clipToPadding = false
            clipChildren = false
        }
        val isLive = items.firstOrNull()?.kind == "itv"
        val tileHeight = if (isLive) 166 else 233
        val tileWidth = if (isLive) 220 else 166
        uniqueOffers(items).take(count).forEach { native ->
            row.addView(nativeCard(native), Ui.lp(dp(tileWidth), dp(tileHeight)).apply {
                rightMargin = dp(15)
            })
        }
        scroll.addView(row)
        content.addView(scroll, Ui.lp(-1, dp(tileHeight + 31)))
    }

    private fun nativeGrid(items: List<NativeMediaSource>, maxCount: Int) {
        val distinct = uniqueOffers(items)
        val visible = distinct.take(maxCount)
        visible.chunked(4).forEach { four ->
            val tileHeight = if (four.firstOrNull()?.kind == "itv") 166 else 226
            val row = Ui.horizontal(this).apply {
                clipToPadding = false
                clipChildren = false
            }
            four.forEach { item ->
                row.addView(nativeCard(item),
                    LinearLayout.LayoutParams(0, dp(tileHeight), 1f).apply {
                        rightMargin = dp(15); bottomMargin = dp(13)
                    })
            }
            repeat(4 - four.size) {
                row.addView(View(this),
                    LinearLayout.LayoutParams(0, dp(tileHeight), 1f).apply {
                        rightMargin = dp(15)
                    })
            }
            content.addView(row, Ui.lp(-1, dp(tileHeight + 17)))
        }
        if (distinct.size > maxCount) {
            content.addView(Ui.button(this,
                "Weitere Titel anzeigen · " + (distinct.size - maxCount) + " verbleibend", true) {
                limit = maxCount + 48
                showPage(page, keepLimit = true)
            }, Ui.lp(dp(350), dp(49)).apply { bottomMargin = dp(15) })
        }
    }

    private fun nativeCard(item: NativeMediaSource): View {
        val card = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 14f, context = this@NativeHubActivity)
        }
        card.addView(CinematicArtwork(this, item.title,
            if (item.kind == "series") "Serien" else if (item.kind == "itv") "Home" else "Filme"),
            FrameLayout.LayoutParams(-1, -1))
        card.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x300B1423, 0xC5090E1B.toInt()),
                14f, GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val label = Ui.vertical(this).apply {
            setPadding(dp(12), dp(8), dp(10), dp(12))
        }
        label.addView(Ui.text(this,
            when (item.kind) {
                "itv" -> "● LIVE TV"
                "series" -> "▤ SERIE"
                else -> "▶ FILM"
            }, 11f, Ui.FOCUS, true), Ui.lp(-1, dp(29)))
        label.addView(Ui.text(this, item.title, 17f, Ui.TEXT, true).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(69)))
        val sourceCount = snapshot?.lookup(item.kind, item.title)?.size ?: 1
        label.addView(Ui.text(this,
            if (sourceCount > 1) sourceCount.toString() + " QUELLEN"
            else item.provider, 11f, Ui.FOCUS, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(24)))
        card.addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val mediaArt = item.mac?.image.orEmpty().ifBlank {
            item.xtream?.raw?.optString("stream_icon").orEmpty().ifBlank {
                item.xtream?.raw?.optString("cover").orEmpty()
            }
        }
        if (mediaArt.startsWith("https://")) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            card.addView(image, 1, FrameLayout.LayoutParams(-1, -1))
            covers.loadInto(image, mediaArt)
        }
        card.tag = "native:" + item.key
        Ui.focusCard(card, 14f, 1.085f) { focused ->
            if (focused && ::focusLabel.isInitialized) {
                val count = snapshot?.lookup(item.kind, item.title)?.size ?: 1
                focusLabel.text = "●  AUSGEWÄHLT: " + item.title.take(52) +
                    "  ·  " + count + " Quelle(n)  ·  OK für Details"
            }
        }
        card.setOnClickListener {
            returnFocusTag = card.tag as String
            showNativeDetail(item)
        }
        return card
    }

    private fun showNativeDetail(item: NativeMediaSource) {
        currentTitle = null
        currentNative = item
        sourcePickerVisible = false
        nativeDetailVisible = true
        generation++
        shell()
        heading.text = item.title
        section("In deinem Katalog · " + item.provider)
        val kind = when (item.kind) {
            "itv" -> "LIVE-TV-SENDER"
            "series" -> "SERIE"
            else -> "FILM"
        }
        text(kind + " · Native Quellenwahl in StreamHUB", 15f, Ui.FOCUS, 43)
        val matches = snapshot?.lookup(item.kind, item.title).orEmpty()
            .ifEmpty { listOf(item) }
        text(matches.size.toString() + " Katalogeintrag/Einträge mit diesem Titel. " +
            "Die tatsächliche Abspielbarkeit hängt von deinem Anbieter ab.",
            14f, Ui.SOFT, 76)
        val primary = Ui.button(this, "▶  ÜBER MEINE QUELLEN ABSPIELEN", true) {
            chooseMySource(item.kind, item.title)
        }
        content.addView(primary, Ui.lp(dp(374), dp(62)).apply {
            bottomMargin = dp(11)
        })
        content.addView(Ui.button(this, "＋ Weitere Quelle hinzufügen", true) {
            addDirectSourceDialog(item.kind, item.title)
        }, Ui.lp(dp(294), dp(48)).apply { bottomMargin = dp(14) })
        focusDetailAction(primary)
        content.addView(Ui.button(this, if (watch.get(item.key)?.favorite == true)
            "♥ Aus Merkliste entfernen" else "♡ In Merkliste speichern", true) {
            val changed = watch.setFavorite(item.key, item.title, item.kind)
            Toast.makeText(this, if (changed) "Gemerkt" else "Entfernt",
                Toast.LENGTH_SHORT).show()
            showNativeDetail(item)
        }, Ui.lp(dp(275), dp(50)).apply { bottomMargin = dp(14) })
        content.addView(Ui.button(this, "← Zurück zur Übersicht", true) {
            showPage(page)
        }, Ui.lp(dp(260), dp(49)))
        if (tmdb.hasCredential() && item.kind != "itv") {
            section("Metadaten ergänzen")
            text("TMDB-Zuordnung erfolgt nur bei einem eindeutigen, exakt " +
                "übereinstimmenden Titel. Ein Treffer bestätigt noch keine Stream-Rechte.",
                13f, Ui.MUTED, 78)
            val gen = generation
            tmdb.request("/search/multi", mapOf("query" to item.title,
                "include_adult" to "false")) { result ->
                if (gen != generation || isDestroyed || isFinishing) return@request
                val target = if (item.kind == "vod") "movie" else "tv"
                val found = result.getOrNull()?.let(TmdbClient::entries).orEmpty().filter {
                    it.kind == target &&
                        NativeSourceIndex.normalized(it.name) ==
                            NativeSourceIndex.normalized(item.title)
                }
                if (found.size == 1) {
                    content.addView(Ui.button(this,
                        "▣ Film-/Seriendetails zu »" + found.first().name.take(35) + "«", true) {
                        showDetail(found.first())
                    }, Ui.lp(-1, dp(49)))
                }
            }
        }
    }

    private fun showDetail(title: CatalogTitle) {
        currentTitle = title
        currentNative = null
        sourcePickerVisible = false
        nativeDetailVisible = true
        generation++
        shell()
        heading.text = title.name
        val hero = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 16f, context = this@NativeHubActivity)
        }
        hero.addView(CinematicArtwork(this, title.name, "Filme", hero = true),
            FrameLayout.LayoutParams(-1, -1))
        val backdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        hero.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        TmdbArtwork.load(backdrop, title.backdrop, backdrop = true)
        hero.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xF90A1020.toInt(), 0xCB101F33.toInt(), 0x440B1220),
                16f)
        }, FrameLayout.LayoutParams(-1, -1))
        val details = Ui.vertical(this).apply {
            setPadding(dp(24), dp(17), dp(16), dp(13))
        }
        details.addView(Ui.text(this,
            if (title.kind == "movie") "STREAMHUB · FILM" else "STREAMHUB · SERIE",
            12f, Ui.FOCUS, true), Ui.lp(-1, dp(29)))
        details.addView(Ui.text(this, title.name, 33f, Ui.TEXT, true),
            Ui.lp(-1, dp(85)))
        details.addView(Ui.text(this,
            title.year + " · ★ " +
                "%.1f".format(java.util.Locale.GERMANY, title.rating) +
                " / 10 · TMDB", 14f, Ui.SOFT), Ui.lp(-1, dp(33)))
        hero.addView(details, FrameLayout.LayoutParams(-1, -1))
        content.addView(hero, Ui.lp(-1, dp(205)))
        text(title.summary.ifBlank { "Für diesen Titel ist keine Beschreibung vorhanden." },
            15f, Ui.SOFT, 116)

        val kind = if (title.kind == "movie") "vod" else "series"
        val matchingOffers = snapshot?.lookup(kind, title.name).orEmpty()
        section("▶ Direkt über meine Quellen abspielen")
        val primary = Ui.button(this, "▶  JETZT ANSEHEN · QUELLE WÄHLEN", true) {
            chooseMySource(kind, title.name)
        }
        content.addView(primary, Ui.lp(dp(374), dp(62)).apply {
            bottomMargin = dp(11)
        })
        val streamCount = matchingOffers.size +
            feedMatches(title.name).count { it.videoUrl.isNotBlank() } +
            directSources.forTitle(kind, title.name).size
        text(if (streamCount > 0)
            streamCount.toString() + " mögliche direkte Abspielquelle(n) in deinen Verbindungen. " +
                "Die Zuordnung erfolgt nach Titel; Wiedergabe ist nicht garantiert."
        else "Noch kein passender Stream im geladenen Katalog. Du kannst eine " +
            "eigene Quelle hinzufügen oder weitere Anbieter durchsuchen.",
            13f, Ui.SOFT, 81)
        content.addView(Ui.button(this, "＋ Eigene Quelle hinzufügen", true) {
            addDirectSourceDialog(kind, title.name)
        }, Ui.lp(dp(288), dp(49)).apply { bottomMargin = dp(12) })
        focusDetailAction(primary)
        content.addView(Ui.button(this, "Weitere IPTV-Kataloge durchsuchen", true) {
            startActivity(Intent(this, UnifiedSearchActivity::class.java)
                .putExtra("prefill_query", title.name))
        }, Ui.lp(dp(306), dp(49)).apply { bottomMargin = dp(9) })
        content.addView(Ui.button(this, "Webseiten manuell nach Titel durchsuchen", true) {
            startActivity(Intent(this, SourceDirectoryActivity::class.java).apply {
                putExtra("title", title.name)
                putExtra("kind", title.kind)
                putExtra("year", title.year)
                putExtra("tmdb_id", title.id)
            })
        }, Ui.lp(dp(360), dp(49)).apply { bottomMargin = dp(10) })
        content.addView(Ui.button(this, "⌂ Zurück zur Übersicht", true) {
            showPage(page)
        }, Ui.lp(dp(249), dp(49)))
        text("Filmdaten: TMDB. StreamHUB überprüft keine externen Webseiten " +
            "automatisch auf Wiedergaberecht oder Verfügbarkeit.",
            12f, Ui.MUTED, 77)
    }

    /**
     * One native source chooser for all configured, actually resolvable sources.
     * Web bookmarks never masquerade as playable media. User-pasted stream links
     * can be chosen only after validation and explicit assignment to the title.
     */
    /** Source selection is a native TV screen, not a system AlertDialog. */
    private fun chooseMySource(kind: String, title: String) {
        sourcePickerVisible = true
        generation++
        shell()
        heading.text = "Abspielquelle auswählen"
        val hero = FrameLayout(this).apply {
            background = Ui.bg(0xFF14263D.toInt(), 16f,
                context = this@NativeHubActivity)
        }
        hero.addView(CinematicArtwork(this, title, "Filme", hero = true),
            FrameLayout.LayoutParams(-1, -1))
        hero.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xFA0B1423.toInt(), 0xED15273F.toInt(), 0x42101B31),
                16f)
        }, FrameLayout.LayoutParams(-1, -1))
        val intro = Ui.vertical(this).apply {
            setPadding(dp(24), dp(15), dp(22), dp(15))
        }
        intro.addView(Ui.text(this, "▶  DEIN STREAM. DEINE QUELLE.",
            12f, Ui.FOCUS, true), Ui.lp(-1, dp(33)))
        intro.addView(Ui.text(this, title, 29f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(75)))
        intro.addView(Ui.text(this,
            "Wähle einen deiner eingebundenen Anbieter. Nur tatsächlich " +
                "zugängliche Videostreams starten im StreamHUB-Player.",
            14f, Ui.SOFT), Ui.lp(-1, dp(52)))
        hero.addView(intro, FrameLayout.LayoutParams(-1, -1))
        content.addView(hero, Ui.lp(-1, dp(179)).apply { bottomMargin = dp(13) })

        val candidates = snapshot?.lookup(kind, title).orEmpty()
        val feed = feedMatches(title)
        val own = directSources.forTitle(kind, title)
        val playable = candidates.size + feed.count { it.videoUrl.isNotBlank() } +
            own.size
        text("●  " + playable + " mögliche Direktquelle(n) gefunden · " +
            "Katalogtreffer sind keine Garantie für einen abspielbaren Stream.",
            13f, Ui.FOCUS, 47)

        var first: View? = null
        fun option(label: String, detail: String, action: () -> Unit) {
            val card = FrameLayout(this).apply {
                background = Ui.bg(Ui.PANEL, 14f, context = this@NativeHubActivity)
            }
            val row = Ui.vertical(this).apply {
                setPadding(dp(17), dp(7), dp(14), dp(7))
            }
            row.addView(Ui.text(this, label, 18f, Ui.TEXT, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(38)))
            row.addView(Ui.text(this, detail, 12f, Ui.SOFT).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(26)))
            card.addView(row, FrameLayout.LayoutParams(-1, -1))
            Ui.focusCard(card, 14f, 1.035f) { focused ->
                if (focused && ::focusLabel.isInitialized) {
                    focusLabel.text = "●  " + label.take(66) + " · OK auswählen"
                }
            }
            card.setOnClickListener { action() }
            content.addView(card, Ui.lp(-1, dp(79)).apply {
                bottomMargin = dp(11)
            })
            if (first == null) first = card
        }

        if (candidates.isNotEmpty()) {
            section("Deine IPTV-Quellen")
            candidates.take(20).forEach { source ->
                option("▶  " + source.provider,
                    (when (source.kind) {
                        "itv" -> "Live-TV-Sender"
                        "series" -> "Serie · Episoden beim Anbieter auswählen"
                        else -> "Film · Direkter Anbieterstream"
                    }) + "  ·  " + source.title.take(50)) {
                    openNative(source)
                }
            }
        }
        val directFeeds = feed.filter { it.videoUrl.isNotBlank() }
        if (directFeeds.isNotEmpty()) {
            section("Direkte Videos aus deinen Feeds")
            directFeeds.forEach { entry ->
                option("▶  " + entry.provider, "Öffentlich bereitgestellter Videolink") {
                    play(PlaybackOptions.Direct(entry.videoUrl, entry.title, kind,
                        false, "feed:" + entry.id))
                }
            }
        }
        if (own.isNotEmpty()) {
            section("Deine gespeicherten Medienlinks")
            own.forEach { entry ->
                option("▶  " + entry.provider, "Privat hinterlegter Direktlink") {
                    play(PlaybackOptions.Direct(entry.streamUrl, title, kind,
                        false, "direct:" + entry.id))
                }
            }
        }
        if (playable == 0) {
            section("Noch kein Direktstream für diesen Titel")
            text("Prüfe die erweiterten IPTV-Kataloge oder füge einen vom " +
                "Anbieter bereitgestellten Videolink hinzu. Ein gewöhnliches " +
                "Webseiten-Lesezeichen ist noch kein abspielbarer Stream.",
                14f, Ui.SOFT, 100)
        }
        section("Weitere Möglichkeiten")
        option("＋  Eigenen Direktlink hinzufügen",
            "Unterstützte Video-URLs werden verschlüsselt gespeichert") {
            addDirectSourceDialog(kind, title)
        }
        if (own.isNotEmpty()) {
            option("⚙  Eigene Medienlinks bearbeiten",
                "Nicht mehr gültige Links entfernen") {
                manageDirectSources(kind, title)
            }
        }
        option("⌕  Weitere IPTV-Katalogseiten durchsuchen",
            "Durchsucht mehr Anbieterinhalte als der Startseitenindex") {
            startActivity(Intent(this, UnifiedSearchActivity::class.java)
                .putExtra("prefill_query", title))
        }
        if (feed.any { it.videoUrl.isBlank() }) {
            section("Nur als Webseite verfügbar")
            feed.filter { it.videoUrl.isBlank() }.forEach { entry ->
                option("↗  " + entry.provider,
                    "Externe Anbieter-Seite · keine native Wiedergabe") {
                    openFeedEntry(entry)
                }
            }
        }
        content.addView(Ui.button(this, "←  ZURÜCK ZUM FILM", true) {
            returnToDetail()
        }, Ui.lp(dp(279), dp(51)).apply {
            topMargin = dp(12)
            bottomMargin = dp(23)
        })
        first?.let { focusDetailAction(it) }
    }

    private fun returnToDetail() {
        sourcePickerVisible = false
        when {
            currentTitle != null -> showDetail(currentTitle!!)
            currentNative != null -> showNativeDetail(currentNative!!)
            else -> showPage(page)
        }
    }

    private fun addDirectSourceButtons(kind: String, title: String) {
        val entries = directSources.forTitle(kind, title)
        if (entries.isNotEmpty()) {
            section("Eigene direkte Medienlinks")
            entries.forEach { entry ->
                content.addView(Ui.button(this,
                    "▶ " + entry.provider + " · direkter Medienlink", true) {
                    play(PlaybackOptions.Direct(entry.streamUrl, title, kind,
                        false, "direct:" + entry.id))
                }, Ui.lp(-1, dp(51)).apply { bottomMargin = dp(7) })
            }
        }
        content.addView(Ui.button(this,
            "＋ Streamlink aus meiner Quelle zuordnen", true) {
            addDirectSourceDialog(kind, title)
        }, Ui.lp(dp(351), dp(49)).apply { bottomMargin = dp(11) })
    }

    private fun addDirectSourceDialog(kind: String, title: String) {
        val stored = sites.sites().filter { it.url.startsWith("https://") }
            .sortedWith(compareByDescending<Site> { it.favorite }.thenBy { it.name })
            .take(25)
        val names = stored.map { it.name }.distinct() + "Eigene Quelle"
        AlertDialog.Builder(this).setTitle("Welche deiner Quellen?")
            .setMessage("Ordne einen direkten Stream-Link dem ausgewählten Titel zu. " +
                "Nur vom Anbieter bereitgestellte Medienlinks können nativ abgespielt werden.")
            .setItems(names.toTypedArray()) { _, n ->
                val chosen = names[n]
                directUrlForm(kind, title, chosen)
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun directUrlForm(kind: String, title: String, sourceName: String) {
        val panel = Ui.vertical(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(10))
        }
        val label = EditText(this).apply {
            setSingleLine(true)
            setText(sourceName)
            hint = "Anbieter-/Quellenname"
        }
        val url = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://anbieter.example/film.m3u8"
        }
        panel.addView(label, Ui.lp(-1, dp(57)))
        panel.addView(url, Ui.lp(-1, dp(57)))
        panel.addView(Ui.text(this,
            "Unterstützt direkte HTTPS-Medienadressen wie HLS (.m3u8), " +
                "DASH (.mpd), MP4 oder WebM. Keine Homepage, kein eingebetteter " +
                "DRM-Player. Der Medienlink wird verschlüsselt auf dieser Box gespeichert.",
            12f, Ui.MUTED), Ui.lp(-1, dp(105)))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Direkte Wiedergabe · " + title.take(55))
            .setView(panel).setNegativeButton("Abbrechen", null)
            .setPositiveButton("Speichern", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    directSources.add(kind, title, label.text.toString(), url.text.toString())
                    dialog.dismiss()
                    Toast.makeText(this, "Direkte Quelle gespeichert.",
                        Toast.LENGTH_SHORT).show()
                    when {
                        currentTitle != null -> showDetail(currentTitle!!)
                        currentNative != null -> showNativeDetail(currentNative!!)
                        else -> showPage(page)
                    }
                } catch (error: Exception) {
                    Toast.makeText(this,
                        error.message ?: "Ungültige Video-URL.",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    private fun manageDirectSources(kind: String, title: String) {
        val values = directSources.forTitle(kind, title)
        if (values.isEmpty()) return
        AlertDialog.Builder(this).setTitle("Eigene Streamlinks verwalten")
            .setItems(values.map { it.provider + " · Link entfernen" }.toTypedArray()) { _, n ->
                val source = values[n]
                AlertDialog.Builder(this).setTitle("Diesen Medienlink entfernen?")
                    .setMessage(source.provider + "\n" + title)
                    .setPositiveButton("Entfernen") { _, _ ->
                        directSources.delete(source.id)
                        currentTitle?.let(::showDetail)
                            ?: currentNative?.let(::showNativeDetail)
                    }.setNegativeButton("Abbrechen", null).show()
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun renderOfferPicker(offers: List<NativeMediaSource>, title: String) {
        offers.distinctBy { it.key }.take(16).forEach { offer ->
            content.addView(Ui.button(this,
                "▶ " + offer.provider + " · " + offer.title.take(65), true) {
                openNative(offer)
            }, Ui.lp(-1, dp(53)).apply { bottomMargin = dp(9) })
        }
    }

    private fun openNative(offer: NativeMediaSource) {
        if (offer.m3u != null) {
            startActivity(Intent(this, LiveTvPlayerActivity::class.java)
                .putExtra("channel_id", offer.m3u.id))
            return
        }
        if (!resolving.compareAndSet(false, true)) {
            Toast.makeText(this, "Ein Stream wird bereits vorbereitet.",
                Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Lade Stream von " + offer.provider + " …",
            Toast.LENGTH_SHORT).show()
        io.execute {
            val result = runCatching {
                if (offer.xtream != null) {
                    val account = XtreamStore(this).load()
                        ?: error("Xtream-Zugang ist nicht mehr gespeichert.")
                    val client = XtreamClient(account)
                    client.verify()
                    if (offer.xtream.kind == "series") {
                        val episodes = client.episodes(offer.xtream)
                        PlaybackOptions.Xtream(account, client, episodes)
                    } else PlaybackOptions.Direct(
                        client.url(offer.xtream), offer.title, offer.kind,
                        account.allowHttp, offer.key)
                } else if (offer.mac != null) {
                    val profile = MacPortalStore(this).active()
                        ?.takeIf { it.id == offer.profileId }
                        ?: error("Dieses MAC-Profil ist nicht mehr aktiv. " +
                            "Bitte aktiviere es in der Profilverwaltung.")
                    val client = MacPortalClient(profile.source)
                    client.connect()
                    if (offer.mac.type == "series") {
                        PlaybackOptions.Mac(profile, client, client.episodes(offer.mac))
                    } else PlaybackOptions.Direct(
                        client.playback(offer.mac), offer.title, offer.kind,
                        profile.source.allowHttp, offer.key)
                } else error("Keine native Quelle verfügbar.")
            }
            runOnUiThread {
                resolving.set(false)
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(onSuccess = { choices ->
                    when (choices) {
                        is PlaybackOptions.Direct -> play(choices)
                        is PlaybackOptions.Xtream -> if (choices.episodes.isEmpty()) {
                            warn("Dieses Portal liefert keine unterstützten Serienfolgen.")
                        } else AlertDialog.Builder(this)
                            .setTitle(offer.title + " · Episoden")
                            .setItems(choices.episodes.map { it.name }.toTypedArray()) { _, n ->
                                val episode = choices.episodes[n]
                                val direct = runCatching {
                                    choices.client.url(episode)
                                }.getOrNull()
                                if (direct == null) warn("Diese Episode konnte nicht geöffnet werden.")
                                else play(PlaybackOptions.Direct(
                                    direct, episode.name, "vod",
                                    choices.account.allowHttp, offer.key + ":" + episode.id))
                            }.setNegativeButton("Abbrechen", null).show()
                        is PlaybackOptions.Mac -> if (choices.episodes.isEmpty()) {
                            warn("Dieses Portal liefert keine unterstützten Serienfolgen.")
                        } else AlertDialog.Builder(this)
                            .setTitle(offer.title + " · Episoden")
                            .setItems(choices.episodes.map { it.name }.toTypedArray()) { _, n ->
                                playMacEpisode(offer.key, choices, choices.episodes[n])
                            }.setNegativeButton("Abbrechen", null).show()
                    }
                }, onFailure = { warn(it.message ?: "Der Anbieter ist nicht erreichbar.") })
            }
        }
    }

    private sealed class PlaybackOptions {
        data class Direct(
            val url: String, val title: String, val kind: String,
            val allowHttp: Boolean, val historyKey: String
        ) : PlaybackOptions()
        data class Xtream(
            val account: XtreamSource,
            val client: XtreamClient,
            val episodes: List<XtreamTitle>
        ) : PlaybackOptions()
        data class Mac(
            val profile: MacPortalProfile,
            val client: MacPortalClient,
            val episodes: List<MacPortalMedia>
        ) : PlaybackOptions()
    }

    private fun playMacEpisode(
        parentKey: String, choice: PlaybackOptions.Mac, media: MacPortalMedia
    ) {
        if (!resolving.compareAndSet(false, true)) return
        io.execute {
            val result = runCatching { choice.client.playback(media) }
            runOnUiThread {
                resolving.set(false)
                if (isDestroyed || isFinishing) return@runOnUiThread
                result.fold(onSuccess = { url ->
                    play(PlaybackOptions.Direct(url, media.name, "vod",
                        choice.profile.source.allowHttp,
                        parentKey + ":" + media.id + ":" + media.episode))
                }, onFailure = { warn(it.message ?: "Episode nicht abspielbar.") })
            }
        }
    }

    private fun play(result: PlaybackOptions.Direct) {
        startActivity(Intent(this, LiveTvPlayerActivity::class.java).apply {
            putExtra("direct_stream_url", result.url)
            putExtra("direct_stream_title", result.title)
            putExtra("direct_stream_is_live", result.kind == "itv")
            putExtra("direct_allow_http", result.allowHttp)
            putExtra("history_id", result.historyKey)
            putExtra("history_kind", result.kind)
        })
    }

    private fun warn(message: String) {
        AlertDialog.Builder(this).setTitle("Quelle nicht verfügbar")
            .setMessage(message.take(280))
            .setPositiveButton("OK", null).show()
    }

    @Deprecated("Android TV navigation")
    override fun onBackPressed() {
        if (sourcePickerVisible) returnToDetail()
        else if (nativeDetailVisible) showPage(page)
        else if (page != Page.HOME) showPage(Page.HOME)
        else super.onBackPressed()
    }

    override fun onDestroy() {
        updater.shutdown()
        tmdb.close()
        covers.shutdown()
        io.shutdownNow()
        super.onDestroy()
    }
}
