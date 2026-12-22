package de.streamhub.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors

/** Local-only provider reference. No playable URLs or provider credentials are written to disk. */
internal data class NativeMediaSource(
    val key: String,
    val title: String,
    val kind: String,
    val provider: String,
    val profileId: String = "",
    val mac: MacPortalMedia? = null,
    val xtream: XtreamTitle? = null,
    val m3u: LiveChannel? = null
) {
    val playable: Boolean get() = m3u != null || xtream != null ||
        mac?.command?.isNotBlank() == true || mac?.type == "series"
}

internal data class NativeCatalogSnapshot(
    val entries: List<NativeMediaSource>,
    val errors: List<String>,
    val updatedAt: Long,
    val providers: List<CatalogProviderStatus> = emptyList()
) {
    fun byKind(kind: String): List<NativeMediaSource> = entries.filter { it.kind == kind }
    fun lookup(kind: String, title: String): List<NativeMediaSource> {
        val match = NativeSourceIndex.normalized(title)
        return entries.filter {
            it.kind == kind && NativeSourceIndex.normalized(it.title) == match
        }
    }
}

/** One adapter produces a bounded batch of catalog references, never global UI state. */
internal data class CatalogProviderStatus(
    val id: String,
    val name: String,
    val movies: Int,
    val series: Int,
    val channels: Int,
    val failed: Boolean
)

private data class ProviderBatch(
    val entries: List<NativeMediaSource>,
    val issues: List<String> = emptyList()
)

private interface CatalogProvider {
    val id: String
    val name: String
    fun load(): ProviderBatch
}

private class M3uCatalogProvider(private val channels: List<LiveChannel>) : CatalogProvider {
    override val id = "m3u"
    override val name = "Eigene M3U-Liste"
    override fun load() = ProviderBatch(channels.map {
        NativeMediaSource("m3u:" + it.id, it.name, "itv", name, m3u = it)
    })
}

private class XtreamCatalogProvider(private val account: XtreamSource) : CatalogProvider {
    override val id = "xtream"
    override val name = "Xtream Codes"
    override fun load(): ProviderBatch {
        val client = XtreamClient(account)
        client.verify()
        val entries = mutableListOf<NativeMediaSource>()
        val issues = mutableListOf<String>()
        for (kind in listOf("itv", "vod", "series")) {
            val result = runCatching { client.titles(kind) }
            if (result.isFailure) issues.add("$name · $kind nicht erreichbar")
            result.getOrDefault(emptyList()).take(1200).forEach { media ->
                entries.add(NativeMediaSource(
                    "xtream:" + account.server.hashCode() + ":" + kind + ":" + media.id,
                    media.name, kind, name, xtream = media
                ))
            }
        }
        return ProviderBatch(entries, issues)
    }
}

private class MacCatalogProvider(private val profile: MacPortalProfile) : CatalogProvider {
    override val id = "mac:" + profile.id
    override val name = profile.name
    override fun load(): ProviderBatch {
        val client = MacPortalClient(profile.source)
        client.connect()
        val entries = mutableListOf<NativeMediaSource>()
        val issues = mutableListOf<String>()
        for (kind in listOf("itv", "vod", "series")) {
            for (page in 1..3) {
                val result = runCatching { client.page(kind, "*", page) }
                if (result.isFailure) {
                    issues.add("$name · $kind nicht erreichbar")
                    break
                }
                val batch = result.getOrThrow()
                batch.entries.take(150).forEach { media ->
                    entries.add(NativeMediaSource(
                        "mac:" + profile.id + ":" + kind + ":" +
                            media.id.ifBlank { NativeSourceIndex.normalized(media.name) },
                        media.name, kind, name, profileId = profile.id, mac = media
                    ))
                }
                if (!batch.hasMore) break
            }
        }
        return ProviderBatch(entries, issues)
    }
}

/**
 * Registry for authorized, user-configured catalog adapters. Each adapter fails
 * independently so a broken portal cannot hide another provider's catalog.
 * Results stay in RAM. Inactive MAC profiles are never registered.
 */
internal object NativeSourceIndex {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cached: NativeCatalogSnapshot? = null
    private var cacheKey = ""
    private data class Request(val signature: String, val providers: List<CatalogProvider>)
    private var running: Request? = null
    private var queued: Request? = null
    private val pending = mutableListOf<(NativeCatalogSnapshot) -> Unit>()
    private const val TTL = 10L * 60L * 1000L

    fun normalized(value: String): String = Normalizer.normalize(
        value.trim(), Normalizer.Form.NFD
    ).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        .replace(Regex("\\b(19|20)[0-9]{2}\\b"), "")
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    fun current(): NativeCatalogSnapshot? = cached

    fun refresh(context: Context, force: Boolean = false, done: (NativeCatalogSnapshot) -> Unit) {
        val app = context.applicationContext
        val selected = MacPortalStore(app).active()
        val xtream = XtreamStore(app).load()
        val channels = LiveTvCatalog(app).channels()
        val signatureParts = listOf(channels.joinToString("|") {
            listOf(it.id, it.url, it.name, it.group, it.logo, it.favorite).joinToString(":")
        }, selected?.id.orEmpty(), selected?.name.orEmpty(), selected?.source?.url.orEmpty(),
            selected?.source?.mac.orEmpty(), selected?.source?.allowHttp.toString(),
            xtream?.server.orEmpty(), xtream?.username.orEmpty(), xtream?.password.orEmpty(),
            xtream?.allowHttp.toString())
        // Digest is only an in-memory cache identity; credentials aren't logged or persisted.
        val signature = java.security.MessageDigest.getInstance("SHA-256")
            .digest(signatureParts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val adapters = mutableListOf<CatalogProvider>(M3uCatalogProvider(channels))
        if (xtream != null) adapters.add(XtreamCatalogProvider(xtream))
        if (selected != null) adapters.add(MacCatalogProvider(selected))
        val request = Request(signature, adapters)
        synchronized(this) {
            val previous = cached
            if (!force && running == null && previous != null && cacheKey == signature &&
                System.currentTimeMillis() - previous.updatedAt in 0..TTL) {
                main.post { done(previous) }
                return
            }
            pending.add(done)
            if (running != null) {
                // Latest settings win when the user changes profiles during a refresh.
                queued = if (running?.signature == signature) null else request
                return
            }
            running = request
            launch(request)
        }
    }

    private fun launch(request: Request) {
        worker.execute {
            val items = mutableListOf<NativeMediaSource>()
            val issues = mutableListOf<String>()
            val statuses = mutableListOf<CatalogProviderStatus>()
            for (provider in request.providers) {
                val result = runCatching { provider.load() }
                // Provider error text may contain signed URLs or credentials; never expose it.
                val batch = result.getOrElse {
                    ProviderBatch(emptyList(), listOf(provider.name + " · Verbindung fehlgeschlagen"))
                }
                val entries = batch.entries.distinctBy { it.key }
                items.addAll(entries)
                issues.addAll(batch.issues)
                statuses.add(CatalogProviderStatus(
                    provider.id, provider.name,
                    entries.count { it.kind == "vod" },
                    entries.count { it.kind == "series" },
                    entries.count { it.kind == "itv" },
                    batch.issues.isNotEmpty()
                ))
            }
            val snapshot = NativeCatalogSnapshot(
                items.distinctBy { it.key }.take(5000), issues.distinct().take(12),
                System.currentTimeMillis(), statuses
            )
            main.post {
                val callbacks: List<(NativeCatalogSnapshot) -> Unit>
                synchronized(this) {
                    val newer = queued
                    if (newer != null) {
                        queued = null
                        running = newer
                        launch(newer)
                        return@post
                    }
                    cached = snapshot
                    cacheKey = request.signature
                    running = null
                    callbacks = pending.toList()
                    pending.clear()
                }
                callbacks.forEach { callback -> runCatching { callback(snapshot) } }
            }
        }
    }
}
