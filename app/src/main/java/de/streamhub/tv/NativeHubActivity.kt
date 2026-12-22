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
 * StreamHUB 3.3 native TV experience.
 * Browsing and source picking are Android TV-native; provider WebViews remain optional.
 * TMDB metadata is separate from confirmed provider playback eligibility.
 */
class NativeHubActivity : Activity() {
    private enum class Page(val title: String) {
        HOME("Startseite"), MOVIES("Filme"), SERIES("Serien"),
        ANIME("Anime"), LIVE("Live TV"), SEARCH("Suche"),
        WATCHLIST("Meine Liste"), RECENT("Weiterschauen"), SOURCES("Meine Quellen"), WEB("Portale")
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
    private var feedRequestId = 0
    private var recentById: Map<String, WatchEntry> = emptyMap()
    /** Return to the same movie after closing a detail screen with the Back key. */
    private var returnFocusTag: String? = null
    private var detailPrimaryAction: View? = null
    private fun dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN)
        showPage(runCatching { Page.valueOf(intent.getStringExtra("initial_page").orEmpty()) }.getOrDefault(Page.HOME))
        // 4.0 preview: no automatic update prompts from the legacy screens.
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized) {
            reloadIndex(false)
            loadFeeds(false)
        }
    }

    private fun loadFeeds(force: Boolean) {
        val request = ++feedRequestId
        PublicFeedAdapter.refresh(this, force) { entries, _ ->
            if (isDestroyed || isFinishing || request != feedRequestId) return@refresh
            if (feedItems != entries) {
                feedItems = entries
                if (sourcePickerVisible) return@refresh
                if (currentTitle == null && currentNative == null) {
                    rememberFocusedCard()
                    showPage(page, keepLimit = true)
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
                    showPage(page, keepLimit = true)
                }
            }
        }
    }

    private fun rememberFocusedCard() {
        val identifier = currentFocus?.tag as? String ?: return
        if (identifier.startsWith("tmdb:") || identifier.startsWith("native:") ||
            identifier.startsWith("nav:") || identifier.startsWith("hero:") || identifier.startsWith("portal:")) {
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
        window.decorView.findViewWithTag<View>(tag)?.let { target ->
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

    private val compactTv: Boolean get() = resources.configuration.screenHeightDp in 1..479

    private fun shell() {
        recentById = watch.recent(200).associateBy { it.id }
        val root = Ui.horizontal(this).apply {
            setBackgroundColor(Ui.BG)
            clipChildren = false
        }
        setContentView(root)
        val side = Ui.vertical(this).apply {
            setPadding(dp(13), dp(14), dp(13), dp(12))
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xFF17232B.toInt(), 0xFF0D131B.toInt()), 0f)
        }
        root.addView(side, Ui.lp(dp(if (compactTv) 158 else 184), -1))
        side.addView(Ui.text(this, "STREAMHUB", if (compactTv) 17f else 20f, Ui.FOCUS, true),
            Ui.lp(-1, dp(40)))
        val menu = ScrollView(this).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val items = Ui.vertical(this).apply { clipChildren = false }
        menu.addView(items)
        side.addView(menu, LinearLayout.LayoutParams(-1, 0, 1f))
        val labels = listOf(
            Page.HOME to "⌂   Startseite",
            Page.SEARCH to "⌕   Suche",
            Page.MOVIES to "▣   Filme",
            Page.SERIES to "▤   Serien",
            Page.ANIME to "✦   Anime",
            Page.LIVE to "●   Live TV",
            Page.WATCHLIST to "♡   Meine Liste",
            Page.RECENT to "↺   Weiterschauen",
            Page.SOURCES to "◉   Meine Quellen",
            Page.WEB to "◉   Portale"
        )
        var selectedButton: TextView? = null
        labels.forEachIndexed { index, (screen, label) ->
            val button = Ui.navButton(this, label, screen == page) { showPage(screen) }
            button.tag = "nav:" + screen.name
            button.contentDescription = screen.title + if (screen == page) ", aktuelle Seite" else ""
            if (screen == page) selectedButton = button
            items.addView(button, Ui.lp(-1, dp(if (compactTv) 34 else 39)).apply {
                topMargin = dp(if (index == 6 || index == 8) 8 else 1)
                bottomMargin = dp(2)
            })
        }
        side.addView(Ui.navButton(this, "⚙   Einstellungen", false) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("native_entry", true))
        }, Ui.lp(-1, dp(40)))
        side.addView(Ui.text(this, "Version 3.4", 11f, Ui.MUTED), Ui.lp(-1, dp(22)))

        val right = Ui.vertical(this).apply {
            setPadding(dp(21), dp(9), dp(20), 0)
            clipChildren = false
            clipToPadding = false
        }
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        val top = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        heading = Ui.text(this, page.title, 24f, Ui.TEXT, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        top.addView(heading, LinearLayout.LayoutParams(0, dp(45), 1f))
        top.addView(Ui.button(this, "⌕ Suche", true) { showPage(Page.SEARCH) },
            Ui.lp(dp(if (compactTv) 79 else 100), dp(39)).apply { rightMargin = dp(8) })
        top.addView(Ui.button(this, "↻ Quellen", true) {
            reloadIndex(true)
            loadFeeds(true)
            Toast.makeText(this, "Aktualisiere verbundene Kataloge …",
                Toast.LENGTH_SHORT).show()
        }, Ui.lp(dp(if (compactTv) 90 else 110), dp(39)))
        right.addView(top, Ui.lp(-1, dp(52)))
        focusLabel = Ui.text(this, " ", 12f, Ui.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
        }
        right.addView(focusLabel, Ui.lp(-1, dp(24)))
        val pane = ScrollView(this).apply {
            isFocusable = false
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        content = Ui.vertical(this).apply {
            setPadding(dp(5), dp(7), dp(7), dp(32))
            clipChildren = false
            clipToPadding = false
        }
        pane.addView(content)
        right.addView(pane, LinearLayout.LayoutParams(-1, 0, 1f))
        selectedButton?.requestFocus()
    }

    private fun text(value: String, size: Float = 14f, color: Int = Ui.SOFT, height: Int = 55) {
        content.addView(Ui.text(this, value, size, color).apply {
            minHeight = dp(height)
            setPadding(0, dp(4), 0, dp(4))
        }, Ui.lp(-1, -2))
    }

    private fun section(value: String) {
        content.addView(Ui.text(this, value, 21f, Ui.TEXT, true),
            Ui.lp(-1, -2).apply { topMargin = dp(15); bottomMargin = dp(8) })
    }

    private fun nativeArt(item: NativeMediaSource): String =
        listOf(item.mac?.image.orEmpty(), item.xtream?.raw?.optString("cover").orEmpty(),
            item.xtream?.raw?.optString("stream_icon").orEmpty(), item.m3u?.logo.orEmpty())
            .firstOrNull { it.startsWith("https://") } ?: ""

    /**
     * Shared cinematic surface for the home and title details.
     * Real configured artwork is optional; the local background is always available.
     * Content height is measured rather than clipping long titles at a fixed height.
     */
    private fun cinemaHero(
        name: String, metadata: String, summary: String, category: String,
        artwork: ((ImageView) -> Unit)?,
        primary: TextView, secondary: TextView?
    ) {
        val hero = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 18f, context = this@NativeHubActivity)
            clipToOutline = true
            minimumHeight = dp(if (compactTv) 252 else 310)
        }
        hero.addView(CinematicArtwork(this, name, category, hero = true),
            FrameLayout.LayoutParams(-1, -1))
        artwork?.let { load ->
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            hero.addView(image, FrameLayout.LayoutParams(-1, -1))
            load(image)
        }
        hero.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0xFA0B1017.toInt(), 0xDA0B1017.toInt(), 0x600B1017, 0x100B1017),
                18f)
        }, FrameLayout.LayoutParams(-1, -1))
        hero.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x000B1017, 0x000B1017, 0xE60B1017.toInt()),
                0f, GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val body = Ui.vertical(this).apply {
            minimumHeight = dp(if (compactTv) 252 else 310)
            gravity = Gravity.BOTTOM
            setPadding(dp(20), dp(22), dp(20), dp(18))
            clipChildren = false
        }
        val headlineRow = Ui.horizontal(this)
        val headline = Ui.vertical(this)
        headline.addView(Ui.text(this, metadata, 13f, Ui.FOCUS, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, -2))
        headline.addView(Ui.text(this, name, if (compactTv) 28f else 37f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, -2).apply { topMargin = dp(5); bottomMargin = dp(6) })
        if (summary.isNotBlank()) {
            headline.addView(Ui.text(this, summary, if (compactTv) 14f else 15f, Ui.SOFT).apply {
                maxLines = if (compactTv) 2 else 3
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, -2))
        }
        headlineRow.addView(headline, LinearLayout.LayoutParams(0, -2, 0.72f))
        headlineRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 0.28f))
        body.addView(headlineRow, Ui.lp(-1, -2))
        val actions = Ui.horizontal(this).apply { clipChildren = false }
        actions.addView(primary, LinearLayout.LayoutParams(0, dp(50), 1f).apply {
            rightMargin = dp(if (secondary == null) 0 else 10)
        })
        if (secondary != null) actions.addView(secondary, LinearLayout.LayoutParams(0, dp(50), 1f))
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, if (secondary == null) 1f else 0.45f))
        body.addView(actions, Ui.lp(-1, -2).apply { topMargin = dp(16) })
        hero.addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        content.addView(hero, Ui.lp(-1, -2).apply { bottomMargin = dp(5) })
    }

    private fun home() {
        val loaded = snapshot
        val recent = watch.recent(12)
        val featured = recent.firstNotNullOfOrNull { entry ->
            loaded?.entries?.firstOrNull { it.key == entry.id && it.kind == "vod" && it.playable }
        } ?: loaded?.entries?.firstOrNull { it.kind == "vod" && it.playable }
            ?: loaded?.entries?.firstOrNull { it.kind == "series" && it.playable }
        val resume = featured?.let { watch.get(it.key) }?.positionMs ?: 0L
        val primary = Ui.primaryButton(this, if (featured == null) "Filme entdecken"
            else if (resume > 10_000L) "▶ Weiterschauen" else "▶ Ansehen") {
            if (featured == null) showPage(Page.MOVIES)
            else {
                returnFocusTag = "hero:primary"
                showNativeDetail(featured)
            }
        }.apply { tag = "hero:primary" }
        val secondary = Ui.button(this, if (featured == null) "Quellen verbinden" else
            if (watch.get(featured.key)?.favorite == true) "♥ Gemerkt" else "♡ Merken") {
            if (featured == null) showPage(Page.SOURCES)
            else {
                watch.setFavorite(featured.key, featured.title, featured.kind)
                returnFocusTag = "hero:secondary"
                showPage(Page.HOME, keepLimit = true)
            }
        }.apply { tag = "hero:secondary" }
        val url = featured?.let(::nativeArt).orEmpty()
        cinemaHero(
            featured?.title ?: "Deine Mediathek",
            featured?.let { (if (it.kind == "series") "Serie" else "Film") + " · " + it.provider }
                ?: "Filme · Serien · Live TV",
            if (featured != null) "Direkt aus deinen verbundenen Quellen."
            else "Entdecke Titel oder verbinde deine eigenen Medienanbieter.",
            if (featured?.kind == "series") "Serien" else "Filme",
            if (url.isNotBlank()) ({ image: ImageView -> covers.loadInto(image, url) }) else null,
            primary, secondary
        )
        if (loaded == null) focusLabel.text = "Medienquellen werden geladen …"
        else focusLabel.text = "${loaded.byKind("vod").size} Filme · ${loaded.byKind("series").size} Serien · ${loaded.byKind("itv").size} Sender"

        val grouped = recent.mapNotNull { entry ->
            loaded?.entries?.firstOrNull { it.key == entry.id && it.kind != "itv" }
        }.take(8)
        if (grouped.isNotEmpty()) {
            section("Weiterschauen")
            nativeRail(grouped, 8)
        }
        sourcesShelf()
        if (tmdb.hasCredential()) {
            tmdbShelf("Filme entdecken", "/movie/popular", "movie")
            tmdbShelf("Serien entdecken", "/tv/popular", "tv")
            tmdbShelf("Anime entdecken", "/discover/tv", "tv",
                mapOf("with_genres" to "16", "with_original_language" to "ja",
                    "sort_by" to "popularity.desc", "include_adult" to "false"))
        } else tmdbKeyNotice()

        if (feedItems.isNotEmpty()) {
            section("Aus deinen Feeds")
            feedRail(feedItems.take(12))
        }
    }

    private fun sourcesShelf() {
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
                section("Filme aus deiner Mediathek")
                nativeRail(films, 12)
            }
            if (series.isNotEmpty()) {
                section("Serien aus deiner Mediathek")
                nativeRail(series, 12)
            }
            val channels = snapshot.byKind("itv").take(12)
            if (channels.isNotEmpty()) {
                section("Live TV")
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
        val cards = mutableListOf<View>()
        fun tile(title: String, description: String, button: String, action: () -> Unit) {
            val card = FrameLayout(this).apply {
                background = Ui.bg(Ui.PANEL, 14f, Ui.BORDER, this@NativeHubActivity)
                clipToOutline = true
                contentDescription = "$title. $description. $button"
            }
            val column = Ui.vertical(this).apply {
                setPadding(dp(15), dp(12), dp(15), dp(12))
            }
            column.addView(Ui.text(this, title, 19f, Ui.TEXT, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(33)))
            column.addView(Ui.text(this, description, 13f, Ui.SOFT).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            column.addView(Ui.text(this, button + "  ›", 13f, Ui.FOCUS, true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, Ui.lp(-1, dp(36)))
            card.addView(column, FrameLayout.LayoutParams(-1, -1))
            Ui.focusCard(card, 14f, 1.035f)
            card.setOnClickListener { action() }
            cards.add(card)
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
        tile("Portal-Kataloge", "Einzelne Portalansichten, verknüpfte Feeds und Webvorschauen.",
            "Portale öffnen") { showPage(Page.WEB) }
        tile("App & Updates", "Offizielle StreamHUB-Updates und weitere Einstellungen",
            "Weitere Einstellungen") {
            startActivity(Intent(this, MainActivity::class.java).putExtra("native_entry", true))
        }
        val columns = if (resources.configuration.screenWidthDp >= 880) 2 else 1
        cards.chunked(columns).forEach { group ->
            val row = Ui.horizontal(this).apply { clipChildren = false; clipToPadding = false }
            group.forEach { card ->
                row.addView(card, LinearLayout.LayoutParams(0, dp(145), 1f).apply {
                    rightMargin = dp(12)
                })
            }
            repeat(columns - group.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            content.addView(row, Ui.lp(-1, dp(158)))
        }
    }

    private fun websites() {
        val list = sites.sites().sortedWith(compareByDescending<Site> { it.favorite }
            .thenBy { it.section.ordinal }.thenBy { it.name })
        val profiles = PublicFeedStore(this).profiles()
        val linked = profiles.filter { it.enabled && it.siteId.isNotBlank() }.groupBy { it.siteId }
        section("Deine Portal-Kataloge")
        text(list.size.toString() + " Portale · " + linked.size + " mit aktivem Feed. " +
            "Jedes Portal öffnet eine eigene native Katalogansicht. Ein Weblink allein ist kein bestätigter Stream.",
            14f, Ui.SOFT, 50)
        content.addView(Ui.button(this, "Native Feeds verwalten", true) {
            startActivity(Intent(this, PublicFeedActivity::class.java))
        }, Ui.lp(-1, dp(48)).apply { bottomMargin = dp(8) })
        if (feedItems.isNotEmpty()) {
            section("Titel aus verbundenen Feeds")
            feedRail(feedItems.take(24))
        }
        val already = list.flatMap { site -> covers.cachedPreview(site)?.entries.orEmpty().map { site to it } }.take(12)
        if (already.isNotEmpty()) {
            section("Öffentliche Vorschauen")
            showWebPreviews(content, already)
        }
        val cols = if (compactTv) 3 else 4
        for (group in list.groupBy { it.section }) {
            section(group.key.label)
            group.value.chunked(cols).forEach { chunk ->
                val row = Ui.horizontal(this).apply { clipChildren = false; clipToPadding = false }
                chunk.forEach { site ->
                    row.addView(webCard(site, linked[site.id].orEmpty().size), LinearLayout.LayoutParams(0, dp(138), 1f)
                        .apply { rightMargin = dp(12); bottomMargin = dp(12) })
                }
                repeat(cols - chunk.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, dp(138), 1f).apply { rightMargin = dp(12) })
                }
                content.addView(row, Ui.lp(-1, dp(155)))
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
        openPortal(site, preview.pageUrl)
    }

    private fun webCard(site: Site, activeFeeds: Int): View {
        val tile = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 15f, context = this@NativeHubActivity)
            clipToOutline = true
            tag = "portal:" + site.id
        }
        tile.addView(CinematicArtwork(this, site.name, site.section.label),
            FrameLayout.LayoutParams(-1, -1))
        tile.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x44101026, 0xF1080E1A.toInt()), 15f,
                GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val labels = Ui.vertical(this).apply { setPadding(dp(11), dp(10), dp(10), dp(10)) }
        labels.addView(Ui.text(this, site.name, 16f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, -2))
        val status = when {
            activeFeeds > 0 -> "$activeFeeds Feed(s) aktiv"
            SourceSearchRouter.validHomepage(site) == null -> "Adresse fehlt"
            else -> "Webquelle · kein Feed"
        }
        labels.addView(Ui.text(this, status, 11f, if (activeFeeds > 0) Ui.FOCUS else Ui.SOFT).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(35)))
        tile.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        Ui.focusCard(tile, 15f)
        tile.setOnClickListener {
            returnFocusTag = tile.tag as String
            openPortal(site)
        }
        return tile
    }

    private fun openPortal(site: Site, previewUrl: String? = null, feedId: String? = null) {
        startActivity(Intent(this, PortalCatalogActivity::class.java).apply {
            putExtra("site_id", site.id)
            if (previewUrl != null) putExtra("preview_url", previewUrl)
            if (feedId != null) putExtra("feed_id", feedId)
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
            row.addView(tmdbCard(film), Ui.lp(dp(if (compactTv) 133 else 158), dp(if (compactTv) 195 else 235)).apply {
                rightMargin = dp(15)
            })
        }
        scroll.addView(row)
        host.addView(scroll, Ui.lp(-1, dp(if (compactTv) 226 else 266)))
        restoreCardFocus()
    }

    private fun tmdbCard(item: CatalogTitle): View {
        val card = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 14f, context = this@NativeHubActivity)
            clipToOutline = true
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
                intArrayOf(0x000B1017, 0x190B1017, 0xF50B1017.toInt()),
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
        Ui.focusCard(card, 14f, 1.055f) { focused ->
            if (focused && ::focusLabel.isInitialized) {
                focusLabel.text = "" + item.name.take(57) +
                    ""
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
            Ui.focusCard(card, 15f, 1.055f) { focus ->
                if (focus && ::focusLabel.isInitialized) {
                    focusLabel.text = "" + entry.title.take(56) +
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
        val profile = PublicFeedStore(this).profiles().firstOrNull { it.id == entry.profileId && it.enabled }
        if (profile == null) {
            warn("Dieser Feed ist nicht mehr aktiv.")
            loadFeeds(true)
            return
        }
        val linkedSite = profile.siteId.takeIf { it.isNotBlank() }?.let { id -> sites.sites().firstOrNull { it.id == id } }
        if (linkedSite != null) { openPortal(linkedSite, feedId = entry.id); return }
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
                        putExtra("direct_stream_mime", entry.videoMime)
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
        val activeIds = PublicFeedStore(this).profiles().filter { it.enabled }.map { it.id }.toSet()
        return feedItems.filter {
            it.profileId in activeIds && NativeSourceIndex.normalized(it.title) == target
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
        val tileHeight = if (isLive) 128 else if (compactTv) 195 else 235
        val tileWidth = if (isLive) 210 else if (compactTv) 133 else 158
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
            val tileHeight = if (four.firstOrNull()?.kind == "itv") 128 else if (compactTv) 190 else 230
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
            clipToOutline = true
        }
        card.addView(CinematicArtwork(this, item.title,
            if (item.kind == "series") "Serien" else if (item.kind == "itv") "Home" else "Filme"),
            FrameLayout.LayoutParams(-1, -1))
        card.addView(View(this).apply {
            background = Ui.gradient(this@NativeHubActivity,
                intArrayOf(0x000B1017, 0x150B1017, 0xF50B1017.toInt()),
                14f, GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val label = Ui.vertical(this).apply {
            setPadding(dp(12), dp(8), dp(10), dp(12))
        }
        label.addView(Ui.text(this, item.title, 17f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, -2).apply { bottomMargin = dp(4) })
        val sourceCount = snapshot?.lookup(item.kind, item.title)?.size ?: 1
        label.addView(Ui.text(this,
            if (sourceCount > 1) "$sourceCount Quellen" else item.provider, 12f, Ui.SOFT).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, dp(24)))
        val progress = recentById[item.key]
        if (item.kind != "itv" && progress != null && progress.durationMs > 0L && progress.positionMs > 0L) {
            val fraction = (progress.positionMs.toDouble() / progress.durationMs).coerceIn(0.0, 1.0).toFloat()
            val track = Ui.horizontal(this).apply {
                background = Ui.bg(0xFF404B55.toInt(), 3f, context = this@NativeHubActivity)
                clipToOutline = true
            }
            track.addView(View(this).apply { setBackgroundColor(Ui.FOCUS) },
                LinearLayout.LayoutParams(0, -1, fraction))
            track.addView(View(this), LinearLayout.LayoutParams(0, -1, 1f - fraction))
            label.addView(track, Ui.lp(-1, dp(4)).apply { topMargin = dp(6) })
        }
        card.addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val mediaArt = nativeArt(item)
        if (mediaArt.startsWith("https://")) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            card.addView(image, 1, FrameLayout.LayoutParams(-1, -1))
            covers.loadInto(image, mediaArt)
        }
        card.tag = "native:" + item.key
        Ui.focusCard(card, 14f, 1.055f) { focused ->
            if (focused && ::focusLabel.isInitialized) {
                val count = snapshot?.lookup(item.kind, item.title)?.size ?: 1
                focusLabel.text = "" + item.title.take(52) +
                    "  ·  " + count + " Quelle(n)"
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
        heading.text = if (item.kind == "itv") "Senderdetails" else "Titeldetails"
        val kind = when (item.kind) {
            "itv" -> "Live TV"
            "series" -> "Serie"
            else -> "Film"
        }
        val matches = snapshot?.lookup(item.kind, item.title).orEmpty().ifEmpty { listOf(item) }
        val progress = watch.get(item.key)
        val primary = Ui.primaryButton(this, if (item.kind != "itv" &&
            (progress?.positionMs ?: 0L) > 10_000L) "▶ Weiterschauen" else "▶ Quelle wählen") {
            chooseMySource(item.kind, item.title)
        }
        val favorite = Ui.button(this, if (progress?.favorite == true) "♥ Gemerkt" else "♡ Merken") {
            watch.setFavorite(item.key, item.title, item.kind)
            showNativeDetail(item)
        }
        val art = nativeArt(item)
        cinemaHero(item.title, kind + " · " + item.provider,
            matches.size.toString() + " Katalogquelle(n). Wiedergabe abhängig vom Anbieter.",
            if (item.kind == "series") "Serien" else "Filme",
            if (art.isNotBlank()) ({ image: ImageView -> covers.loadInto(image, art) }) else null,
            primary, favorite)
        focusDetailAction(primary)
        section("Weitere Optionen")
        content.addView(Ui.button(this, "＋ Weitere Quelle hinzufügen", true) {
            addDirectSourceDialog(item.kind, item.title)
        }, Ui.lp(-1, dp(48)).apply { bottomMargin = dp(8) })
        content.addView(Ui.button(this, "← Zurück zur Übersicht", true) {
            showPage(page)
        }, Ui.lp(-1, dp(48)))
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
        heading.text = "Titeldetails"
        val kind = if (title.kind == "movie") "vod" else "series"
        val streamCount = snapshot?.lookup(kind, title.name).orEmpty().size +
            feedMatches(title.name).count { it.videoUrl.isNotBlank() } +
            directSources.forTitle(kind, title.name).size
        val primary = Ui.primaryButton(this, "▶ Quelle wählen") { chooseMySource(kind, title.name) }
        val secondary = Ui.button(this, "＋ Quelle hinzufügen") { addDirectSourceDialog(kind, title.name) }
        val rating = "%.1f".format(java.util.Locale.GERMANY, title.rating)
        cinemaHero(title.name, listOf(if (title.kind == "movie") "Film" else "Serie",
            title.year, "★ " + rating + "/10 · TMDB").filter { it.isNotBlank() }.joinToString(" · "),
            if (streamCount > 0) "$streamCount mögliche Medienquellen in deinen Verbindungen."
                else "Noch keine passende Direktquelle gefunden.",
            if (title.kind == "movie") "Filme" else "Serien",
            { image ->
                if (title.backdrop.isNotBlank()) TmdbArtwork.load(image, title.backdrop, backdrop = true)
                else TmdbArtwork.load(image, title.poster)
            }, primary, secondary)
        focusDetailAction(primary)
        section("Beschreibung")
        text(title.summary.ifBlank { "Keine Beschreibung verfügbar." }, 15f, Ui.SOFT, 50)
        text("TMDB liefert Metadaten; die Zuordnung nach Titel bestätigt keine Abspielbarkeit.",
            12f, Ui.MUTED, 38)
        section("Weitere Optionen")
        content.addView(Ui.button(this, "Weitere IPTV-Kataloge durchsuchen", true) {
            startActivity(Intent(this, UnifiedSearchActivity::class.java)
                .putExtra("prefill_query", title.name))
        }, Ui.lp(-1, dp(49)).apply { bottomMargin = dp(9) })
        content.addView(Ui.button(this, "Webseiten manuell nach Titel durchsuchen", true) {
            startActivity(Intent(this, SourceDirectoryActivity::class.java).apply {
                putExtra("title", title.name)
                putExtra("kind", title.kind)
                putExtra("year", title.year)
                putExtra("tmdb_id", title.id)
            })
        }, Ui.lp(-1, dp(49)).apply { bottomMargin = dp(10) })
        content.addView(Ui.button(this, "⌂ Zurück zur Übersicht", true) {
            showPage(page)
        }, Ui.lp(-1, dp(49)))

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
                        false, "feed:" + entry.id, entry.videoMime))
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
            val allowHttp: Boolean, val historyKey: String, val mime: String = ""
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
            putExtra("direct_stream_mime", result.mime)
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
