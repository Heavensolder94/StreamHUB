package de.streamhub.tv

import java.net.URI
import java.text.Normalizer
import java.util.Locale

internal object UnifiedPolicy {
    fun searchKey(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    fun matches(title: String, query: String): Boolean {
        val key = searchKey(title)
        return searchKey(query).split(' ').filter { it.isNotBlank() }.all { key.contains(it) }
    }
    fun plexOrigin(raw: String): String? = runCatching {
        val u = URI(raw.trim().trimEnd('/'))
        if (!u.scheme.equals("https", true) || u.host.isNullOrBlank() ||
            u.userInfo != null || u.query != null || u.fragment != null ||
            !u.path.isNullOrEmpty() || (u.port != -1 && u.port !in 1..65535)) null
        else u.toString()
    }.getOrNull()
    // Never use arbitrary server-supplied absolute URLs or traversal with credentials.
    fun plexPath(raw: String, prefix: String): String? = runCatching {
        val u = URI(raw)
        if (!raw.startsWith(prefix) || raw.startsWith("//") || u.isAbsolute ||
            u.rawAuthority != null || u.rawQuery != null || u.rawFragment != null ||
            u.path != u.normalize().path || u.path.contains('\\') ||
            u.path.contains("..") || raw.contains('%')) null else raw
    }.getOrNull()
    fun pageSize(lowRam: Boolean) = if (lowRam) 24 else 48
    fun progress(position: Long, duration: Long): Int =
        if (duration <= 0L) 0 else (position.toDouble() / duration * 100).coerceIn(0.0,100.0).toInt()
}
