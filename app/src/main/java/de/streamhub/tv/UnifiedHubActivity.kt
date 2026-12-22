package de.streamhub.tv

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import android.graphics.drawable.GradientDrawable
import java.util.concurrent.Executors

/** TV-first catalog. Technical source management stays outside the browsing flow. */
class UnifiedHubActivity : Activity() {
    private enum class Page(val label: String) {
        HOME("Startseite"), MOVIES("Filme"), SERIES("Serien"), ANIME("Anime"),
        LIVE("Live TV"), SEARCH("Suche"), SAVED("Meine Liste"), SETTINGS("Einstellungen")
    }
    private data class Media(val id: String, val title: String, val kind: String, val source: String,
        val art: String = "", val group: String = "", val anime: Boolean = false,
        val summary: String = "", val native: NativeMediaSource? = null,
        val plex: PlexItem? = null, val feed: PublicFeedEntry? = null, val direct: DirectTitleSource? = null)
    private data class Episode(val id: String, val title: String, val group: String, val resolve: () -> String,
        val allowHttp: Boolean = false)
    private val worker = Executors.newFixedThreadPool(3)
    private val watch by lazy { WatchStateStore(this) }
    private val updater by lazy { GithubUpdateManager(this) }
    private val preview by lazy { (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
    private val cover by lazy { WebsiteCovers(this) }
    private val plexArt = PlexArtwork()
    private val plexStore by lazy { PlexStore(this) }
    private var profiles = emptyList<PlexProfile>()
    private var plexItems = emptyList<PlexItem>()
    private var native = emptyList<NativeMediaSource>()
    private var feeds = emptyList<PublicFeedEntry>()
    private var links = emptyList<DirectTitleSource>()
    private var entries = emptyList<Media>()
    private var issues = emptyList<String>()
    private var nativeIssues = emptyList<String>()
    private var feedIssues = emptyList<String>()
    private var plexIssues = emptyList<String>()
    private var loading = 0
    private var request = 0
    private var generation = 0
    private var busy = false
    private var page = Page.HOME
    private var detail: Media? = null
    private var episodeMode = false
    private var query = ""
    private var channelGroup = ""
    private var epgByChannel = emptyMap<String,List<TvProgram>>()
    private var epgLoading = false
    private var epgLoadedAt = 0L
    private var epgSource = ""
    private var epgUnavailable = false
    private val epgStore by lazy { EpgStore(this) }
    private var limit = 48
    private var gridOffset = 0
    private var focusTag: String? = null
    private var recent = emptyMap<String,WatchEntry>()
    private lateinit var body: LinearLayout
    private lateinit var pane: ScrollView
    private lateinit var status: TextView
    private var nav = mutableListOf<TextView>()
    private val lowRam by lazy { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice ||
        resources.configuration.screenHeightDp < 480 }
    private fun dp(n: Int) = (resources.displayMetrics.density*n+0.5f).toInt()
    private fun safe() = !isFinishing && !isDestroyed

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,WindowManager.LayoutParams.FLAG_FULLSCREEN)
        limit = UnifiedPolicy.pageSize(lowRam)
        render()
        if(!preview) updater.check(manual = false)
    }
    override fun onResume() {
        super.onResume()
        refresh(false)
        if(page==Page.LIVE) loadEpg(false)
    }

    private fun refresh(force: Boolean) {
        val token = ++request
        loading = 3
        nativeIssues = emptyList(); feedIssues = emptyList(); plexIssues = emptyList()
        links = DirectTitleSourceStore(this).all()
        profiles = runCatching { plexStore.profiles() }.getOrElse {
            plexIssues = listOf("Plex-Profilspeicher nicht lesbar"); emptyList()
        }
        plexItems = plexItems.filter { item -> profiles.any { it.id==item.profileId && it.enabled } }
        native = emptyList(); feeds = emptyList()
        if (detail == null && !episodeMode) rebuild()
        NativeSourceIndex.refresh(this,force) { result ->
            if (!safe() || request!=token) return@refresh
            native = result.entries.filter { it.playable }
            nativeIssues = result.errors
            loaded()
        }
        PublicFeedAdapter.refresh(this,force) { items, errors ->
            if (!safe() || request!=token) return@refresh
            feeds = items.filter { it.videoUrl.isNotBlank() }
            feedIssues = errors
            loaded()
        }
        val servers = profiles.filter { it.enabled }
        worker.execute {
            val result = mutableListOf<PlexItem>(); val errors = mutableListOf<String>()
            for (p in servers) {
                val r = runCatching { PlexClient(p).catalog() }
                r.fold({ (items, limited) -> result.addAll(items)
                    if(limited) errors.add(p.name + " · Katalog begrenzt (Vorschau)") },
                    { errors.add(p.name + " · Verbindung oder Katalog fehlgeschlagen") })
            }
            runOnUiThread {
                if (!safe() || request!=token) return@runOnUiThread
                plexItems = result; plexIssues = plexIssues + errors; loaded()
            }
        }
    }
    private fun loaded() {
        loading = (loading-1).coerceAtLeast(0)
        issues = nativeIssues+feedIssues+plexIssues
        rebuild()
        if (detail == null && !episodeMode && currentFocus !is EditText) {
            remember(); render()
        } else if (::status.isInitialized) status.text = statusText()
    }
    private fun rebuild() {
        recent = watch.recent(200).associateBy { it.id } + watch.favorites().associateBy { it.id }
        entries = (native.map { n -> Media(n.key,n.title,n.kind,n.provider,
            n.mac?.image.orEmpty().ifBlank { n.xtream?.raw?.optString("cover").orEmpty().ifBlank {
                n.xtream?.raw?.optString("stream_icon").orEmpty().ifBlank { n.m3u?.logo.orEmpty() } } },
            n.m3u?.group.orEmpty().ifBlank { n.provider }, native=n) } +
            plexItems.map { p -> Media(p.id,p.title,p.kind,p.provider,p.thumb,p.library,p.anime,p.summary,plex=p) } +
            feeds.map { f -> Media("feed:"+f.id,f.title,"vod",f.provider,f.coverUrl,summary=f.description,feed=f) } +
            links.map { l -> Media("direct:"+l.id,l.title,l.kind,l.provider,direct=l) })
            .distinctBy { it.id }
    }
    private fun statusText() = when {
        loading > 0 -> "Bibliothek wird aktualisiert …"
        issues.isNotEmpty() -> "Einige Quellen nicht vollständig · Einstellungen"
        else -> ""
    }
    private fun remember() {
        val tag = currentFocus?.tag as? String
        if(tag!=null && (tag.startsWith("item:") || tag.startsWith("nav:") || tag.startsWith("action:"))) focusTag=tag
    }
    private fun open(next: Page) {
        page=next; detail=null; episodeMode=false; focusTag=null; gridOffset=0; limit=UnifiedPolicy.pageSize(lowRam)
        render()
        if(next==Page.LIVE)loadEpg(false)
    }
    private fun shell(title: String) {
        generation++
        val root = Ui.horizontal(this).apply { setBackgroundColor(Ui.BG); clipChildren=false }
        val rail = Ui.vertical(this).apply {
            setPadding(dp(9),dp(15),dp(9),dp(10))
            background=Ui.gradient(this@UnifiedHubActivity,intArrayOf(0xFF14232B.toInt(),0xFF0B1017.toInt()),0f)
        }
        rail.addView(Ui.text(this,"STREAMHUB",if(lowRam) 16f else 19f,Ui.FOCUS,true),Ui.lp(-1,dp(43)))
        val scroll = ScrollView(this).apply { isFocusable=false; isVerticalScrollBarEnabled=false }
        val options=Ui.vertical(this)
        nav=mutableListOf()
        Page.entries.forEach { p ->
            val b=Ui.navButton(this,p.label,p==page){open(p)}
            b.tag="nav:"+p.name; b.id=View.generateViewId()
            options.addView(b,Ui.lp(-1,dp(if(lowRam) 37 else 44)).apply { bottomMargin=dp(3) })
            nav.add(b)
        }
        scroll.addView(options); rail.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        rail.addView(Ui.text(this,if(preview) "4.0 · Vorschau" else "StreamHUB 4.0",10f,Ui.MUTED),Ui.lp(-1,dp(25)))
        root.addView(rail,Ui.lp(dp(if(lowRam) 145 else 175),-1))
        val right=Ui.vertical(this).apply { setPadding(dp(18),dp(10),dp(15),0);clipChildren=false;clipToPadding=false }
        val header=Ui.horizontal(this).apply { gravity=Gravity.CENTER_VERTICAL }
        header.addView(Ui.text(this,title,23f,Ui.TEXT,true).apply {maxLines=1;ellipsize=TextUtils.TruncateAt.END},LinearLayout.LayoutParams(0,dp(44),1f))
        status=Ui.text(this,statusText(),11f,Ui.MUTED).apply { maxLines=1;ellipsize=TextUtils.TruncateAt.END }
        header.addView(status,Ui.lp(dp(if(lowRam) 155 else 235),dp(42)))
        right.addView(header,Ui.lp(-1,dp(48)))
        pane=ScrollView(this).apply {isFocusable=false;isVerticalScrollBarEnabled=false;clipToPadding=false}
        body=Ui.vertical(this).apply {setPadding(dp(5),dp(5),dp(6),dp(24));clipChildren=false;clipToPadding=false}
        pane.addView(body);right.addView(pane,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(right,LinearLayout.LayoutParams(0,-1,1f));setContentView(root)
        nav[page.ordinal].requestFocus()
    }
    private fun render() {
        val current=detail
        if(current!=null){showDetail(current);return}
        shell(page.label)
        when(page) {
            Page.HOME -> home()
            Page.MOVIES -> grid(entries.filter {it.kind=="vod" && !it.anime})
            Page.SERIES -> grid(entries.filter {it.kind=="series" && !it.anime})
            Page.ANIME -> {
                val anime=entries.filter{it.anime}
                if(anime.isEmpty()) notice("Keine als Anime gekennzeichnete verbundene Bibliothek. Plex-Bibliotheken mit Anime im Namen werden hier angezeigt.")
                else grid(anime)
                button("Anime über TMDB entdecken"){legacy("ANIME")}
            }
            Page.LIVE -> live()
            Page.SEARCH -> search()
            Page.SAVED -> grid(entries.filter {recent[it.id]?.favorite==true})
            Page.SETTINGS -> settings()
        }
        restore()
    }
    private fun restore() {
        val t=focusTag ?: return
        window.decorView.findViewWithTag<View>(t)?.let { v ->
            v.post{if(safe() && v.isAttachedToWindow) v.requestFocus()}
        }
        focusTag=null
    }
    private fun heading(s:String) {body.addView(Ui.text(this,s,20f,Ui.TEXT,true),Ui.lp(-1,-2).apply{topMargin=dp(14);bottomMargin=dp(8)})}
    private fun notice(s:String) {body.addView(Ui.text(this,s,14f,Ui.SOFT).apply{setPadding(0,dp(8),0,dp(8))},Ui.lp(-1,-2))}
    private fun button(label:String, primary:Boolean=false, action:()->Unit):TextView {
        val b=if(primary) Ui.primaryButton(this,label,action) else Ui.button(this,label,false,action)
        b.tag="action:"+label;body.addView(b,Ui.lp(-1,dp(47)).apply{bottomMargin=dp(9)});return b
    }
    private fun artwork(target:ImageView,m:Media, hero:Boolean=false) {
        val p=m.plex
        if(p!=null) profiles.firstOrNull{it.id==p.profileId && it.enabled}?.let{plexArt.load(target,it,if(hero) p.art.ifBlank{p.thumb} else p.thumb)}
        else cover.loadInto(target,m.art)
    }
    private fun hero(m:Media) {
        val box=FrameLayout(this).apply{background=Ui.bg(Ui.PANEL,16f,context=this@UnifiedHubActivity);clipToOutline=true}
        box.addView(CinematicArtwork(this,m.title,if(m.kind=="series")"Serien" else "Filme",true),FrameLayout.LayoutParams(-1,-1))
        val art=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP}
        box.addView(art,FrameLayout.LayoutParams(-1,-1));artwork(art,m,true)
        box.addView(View(this).apply{background=Ui.gradient(this@UnifiedHubActivity,intArrayOf(0xFF0B1017.toInt(),0xD90B1017.toInt(),0x200B1017),16f)},FrameLayout.LayoutParams(-1,-1))
        val labels=Ui.vertical(this).apply{setPadding(dp(20),dp(15),dp(20),dp(17));gravity=Gravity.BOTTOM}
        labels.addView(Ui.text(this,m.source,13f,Ui.FOCUS,true),Ui.lp(-1,-2))
        labels.addView(Ui.text(this,m.title,if(lowRam) 28f else 36f,Ui.TEXT,true).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END},Ui.lp(-1,-2))
        if(m.summary.isNotBlank()) labels.addView(Ui.text(this,m.summary,14f,Ui.SOFT).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END},Ui.lp(-1,-2))
        val b=Ui.primaryButton(this,if(m.kind=="series" && m.direct==null)"Staffeln & Folgen" else "▶  Ansehen"){remember();showDetail(m)}
        b.tag="item:"+m.id
        labels.addView(b,Ui.lp(dp(220),dp(48)).apply{topMargin=dp(12)})
        box.addView(labels,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));body.addView(box,Ui.lp(-1,dp(if(lowRam) 230 else 310)))
    }
    private fun home() {
        val seen=entries.filter{it.kind!="itv" && (recent[it.id]?.positionMs ?: 0)>0}.sortedByDescending{recent[it.id]?.watchedAt}
        val featured=seen.firstOrNull() ?: entries.firstOrNull{it.kind=="vod"} ?: entries.firstOrNull{it.kind=="series"}
        if(featured!=null)hero(featured)
        else {notice(if(loading>0)"Deine Bibliotheken werden geladen." else "Verbinde deine Medienbibliotheken, um Filme und Serien zu sehen.")
            button("Medienquellen einrichten",true){open(Page.SETTINGS)}}
        shelf("Weiterschauen",seen)
        shelf("Filme",entries.filter{it.kind=="vod" && !it.anime})
        shelf("Serien",entries.filter{it.kind=="series" && !it.anime})
        shelf("Anime",entries.filter{it.anime})
        shelf("Live TV",entries.filter{it.kind=="itv"})
    }
    private fun shelf(title:String,list:List<Media>) {
        if(list.isEmpty())return
        heading(title)
        val scroll=HorizontalScrollView(this).apply{isFocusable=false;isHorizontalScrollBarEnabled=false;clipToPadding=false}
        val row=Ui.horizontal(this).apply{clipChildren=false;clipToPadding=false;setPadding(dp(5),dp(7),dp(6),dp(10))}
        val live=list.first().kind=="itv";val h=if(live)115 else if(lowRam)178 else 218
        list.take(if(lowRam)8 else 12).forEach{m->row.addView(card(m),Ui.lp(dp(if(live)185 else if(lowRam)123 else 146),dp(h)).apply{rightMargin=dp(13)})}
        scroll.addView(row);body.addView(scroll,Ui.lp(-1,dp(h+22)))
    }
    private fun grid(list:List<Media>) {
        if(list.isEmpty()){notice(if(loading>0)"Katalog wird geladen …" else "Keine passenden Medien in deinen verbundenen Quellen.");return}
        val cols=if(lowRam)3 else 4
        gridOffset = gridOffset.coerceIn(0, ((list.size-1)/limit)*limit)
        list.drop(gridOffset).take(limit).chunked(cols).forEach{batch->
            val row=Ui.horizontal(this).apply{clipChildren=false;clipToPadding=false}
            val h=if(page==Page.LIVE)105 else if(lowRam)180 else 230
            batch.forEach{m->row.addView(card(m),LinearLayout.LayoutParams(0,dp(h),1f).apply{rightMargin=dp(12)})}
            repeat(cols-batch.size){row.addView(View(this),LinearLayout.LayoutParams(0,1,1f).apply{rightMargin=dp(12)})}
            body.addView(row,Ui.lp(-1,dp(h+16)))
        }
        if(gridOffset>0)button("Vorherige Titel"){gridOffset=(gridOffset-limit).coerceAtLeast(0);focusTag="item:"+list[gridOffset].id;render()}
        if(list.size>gridOffset+limit)button("Weitere Titel · "+(list.size-gridOffset-limit)){gridOffset+=limit;focusTag="item:"+list[gridOffset].id;render()}
    }
    private fun card(m:Media):View {
        val box=FrameLayout(this).apply{background=Ui.bg(Ui.PANEL,12f,context=this@UnifiedHubActivity);clipToOutline=true;tag="item:"+m.id;contentDescription=m.title+", "+m.source}
        box.addView(CinematicArtwork(this,m.title,if(m.kind=="series")"Serien" else "Filme"),FrameLayout.LayoutParams(-1,-1))
        val image=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP}
        box.addView(image,FrameLayout.LayoutParams(-1,-1));artwork(image,m)
        box.addView(View(this).apply{background=Ui.gradient(this@UnifiedHubActivity,intArrayOf(0x000B1017,0xF80B1017.toInt()),12f,GradientDrawable.Orientation.TOP_BOTTOM)},FrameLayout.LayoutParams(-1,-1))
        val labels=Ui.vertical(this).apply{setPadding(dp(8),0,dp(8),dp(8))}
        labels.addView(Ui.text(this,m.title,15f,Ui.TEXT,true).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END},Ui.lp(-1,-2))
        labels.addView(Ui.text(this,m.source,11f,Ui.SOFT).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END},Ui.lp(-1,dp(23)))
        if(m.kind=="itv") programmes(m).first?.let{program->labels.addView(Ui.text(this,"Jetzt: "+program.title,12f,Ui.TEXT).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END},Ui.lp(-1,-2))}
        val progress=recent[m.id]?.let{UnifiedPolicy.progress(it.positionMs,it.durationMs)}?:0
        if(progress>0) labels.addView(ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100;this.progress=progress},Ui.lp(-1,dp(5)))
        box.addView(labels,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        Ui.focusCard(box,12f,1.055f)
        box.setOnClickListener{focusTag=box.tag as String;showDetail(m)}
        return box
    }
    private fun showDetail(m:Media) {
        detail=m;episodeMode=false;shell("Titeldetails")
        val row=Ui.horizontal(this).apply{clipChildren=false}
        val art=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;background=Ui.bg(Ui.PANEL,12f,context=this@UnifiedHubActivity)}
        artwork(art,m);row.addView(art,Ui.lp(dp(if(lowRam)120 else 165),dp(if(lowRam)180 else 244)).apply{rightMargin=dp(16)})
        val text=Ui.vertical(this)
        text.addView(Ui.text(this,m.source+ (m.plex?.year?.takeIf{it.isNotBlank()}?.let{" · "+it}?:""),13f,Ui.FOCUS),Ui.lp(-1,-2))
        text.addView(Ui.text(this,m.title,28f,Ui.TEXT,true),Ui.lp(-1,-2))
        if(m.summary.isNotBlank())text.addView(Ui.text(this,m.summary,14f,Ui.SOFT),Ui.lp(-1,-2))
        if(m.kind=="itv") { val (now,next)=programmes(m);now?.let{text.addView(Ui.text(this,"Jetzt: "+it.title,15f,Ui.TEXT,true))};next?.let{text.addView(Ui.text(this,"Danach: "+it.title,15f,Ui.SOFT))} }
        row.addView(text,LinearLayout.LayoutParams(0,-2,1f));body.addView(row,Ui.lp(-1,-2))
        val primary=button(if(m.kind=="series" && m.direct==null)"Staffeln & Folgen" else if((recent[m.id]?.positionMs?:0)>10000)"▶ Weiterschauen" else "▶ Abspielen",true){startMedia(m)}
        button(if(watch.get(m.id)?.favorite==true)"♥ Aus meiner Liste entfernen" else "♡ Zu meiner Liste"){watch.setFavorite(m.id,m.title,m.kind);rebuild();showDetail(m)}
        val alternatives=entries.filter{it.id!=m.id && it.kind==m.kind && UnifiedPolicy.searchKey(it.title)==UnifiedPolicy.searchKey(m.title)}.take(12)
        if(alternatives.isNotEmpty()){heading("Weitere Katalogtreffer");notice("Gleicher Titel – Identität und Ausgabe können abweichen.")
            alternatives.forEach{a->button(a.source+" · "+a.title){showDetail(a)}}}
        primary.requestFocus()
    }
    private fun loadEpg(force:Boolean) {
        val source=epgStore.source()
        if(source!=epgSource){epgByChannel=emptyMap();epgLoadedAt=0L;epgSource=source}
        if(source.isBlank()||epgLoading||(!force&&System.currentTimeMillis()-epgLoadedAt<5*60_000L))return
        epgLoading=true;epgUnavailable=false
        worker.execute {
            val result=runCatching { epgStore.load().groupBy{it.channel} }
            runOnUiThread {
                epgLoading=false
                if(!safe()||epgStore.source()!=source)return@runOnUiThread
                epgByChannel=result.getOrDefault(emptyMap())
                epgUnavailable=result.isFailure
                epgLoadedAt=System.currentTimeMillis()
                if(page==Page.LIVE&&detail==null){remember();render()}
            }
        }
    }
    private fun programmes(m:Media):Pair<TvProgram?,TvProgram?> {
        val id=m.native?.m3u?.tvgId.orEmpty()
        if(id.isBlank())return null to null
        val now=System.currentTimeMillis()
        val items=epgByChannel[id].orEmpty()
        return items.firstOrNull{it.startMs<=now&&it.endMs>now} to items.filter{it.startMs>now}.minByOrNull{it.startMs}
    }
    private fun live(){
        button("TV-Programm / XMLTV-EPG",true){launch(EpgActivity::class.java)}
        if(epgStore.source().isNotBlank()) {
            button("Programm aktualisieren"){loadEpg(true)}
            if(epgLoading)notice("TV-Programm wird geladen …") else if(epgUnavailable)notice("XMLTV-Quelle derzeit nicht erreichbar.")
        }
        val all=entries.filter{it.kind=="itv"}
        val groups=all.map{it.group.ifBlank{it.source}}.distinct().sorted()
        button(if(channelGroup.isBlank())"Alle Sender" else channelGroup){val labels=listOf("Alle Sender")+groups
            AlertDialog.Builder(this).setTitle("Sendergruppe").setItems(labels.toTypedArray()){_,n->channelGroup=if(n==0)"" else labels[n];gridOffset=0;limit=UnifiedPolicy.pageSize(lowRam);render()}.show()}
        val filtered=all.filter{channelGroup.isBlank()||it.group==channelGroup||it.source==channelGroup}
        grid(filtered.sortedByDescending{it.native?.m3u?.favorite==true||recent[it.id]?.favorite==true})
    }
    private fun search(){
        val field=EditText(this).apply{setSingleLine(true);hint="Titel oder Sender";setText(query)}
        body.addView(field,Ui.lp(-1,dp(54)))
        button("Suchen",true){query=field.text.toString().trim();gridOffset=0;limit=UnifiedPolicy.pageSize(lowRam);render()}
        if(query.isNotBlank())grid(entries.filter{UnifiedPolicy.matches(it.title,query)})
        else notice("Durchsucht die geladenen IPTV-, Plex-, Feed- und Direktlink-Kataloge gemeinsam.")
    }
    private fun launch(cls:Class<*>) {startActivity(Intent(this,cls))}
    private fun legacy(target:String){startActivity(Intent(this,NativeHubActivity::class.java).putExtra("initial_page",target))}
    private fun settings(){
        heading("Medienquellen")
        button("Plex · "+profiles.count{it.enabled}+" aktive Server"){launch(PlexSettingsActivity::class.java)}
        button("MAC / Stalker-Profile"){launch(MacPortalProfilesActivity::class.java)}
        button("Xtream Codes"){launch(XtreamActivity::class.java)}
        button("M3U / Senderlisten"){launch(LiveTvActivity::class.java)}
        button("XMLTV / EPG"){launch(EpgActivity::class.java)}
        button("Portale & veröffentlichte Feeds"){legacy("WEB")}
        button("Feed-Profile"){launch(PublicFeedActivity::class.java)}
        button("Weitere Einstellungen & Metadaten"){legacy("SOURCES")}
        button("Katalog aktualisieren"){refresh(true);render()}
        if(issues.isNotEmpty()){heading("Quellenstatus");issues.take(12).forEach{notice(it)}}
        heading("App-Updates")
        if(preview) notice("Entwicklungsversion: keine Installation von Produktionsupdates.")
        else button("Nach App-Updates suchen"){updater.check(manual = true)}
    }
    private fun startMedia(m:Media) {
        val n=m.native
        if(n?.m3u!=null){startActivity(Intent(this,LiveTvPlayerActivity::class.java).putExtra("channel_id",n.m3u.id));return}
        val f=m.feed
        if(f!=null){if(PublicFeedStore(this).profiles().none{it.enabled&&it.id==f.profileId}){errorMessage("Feed nicht mehr aktiv");return};play(f.videoUrl,m.title,m.id,m.kind,false,f.videoMime);return}
        m.direct?.let{d->if(DirectTitleSourceStore(this).all().none{it.id==d.id}){errorMessage("Medienlink entfernt");return};play(d.streamUrl,m.title,m.id,m.kind,false);return}
        resolveAsync {
            val p=m.plex
            if(p!=null){
                val profile=plexStore.profiles().firstOrNull{it.id==p.profileId&&it.enabled}?:error("Plex deaktiviert")
                val client=PlexClient(profile)
                if(m.kind=="series") {
                    val episodes=client.episodes(p).map{e->Episode(e.id,e.title,if(e.season>=0)"Staffel "+e.season else "Folgen",{PlexClient(profile).direct(e)})}
                    val action: () -> Unit = { showEpisodes(m,episodes) }; action
                }else{val url=client.direct(p);{play(url,m.title,m.id,m.kind,false)}}
            }else if(n?.xtream!=null){
                val account=XtreamStore(this).load()?:error("Xtream fehlt")
                // Reject stale catalog entries when the server/account has changed.
                require(n.key.startsWith("xtream:"+account.server.hashCode()+":"))
                val client=XtreamClient(account);client.verify()
                if(n.kind=="series"){
                    val episodes=client.episodes(n.xtream).map{e->Episode(n.key+":"+e.id,e.name,"Folgen",{client.url(e)},account.allowHttp)}
                    val action: () -> Unit = { showEpisodes(m,episodes) }; action
                }else{val url=client.url(n.xtream);{play(url,m.title,m.id,m.kind,account.allowHttp)}}
            }else if(n?.mac!=null){
                val profile=MacPortalStore(this).active()?.takeIf{it.id==n.profileId}?:error("MAC-Profil nicht aktiv")
                val client=MacPortalClient(profile.source);client.connect()
                if(n.kind=="series"){
                    val episodes=client.episodes(n.mac).map{e->Episode(n.key+":"+e.id+":"+e.episode,e.name,"Folgen",{client.playback(e)},profile.source.allowHttp)}
                    val action: () -> Unit = { showEpisodes(m,episodes) }; action
                }else{val url=client.playback(n.mac);{play(url,m.title,m.id,m.kind,profile.source.allowHttp)}}
            }else error("Keine verbundene Quelle")
        }
    }
    private fun showEpisodes(m:Media,episodes:List<Episode>, group:String?=null, offset:Int=0){
        detail=m;episodeMode=true;shell(m.title)
        if(episodes.isEmpty()){notice("Der Anbieter hat keine Folgen geliefert.");return}
        val groups=episodes.map{it.group}.distinct()
        val selected=group?:groups.first()
        if(groups.size>1)button(selected){AlertDialog.Builder(this).setTitle("Staffel").setItems(groups.toTypedArray()){_,i->showEpisodes(m,episodes,groups[i])}.show()}.requestFocus()
        val list=episodes.filter{it.group==selected}
        list.drop(offset).take(60).forEach{e->button("▶ "+e.title){resolveAsync{val url=e.resolve();{play(url,e.title,e.id,"vod",e.allowHttp)}}}}
        if(offset>0)button("Vorherige Folgen"){showEpisodes(m,episodes,selected,(offset-60).coerceAtLeast(0))}
        if(list.size>offset+60)button("Weitere Folgen"){showEpisodes(m,episodes,selected,offset+60)}
    }
    private fun resolveAsync(task:()->(()->Unit)){
        if(busy)return
        busy=true;val g=generation
        Toast.makeText(this,"Verbindung wird vorbereitet …",Toast.LENGTH_SHORT).show()
        worker.execute {val result=runCatching{task()};runOnUiThread{
            busy=false;if(!safe()||g!=generation)return@runOnUiThread
            result.fold({it()},{errorMessage("Quelle oder Direktwiedergabe nicht verfügbar. Zugang, Netzwerk und Format prüfen.")})
        }}
    }
    private fun play(url:String,title:String,id:String,kind:String,allowHttp:Boolean,mime:String=""){
        startActivity(Intent(this,LiveTvPlayerActivity::class.java).apply{
            putExtra("direct_stream_url",url);putExtra("direct_stream_title",title);putExtra("direct_stream_is_live",kind=="itv")
            putExtra("direct_allow_http",allowHttp);putExtra("direct_stream_mime",mime);putExtra("history_id",id);putExtra("history_kind",kind)
        })
    }
    private fun errorMessage(message:String){AlertDialog.Builder(this).setTitle("Wiedergabe").setMessage(message).setPositiveButton("OK",null).show()}
    @Deprecated("TV navigation")
    override fun onBackPressed(){if(episodeMode){detail?.let{showDetail(it)};return};if(detail!=null){detail=null;render()}else if(page!=Page.HOME)open(Page.HOME)else super.onBackPressed()}
    override fun onDestroy(){request++;worker.shutdownNow();plexArt.close();cover.shutdown();if(!preview)updater.shutdown();super.onDestroy()}
}
