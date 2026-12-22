package de.streamhub.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.net.HttpURLConnection
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class PlexProfile(val id: String, val name: String, val origin: String, val token: String, val enabled: Boolean)
internal data class PlexItem(val profileId: String, val provider: String, val ratingKey: String,
    val title: String, val kind: String, val library: String, val year: String, val summary: String,
    val thumb: String, val art: String, val season: Int, val episode: Int, val anime: Boolean) {
    val id get() = "plex:" + profileId + ":" + ratingKey
}

internal class PlexStore(context: Context) {
    private val prefs = context.getSharedPreferences("streamhub_plex_v40", Context.MODE_PRIVATE)
    private val alias = "streamhub_plex_aes_v40"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
    fun profiles(): List<PlexProfile> {
        val raw = prefs.getString("encrypted", null) ?: return emptyList()
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        require(bytes.size > 28)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0,12)))
        val array = JSONArray(String(c.doFinal(bytes.copyOfRange(12,bytes.size)), Charsets.UTF_8))
        return (0 until minOf(array.length(),8)).map { i ->
            val x = array.getJSONObject(i)
            PlexProfile(x.getString("id"), x.getString("name"), x.getString("origin"), x.getString("token"), x.optBoolean("enabled",true))
        }
    }
    private fun save(items: List<PlexProfile>) {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("id",it.id).put("name",it.name).put("origin",it.origin)
            .put("token",it.token).put("enabled",it.enabled)) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,key())
        check(prefs.edit().putString("encrypted",Base64.encodeToString(c.iv + c.doFinal(a.toString().toByteArray(Charsets.UTF_8)),Base64.NO_WRAP)).commit())
    }
    fun upsert(old: PlexProfile?, name: String, origin: String, token: String) {
        val address = UnifiedPolicy.plexOrigin(origin) ?: error("HTTPS-Serveradresse ohne Pfad eingeben.")
        val secret = token.trim().ifBlank { old?.token.orEmpty() }
        require(name.trim().length in 2..60 && secret.length in 4..512 && secret.none { it.isWhitespace() || it.isISOControl() })
        val current = profiles()
        require(old != null || current.size < 8)
        val p = PlexProfile(old?.id ?: UUID.randomUUID().toString(), name.trim(), address, secret, old?.enabled ?: true)
        save(current.filterNot { it.id == p.id } + p)
    }
    fun toggle(id: String) = save(profiles().map { if (it.id == id) it.copy(enabled = !it.enabled) else it })
    fun delete(id: String) = save(profiles().filterNot { it.id == id })
}

/** Authenticated read-only Plex Media Server JSON API. No cloud login or transcoding. */
internal class PlexClient(private val profile: PlexProfile) {
    private fun get(path: String, limit: Int = 0, offset: Int = 0, image: Boolean = false): ByteArray {
        require(UnifiedPolicy.plexOrigin(profile.origin) != null)
        require(UnifiedPolicy.plexPath(path, "/library/") != null)
        val c = URL(profile.origin + path).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 6500; c.readTimeout = 10000
            c.setRequestProperty("Accept", if (image) "image/*" else "application/json")
            c.setRequestProperty("X-Plex-Token", profile.token)
            c.setRequestProperty("X-Plex-Client-Identifier", "streamhub-" + profile.id)
            c.setRequestProperty("X-Plex-Product", "StreamHUB")
            c.setRequestProperty("X-Plex-Version", "4.0")
            if (limit > 0) {
                c.setRequestProperty("X-Plex-Container-Start", offset.toString())
                c.setRequestProperty("X-Plex-Container-Size", limit.toString())
            }
            require(c.responseCode in 200..299) { "Plex HTTP " + c.responseCode }
            if (image) require(c.contentType.orEmpty().startsWith("image/"))
            val max = if (image) 2_500_000 else 5_000_000
            require(c.contentLengthLong <= max)
            val out = ByteArrayOutputStream()
            c.inputStream.use { input -> val buf = ByteArray(8192); while(true) {
                val n = input.read(buf); if (n < 0) break
                require(out.size()+n <= max); out.write(buf,0,n)
            } }
            return out.toByteArray()
        } finally { c.disconnect() }
    }
    private fun container(path: String, size: Int = 0, start: Int = 0) =
        JSONObject(String(get(path,size,start), Charsets.UTF_8)).getJSONObject("MediaContainer")
    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    private fun item(j: JSONObject, library: String): PlexItem? {
        val id = j.optString("ratingKey")
        val type = j.optString("type")
        val title = j.optString("title").trim()
        if (!id.matches(Regex("[0-9]{1,18}")) || title.isBlank() || type !in setOf("movie","show","episode")) return null
        return PlexItem(profile.id,profile.name,id,title.take(180), if(type=="show") "series" else "vod",
            library,j.optString("year"),j.optString("summary").take(1500),j.optString("thumb"),j.optString("art"),
            j.optInt("parentIndex",-1),j.optInt("index",-1),library.contains("anime",true))
    }
    fun catalog(): Pair<List<PlexItem>,Boolean> {
        val sections = objects(container("/library/sections").optJSONArray("Directory"))
        val result = mutableListOf<PlexItem>()
        var limited = false
        for (section in sections.filter { it.optString("type") in setOf("movie","show") }.take(12)) {
            val id = section.optString("key")
            if (!id.matches(Regex("[0-9]{1,12}"))) continue
            val library = section.optString("title")
            var offset = 0
            while (offset < 600 && result.size < 1800) {
                val response = container("/library/sections/" + id + "/all",100,offset)
                val values = objects(response.optJSONArray("Metadata"))
                if (values.isEmpty()) break
                result.addAll(values.mapNotNull { item(it,library) })
                offset += values.size
                if (offset >= response.optInt("totalSize", Int.MAX_VALUE) || values.size < 100) break
            }
            if (offset >= 600 || result.size >= 1800) limited = true
            if (result.size >= 1800) break
        }
        if (sections.size > 12) limited = true
        return result.distinctBy { it.id }.take(1800) to limited
    }
    fun episodes(show: PlexItem): List<PlexItem> {
        require(show.ratingKey.matches(Regex("[0-9]{1,18}")))
        val result = mutableListOf<PlexItem>()
        var offset = 0
        while (offset < 1000) {
            val c = container("/library/metadata/" + show.ratingKey + "/allLeaves",100,offset)
            val values = objects(c.optJSONArray("Metadata"))
            if (values.isEmpty()) break
            result.addAll(values.filter { it.optString("type")=="episode" }.mapNotNull { item(it,show.library) })
            offset += values.size
            if (offset >= c.optInt("totalSize",Int.MAX_VALUE) || values.size < 100) break
        }
        return result.distinctBy { it.id }.sortedWith(compareBy<PlexItem>{it.season}.thenBy{it.episode})
    }
    fun direct(item: PlexItem): String {
        require(item.ratingKey.matches(Regex("[0-9]{1,18}")))
        val metadata = objects(container("/library/metadata/" + item.ratingKey).optJSONArray("Metadata")).firstOrNull()
            ?: error("Medium fehlt")
        require(metadata.optString("ratingKey") == item.ratingKey)
        val part = objects(metadata.optJSONArray("Media")).asSequence().mapNotNull {
            val parts = objects(it.optJSONArray("Part"))
            if (parts.size == 1) UnifiedPolicy.plexPath(parts[0].optString("key"),"/library/parts/") else null
        }.firstOrNull() ?: error("Kein einzelner direkt abspielbarer Media-Part")
        // Authenticated URL exists in memory only, never persisted to history.
        return Uri.parse(profile.origin + part).buildUpon().appendQueryParameter("X-Plex-Token",profile.token).build().toString()
    }
    fun artwork(path: String): Bitmap? {
        val allowed = UnifiedPolicy.plexPath(path,"/library/metadata/") ?: return null
        val bytes = get(allowed,image=true)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        if (bounds.outWidth < 1 || bounds.outHeight < 1) return null
        var sample = 1
        while (bounds.outWidth/sample > 720 || bounds.outHeight/sample > 720) sample *= 2
        return BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
internal class PlexArtwork {
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String,Bitmap>(8*1024) {
        override fun sizeOf(key: String, value: Bitmap) = (value.byteCount/1024).coerceAtLeast(1)
    }
    fun load(view: ImageView, profile: PlexProfile, path: String) {
        if (path.isBlank()) return
        val key = profile.id + ":" + path
        view.tag = key
        cache.get(key)?.let { view.setImageBitmap(it); return }
        pool.execute {
            val b = runCatching { PlexClient(profile).artwork(path) }.getOrNull() ?: return@execute
            cache.put(key,b)
            main.post { if(view.tag == key && view.isAttachedToWindow) view.setImageBitmap(b) }
        }
    }
    fun close() { pool.shutdownNow(); cache.evictAll() }
}
