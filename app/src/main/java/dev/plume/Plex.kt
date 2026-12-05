package dev.plume

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/** One "Continue watching" item of the Plex server. [link] opens it in Plex, on the episode itself; null opens Plex. */
internal class PlexItem(val title: String, val season: Int?, val episode: Int?, val offset: Long, val duration: Long,
                        val image: String?, val link: String?, val viewedAt: Long)

/**
 * The user's own Plex server, signed in once with a plex.tv/link code. Its Continue watching list replaces Plex's
 * home-screen channel, which mixes in free TV and films the user doesn't have. Network calls: never on the main thread.
 */
internal class Plex(private val prefs: SharedPreferences) {
    val connected get() = prefs.getString("plex_url", null) != null

    private val client get() = prefs.getString("plex_client", null)
        ?: UUID.randomUUID().toString().also { prefs.edit().putString("plex_client", it).apply() }

    private fun get(url: String, method: String = "GET", token: String? = null, timeout: Int = 5_000): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("X-Plex-Product", "Plume")
        c.setRequestProperty("X-Plex-Client-Identifier", client)
        token?.let { c.setRequestProperty("X-Plex-Token", it) }
        if (c.responseCode >= 400) throw IOException("HTTP ${c.responseCode} for ${URL(url).host}")
        return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
    }

    /** A new sign-in code to type at plex.tv/link, as (pin id, code). */
    fun pin(): Pair<Long, String> = get("https://plex.tv/api/v2/pins?strong=false", "POST").let { it.getLong("id") to it.getString("code") }

    /** Once the code was typed ([linked] then runs): finds the user's server and saves it. False while the code is still waiting. */
    fun finish(pin: Long, linked: () -> Unit): Boolean {
        val token = get("https://plex.tv/api/v2/pins/$pin").optString("authToken").takeIf { it.isNotEmpty() && it != "null" } ?: return false
        linked()
        val list = JSONArray(URL("https://plex.tv/api/v2/resources?includeHttps=1").openConnection().let { c ->
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("X-Plex-Client-Identifier", client)
            c.setRequestProperty("X-Plex-Token", token)
            c.connectTimeout = 5_000
            c.readTimeout = 5_000
            c.getInputStream().bufferedReader().use { it.readText() }
        })
        val servers = (0 until list.length()).map { list.getJSONObject(it) }
            .filter { "server" in it.optString("provides") }.sortedByDescending { it.optBoolean("owned") }
        for (s in servers) {
            val conns = s.getJSONArray("connections").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                .sortedByDescending { it.optBoolean("local") }
            val serverToken = s.optString("accessToken").ifEmpty { token }
            val url = conns.map { it.getString("uri") }.firstOrNull { u -> runCatching { get("$u/identity", timeout = 3_000) }.isSuccess } ?: continue
            prefs.edit().putString("plex_token", token).putString("plex_server_token", serverToken).putString("plex_url", url)
                .putString("plex_name", s.optString("name")).apply()
            return true
        }
        throw IOException("No Plex server answers on this network")
    }

    fun forget() = prefs.edit().apply { listOf("plex_token", "plex_server_token", "plex_url", "plex_name").forEach(::remove) }.apply()

    fun items(): List<PlexItem> {
        val url = prefs.getString("plex_url", null) ?: return emptyList()
        val token = prefs.getString("plex_server_token", null) ?: return emptyList()
        // shortcut: the continueWatching hub needs a 2021+ server; use /library/onDeck if an older one shows up.
        val list = get("$url/hubs/continueWatching/items", token = token, timeout = 3_000).getJSONObject("MediaContainer").optJSONArray("Metadata")
            ?: return emptyList()
        return plexItems(list) { path -> "$url/photo/:/transcode?width=480&height=270&minSize=1&upscale=1&url=${URLEncoder.encode(path, "UTF-8")}&X-Plex-Token=$token" }
            .map { (item, guid) -> item to guid?.let(::slug) }
            .map { (i, s) -> PlexItem(i.title, i.season, i.episode, i.offset, i.duration, i.image, s?.let { plexLink(it, i.season, i.episode) }, i.viewedAt) }
    }

    /** The show's or film's name in watch.plex.tv links, from Plex's catalogue; kept, as it never changes. */
    private fun slug(guid: String): String? {
        val id = guid.substringAfterLast('/')
        prefs.getString("plex_slug_$id", null)?.let { return it }
        return runCatching {
            get("https://discover.provider.plex.tv/library/metadata/$id", token = prefs.getString("plex_token", null))
                .getJSONObject("MediaContainer").getJSONArray("Metadata").getJSONObject(0).getString("slug")
        }.onFailure { android.util.Log.w("Plume", "plex slug $id ($it)") }.getOrNull()
            ?.also { prefs.edit().putString("plex_slug_$id", it).apply() }
    }
}

/**
 * The server's Continue watching rows as items (without link yet), each with the catalogue guid of its show or film.
 * Episodes take their own 16:9 still, films their 16:9 backdrop, so the cards need no crop.
 */
internal fun plexItems(list: JSONArray, image: (String) -> String): List<Pair<PlexItem, String?>> = (0 until list.length()).map { i ->
    val m = list.getJSONObject(i)
    val episode = m.optString("type") == "episode"
    fun int(k: String) = if (m.has(k)) m.getInt(k) else null
    val art = (if (episode) m.optString("thumb") else m.optString("art")).ifEmpty { m.optString("thumb") }
    PlexItem(if (episode) m.optString("grandparentTitle") else m.optString("title"),
        if (episode) int("parentIndex") else null, if (episode) int("index") else null,
        m.optLong("viewOffset"), m.optLong("duration"), art.takeIf { it.isNotEmpty() }?.let(image), null, m.optLong("lastViewedAt")) to
        (if (episode) m.optString("grandparentGuid") else m.optString("guid")).takeIf { it.startsWith("plex://") }
}

/** Opens Plex on the episode (or the film): Plex handles watch.plex.tv links itself. */
internal fun plexLink(slug: String, season: Int?, episode: Int?): String {
    val path = if (season != null && episode != null) "show/$slug/season/$season/episode/$episode" else "movie/$slug"
    return "intent://watch.plex.tv/$path#Intent;scheme=https;package=com.plexapp.android;end"
}
