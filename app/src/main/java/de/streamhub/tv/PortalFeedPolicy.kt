package de.streamhub.tv

import java.net.URI
import java.util.Locale

/** Explicit feed declarations, never guessed URLs or extracted player embeds. */
internal object PortalFeedPolicy {
    fun supportedType(value: String): Boolean = value.substringBefore(';').trim()
        .lowercase(Locale.ROOT) in setOf("application/rss+xml", "application/atom+xml", "application/feed+json")

    fun videoMime(value: String): String? {
        val mime = value.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            mime == "application/vnd.apple.mpegurl" || mime == "application/x-mpegurl" ->
                "application/x-mpegURL"
            mime == "application/dash+xml" -> mime
            mime.startsWith("video/") && mime.length in 7..64 -> mime
            else -> null
        }
    }

    fun belongsTo(siteId: String, linkedSiteId: String): Boolean =
        siteId.isNotBlank() && siteId == linkedSiteId

    fun declaredFeedUrl(home: String, href: String, mime: String): String? = runCatching {
        if (!supportedType(mime) || href.isBlank()) return null
        val base = URI(home)
        val candidate = base.resolve(href.trim()).normalize()
        val host = candidate.host?.lowercase(Locale.ROOT) ?: return null
        if (!base.scheme.equals("https", true) || !candidate.scheme.equals("https", true) ||
            candidate.userInfo != null || candidate.fragment != null ||
            !host.equals(base.host, true) ||
            effectivePort(base) != effectivePort(candidate)) return null
        candidate.toString().takeIf { it.length <= 2000 }
    }.getOrNull()

    private fun effectivePort(uri: URI) = if (uri.port == -1) 443 else uri.port
}
