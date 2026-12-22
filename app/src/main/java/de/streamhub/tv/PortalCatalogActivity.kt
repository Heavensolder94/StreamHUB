package de.streamhub.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.graphics.drawable.GradientDrawable

/**
 * One remote-friendly catalog for every configured portal. Metadata previews
 * are separate from explicitly published, user-connected media feeds.
 */
class PortalCatalogActivity : Activity() {
    private val sites by lazy { SiteStore(this) }
    private val feeds by lazy { PublicFeedStore(this) }
    private val covers by lazy { WebsiteCovers(this) }
    private val watch by lazy { WatchStateStore(this) }
    private lateinit var site: Site
    private lateinit var content: LinearLayout
    private lateinit var feedHost: LinearLayout
    private lateinit var previewHost: LinearLayout
    private var generation = 0
    private var selectedFeed: PublicFeedEntry? = null
    private var selectedPreview: DiscoveredCover? = null
    private var restoreTag: String? = null
    private var firstResume = true
    private var requestedPreview: String? = null
    private var requestedFeed: String? = null
    private fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        requestedPreview = intent.getStringExtra("preview_url")
        requestedFeed = intent.getStringExtra("feed_id")
        val id = intent.getStringExtra("site_id").orEmpty()
        val found = sites.sites().firstOrNull { it.id == id }
        if (found == null) { finish(); return }
        site = found
        val preview = covers.cachedPreview(site)?.entries?.firstOrNull { it.pageUrl == requestedPreview }
        if (preview != null) showPreview(preview) else showCatalog()
    }

    override fun onResume() {
        super.onResume()
        if (!::site.isInitialized || isFinishing) return
        if (firstResume) { firstResume = false; return }
        val fresh = sites.sites().firstOrNull { it.id == site.id }
        if (fresh == null) { finish(); return }
        site = fresh
        val entry = selectedFeed
        if (entry != null && activeProfile(entry)) showFeed(entry)
        else if (selectedPreview != null) showPreview(selectedPreview!!)
        else showCatalog()
    }

    private fun shell(title: String) {
        generation++
        val root = Ui.vertical(this).apply {
            setBackgroundColor(Ui.BG)
            setPadding(dp(20), dp(12), dp(20), dp(8))
            clipChildren = false
        }
        val bar = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        bar.addView(Ui.text(this, title, 23f, Ui.TEXT, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, dp(45), 1f))
        val back = Ui.button(this, "← Zurück", true) { onBackPressed() }
        bar.addView(back, Ui.lp(dp(105), dp(42)))
        root.addView(bar, Ui.lp(-1, dp(54)))
        val scroll = ScrollView(this).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        content = Ui.vertical(this).apply {
            setPadding(dp(5), dp(5), dp(5), dp(26))
            clipChildren = false
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        back.requestFocus()
    }

    private fun label(host: LinearLayout, value: String, size: Float = 14f, color: Int = Ui.SOFT) {
        host.addView(Ui.text(this, value, size, color).apply {
            setPadding(dp(2), dp(4), dp(2), dp(6))
        }, Ui.lp(-1, -2))
    }

    private fun heading(host: LinearLayout, title: String) {
        host.addView(Ui.text(this, title, 20f, Ui.TEXT, true),
            Ui.lp(-1, -2).apply { topMargin = dp(15); bottomMargin = dp(9) })
    }

    private fun action(host: LinearLayout, title: String, primary: Boolean = false, callback: () -> Unit): TextView {
        val button = if (primary) Ui.primaryButton(this, title, callback) else Ui.button(this, title, false, callback)
        host.addView(button, Ui.lp(-1, dp(49)).apply { bottomMargin = dp(8) })
        return button
    }

    private fun showCatalog(force: Boolean = false) {
        selectedFeed = null
        selectedPreview = null
        shell(site.name)
        val current = generation
        val homepage = SourceSearchRouter.validHomepage(site)?.takeIf { PublicFeedAdapter.safeHttps(it) }
        val profiles = feeds.profiles().filter { PortalFeedPolicy.belongsTo(site.id, it.siteId) }
        val enabled = profiles.filter { it.enabled }
        label(content, "Portal-Katalog · " + site.section.label, 14f, Ui.FOCUS)
        if (site.sourceKind != SourceKind.OFFIZIELLER_DIENST)
            label(content, "Anbieter und Nutzungsrechte nicht verifiziert.", 12f, Ui.MUTED)
        val actions = Ui.horizontal(this).apply { clipChildren = false }
        val configure = Ui.primaryButton(this, "Feeds verwalten") {
            startActivity(Intent(this, PublicFeedActivity::class.java).putExtra("site_id", site.id))
        }
        actions.addView(configure, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(9) })
        actions.addView(Ui.button(this, if (homepage != null) "↗ Webseite" else "Webadresse eintragen") {
            if (homepage != null) openOriginal(site.name, homepage) else editHomepage()
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(9) })
        actions.addView(Ui.button(this, "↻ Katalog", true) { showCatalog(true) },
            LinearLayout.LayoutParams(0, dp(48), 0.8f))
        content.addView(actions, Ui.lp(-1, -2).apply { bottomMargin = dp(10) })
        heading(content, "Verbundene Medien-Feeds")
        feedHost = Ui.vertical(this).apply { clipChildren = false }
        content.addView(feedHost, Ui.lp(-1, -2))
        if (enabled.isEmpty()) {
            label(feedHost, if (profiles.isEmpty())
                "Noch keine veröffentlichte Feed-Schnittstelle verbunden."
                else "Alle verbundenen Feeds sind deaktiviert. Aktiviere sie in der Feed-Verwaltung.")
            if (profiles.isEmpty()) label(feedHost, "Direkte Videowiedergabe ist erst nach Verbindung eines geeigneten Anbieter-Feeds möglich.", 12f, Ui.MUTED)
        } else {
            label(feedHost, "Lade " + enabled.size + " aktive Feeds …", 13f, Ui.FOCUS)
            PublicFeedAdapter.refreshSite(this, site.id, force) { items, errors ->
                if (current != generation || isDestroyed || isFinishing) return@refreshSite
                feedHost.removeAllViews()
                val activeIds = feeds.profiles().filter { it.siteId == site.id && it.enabled }.map { it.id }.toSet()
                val entries = items.filter { it.profileId in activeIds }
                label(feedHost, "${entries.size} Titel · ${entries.count { it.videoUrl.isNotBlank() }} mit veröffentlichtem Videolink",
                    13f, Ui.FOCUS)
                if (errors.isNotEmpty()) label(feedHost, errors.take(3).joinToString("\n"), 12f, Ui.MUTED)
                val requested = requestedFeed
                requestedFeed = null
                if (requested != null) {
                    entries.firstOrNull { it.id == requested }?.let { showFeed(it); return@refreshSite }
                }
                if (entries.isEmpty()) label(feedHost, "Keine Titel gefunden. Prüfe Feed-Adresse und Erreichbarkeit.")
                else feedGrid(entries)
                restoreFocus()
            }
        }
        heading(content, "Öffentliche Vorschau")
        previewHost = Ui.vertical(this).apply { clipChildren = false }
        content.addView(previewHost, Ui.lp(-1, -2))
        renderPreviews(covers.cachedPreview(site))
        if (restoreTag == null) configure.requestFocus() else restoreFocus()
    }

    private fun renderPreviews(result: SiteCovers?) {
        previewHost.removeAllViews()
        if (!PublicFeedAdapter.safeHttps(site.url)) {
            label(previewHost, "Keine gültige HTTPS-Webadresse hinterlegt.")
            action(previewHost, "Webadresse eintragen") { editHomepage() }
            return
        }
        if (result == null) label(previewHost, "Vorschau noch nicht geladen. Auf Wunsch werden öffentliche Titeldaten und ausdrücklich deklarierte Feeds geprüft.")
        else if (result.failed) label(previewHost, "Die öffentliche Vorschau konnte nicht geladen werden. Die Webseite bleibt separat verfügbar.", 13f, Ui.MUTED)
        else if (result.entries.isEmpty()) label(previewHost, "Keine unterstützten öffentlichen Titelbilder gefunden.", 13f, Ui.MUTED)
        action(previewHost, if (result == null) "Öffentliche Vorschau laden" else "Vorschau erneut prüfen") {
            val current = generation
            previewHost.removeAllViews()
            label(previewHost, "Prüfe öffentliche Metadaten …", 13f, Ui.FOCUS)
            covers.request(site, true) { loaded ->
                if (!isDestroyed && !isFinishing && generation == current) renderPreviews(loaded)
            }
        }
        val declared = result?.declaredFeeds.orEmpty()
        if (declared.isNotEmpty()) {
            heading(previewHost, "Vom Portal deklarierte Feed-Links")
            val known = feeds.profiles().filter { it.siteId == site.id }.map { it.url }.toSet()
            declared.forEach { feed ->
                if (feed.url in known) label(previewHost, feed.title + " · verbunden", 13f, Ui.FOCUS)
                else action(previewHost, "＋ " + feed.title) { confirmFeed(feed) }
            }
        }
        val items = result?.entries.orEmpty().filter {
            PublicFeedAdapter.safeHttps(it.pageUrl) && PublicFeedAdapter.safeHttps(it.imageUrl)
        }
        if (items.isNotEmpty()) {
            label(previewHost, "Vorschautitel sind keine bestätigten Streams.", 12f, Ui.MUTED)
            grid(previewHost, items.map { item ->
                card(item.title, item.imageUrl, "↗ Webvorschau", "preview:" + item.pageUrl) { showPreview(item) }
            })
        }
    }

    private fun confirmFeed(feed: DiscoveredFeed) {
        AlertDialog.Builder(this).setTitle("Feed verbinden?")
            .setMessage("Dieser Link wurde vom Portal als RSS-, Atom- oder JSON-Feed deklariert. Bestätige, dass du diese Schnittstelle nutzen darfst.")
            .setNegativeButton("Abbrechen", null)
            .setPositiveButton("Verbinden") { _, _ ->
                runCatching { feeds.upsert(feed.title, feed.url, siteId = site.id) }
                    .onSuccess { showCatalog(true) }
                    .onFailure { Toast.makeText(this, it.message ?: "Feed konnte nicht gespeichert werden.", Toast.LENGTH_LONG).show() }
            }.show()
    }

    private fun feedGrid(entries: List<PublicFeedEntry>) {
        val holder = Ui.vertical(this).apply { clipChildren = false }
        feedHost.addView(holder, Ui.lp(-1, -2))
        var offset = 0
        fun next() {
            if (holder.childCount > 0) {
                val last = holder.getChildAt(holder.childCount - 1)
                if (last.tag == "load_more") holder.removeView(last)
            }
            val batch = entries.drop(offset).take(60)
            grid(holder, batch.map { entry ->
                card(entry.title, entry.coverUrl, if (entry.videoUrl.isNotBlank()) "▶ Videolink" else "↗ Webseite",
                    "feed:" + entry.id) { showFeed(entry) }
            })
            offset += batch.size
            if (offset < entries.size) {
                action(holder, "Weitere Titel · " + (entries.size - offset) + " verbleibend") { next() }
                    .apply { tag = "load_more" }
            }
        }
        next()
    }

    private fun grid(host: LinearLayout, cards: List<View>) {
        val cols = if (resources.configuration.screenWidthDp >= 880) 5 else 3
        cards.chunked(cols).forEach { batch ->
            val row = Ui.horizontal(this).apply { clipChildren = false; clipToPadding = false }
            batch.forEach { item ->
                row.addView(item, LinearLayout.LayoutParams(0, dp(205), 1f).apply { rightMargin = dp(10) })
            }
            repeat(cols - batch.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { rightMargin = dp(10) }) }
            host.addView(row, Ui.lp(-1, dp(224)))
        }
    }

    private fun card(title: String, imageUrl: String, type: String, tagValue: String, click: () -> Unit): View {
        val card = FrameLayout(this).apply {
            background = Ui.bg(Ui.PANEL, 12f, context = this@PortalCatalogActivity)
            clipToOutline = true
            tag = tagValue
            contentDescription = title + ", " + type
        }
        card.addView(CinematicArtwork(this, title, site.section.label), FrameLayout.LayoutParams(-1, -1))
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(poster, FrameLayout.LayoutParams(-1, -1))
        covers.loadInto(poster, imageUrl)
        card.addView(View(this).apply {
            background = Ui.gradient(this@PortalCatalogActivity,
                intArrayOf(0x000B1017, 0x300B1017, 0xF50B1017.toInt()), 12f,
                GradientDrawable.Orientation.TOP_BOTTOM)
        }, FrameLayout.LayoutParams(-1, -1))
        val labels = Ui.vertical(this).apply { setPadding(dp(9), 0, dp(9), dp(9)) }
        labels.addView(Ui.text(this, title, 15f, Ui.TEXT, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, Ui.lp(-1, -2))
        labels.addView(Ui.text(this, type, 11f, Ui.FOCUS), Ui.lp(-1, dp(25)))
        card.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        Ui.focusCard(card, 12f, 1.045f)
        card.setOnClickListener {
            restoreTag = tagValue
            click()
        }
        return card
    }

    private fun restoreFocus() {
        val tagValue = restoreTag ?: return
        content.findViewWithTag<View>(tagValue)?.let { target ->
            restoreTag = null
            target.post { if (target.isAttachedToWindow) target.requestFocus() }
        }
    }

    private fun detail(title: String, imageUrl: String, summary: String) {
        val row = Ui.horizontal(this).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = Ui.bg(Ui.PANEL, 14f, context = this@PortalCatalogActivity)
        }
        val photo = FrameLayout(this)
        photo.addView(CinematicArtwork(this, title, site.section.label), FrameLayout.LayoutParams(-1, -1))
        val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        photo.addView(art, FrameLayout.LayoutParams(-1, -1))
        covers.loadInto(art, imageUrl)
        row.addView(photo, Ui.lp(dp(145), dp(210)).apply { rightMargin = dp(16) })
        val labels = Ui.vertical(this)
        label(labels, site.name, 14f, Ui.FOCUS)
        label(labels, title, 26f, Ui.TEXT)
        label(labels, summary, 15f)
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(row, Ui.lp(-1, -2).apply { bottomMargin = dp(16) })
    }

    private fun activeProfile(item: PublicFeedEntry): Boolean = feeds.profiles().any {
        it.id == item.profileId && it.siteId == site.id && it.enabled
    }

    private fun showFeed(entry: PublicFeedEntry) {
        if (!activeProfile(entry)) { showCatalog(); return }
        selectedFeed = entry
        selectedPreview = null
        shell(site.name)
        detail(entry.title, entry.coverUrl, entry.description.ifBlank { "Vom Anbieter veröffentlichter Feedeintrag." })
        val allowed = PublicFeedAdapter.safeHttps(entry.videoUrl) &&
            PortalFeedPolicy.videoMime(entry.videoMime) != null
        var primary: TextView? = null
        if (allowed) {
            val progress = watch.get("feed:" + entry.id)?.positionMs ?: 0L
            primary = action(content, if (progress > 10_000L) "▶ Weiterschauen" else "▶ In StreamHUB abspielen", true) {
                if (!activeProfile(entry)) { showCatalog(); return@action }
                startActivity(Intent(this, LiveTvPlayerActivity::class.java).apply {
                    putExtra("direct_stream_url", entry.videoUrl)
                    putExtra("direct_stream_mime", entry.videoMime)
                    putExtra("direct_stream_title", entry.title)
                    putExtra("direct_stream_is_live", false)
                    putExtra("direct_allow_http", false)
                    putExtra("history_id", "feed:" + entry.id)
                    putExtra("history_kind", "vod")
                })
            }
        } else label(content, "Kein direkter Videolink im Feed veröffentlicht.", 14f, Ui.MUTED)
        val original = action(content, "↗ Originalseite öffnen") { openOriginal(entry.title, entry.pageUrl) }
        (primary ?: original).requestFocus()
    }

    private fun showPreview(item: DiscoveredCover) {
        selectedFeed = null
        selectedPreview = item
        shell(site.name)
        detail(item.title, item.imageUrl, "Öffentliche Webseiten-Vorschau. Für diesen Eintrag wurde kein Direktstream bestätigt.")
        action(content, "↗ Originalseite öffnen", true) { openOriginal(item.title, item.pageUrl) }.requestFocus()
        action(content, "In meinen verbundenen Katalogen suchen") {
            startActivity(Intent(this, UnifiedSearchActivity::class.java).putExtra("prefill_query", item.title))
        }
    }

    private fun openOriginal(title: String, address: String) {
        if (!PublicFeedAdapter.safeHttps(address)) {
            Toast.makeText(this, "Keine gültige HTTPS-Adresse.", Toast.LENGTH_SHORT).show()
            return
        }
        sites.addVisit(site.name, address)
        startActivity(Intent(this, BrowserActivity::class.java).apply {
            putExtra("site_id", site.id)
            putExtra("name", title)
            putExtra("url", address)
        })
    }

    private fun editHomepage() {
        val field = EditText(this).apply {
            hint = "https://anbieter.example"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(site.url)
        }
        val dialog = AlertDialog.Builder(this).setTitle(site.name + " · Webadresse")
            .setView(field).setNegativeButton("Abbrechen", null).setPositiveButton("Speichern", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = field.text.toString().trim()
                if (!PublicFeedAdapter.safeHttps(url)) {
                    field.error = "Gültige öffentliche HTTPS-Adresse erforderlich"
                } else {
                    sites.upsert(site.name, url, site.section, site.id)
                    site = sites.sites().first { it.id == site.id }
                    dialog.dismiss()
                    showCatalog()
                }
            }
        }
        dialog.show()
    }

    @Deprecated("Android TV navigation")
    override fun onBackPressed() {
        if (selectedFeed != null || selectedPreview != null) showCatalog()
        else finish()
    }

    override fun onDestroy() {
        generation++
        covers.shutdown()
        super.onDestroy()
    }
}
