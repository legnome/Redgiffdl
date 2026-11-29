package fr.perso.redgifsdl

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Données YouTube pour la page intégrée, sans compte :
 * - recherche de chaînes : API interne de YouTube (/youtubei/v1/search, client WEB, filtre "Chaînes"
 *   comme sur le site : sp=EgIQAg== ; même méthode que yt-dlp) ;
 * - dernières vidéos d'une chaîne : flux RSS officiel (feeds/videos.xml?channel_id=…, 15 vidéos).
 */
object YoutubeApi {

    data class Channel(val id: String, val name: String, val avatar: String?, val info: String?)

    data class Video(val id: String, val title: String, val thumbnail: String?, val published: String?) {
        val url get() = "https://www.youtube.com/watch?v=$id"
    }

    private const val SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val CHANNELS_FILTER = "EgIQAg=="
    private const val WEB_VERSION = "2.20260708.00.00" // cf. INNERTUBE_CLIENTS["web"] de yt-dlp

    /** Youtubeurs proposés : un appui lance une recherche et ouvre la première chaîne trouvée. */
    val SUGGESTIONS = linkedMapOf(
        "Populaires en France" to listOf(
            "Squeezie", "Cyprien", "Norman fait des vidéos", "Amixem", "Inoxtag", "Michou", "Tibo InShape",
            "McFly et Carlito", "Joueur du Grenier", "HugoDécrypte", "Lebouseuh", "Gotaga", "Mister V",
            "Natoo", "Léna Situations", "Domingo", "Kameto", "Le Monde à L'envers", "Seb la Frite", "Maxime Biaggi",
        ),
        "International" to listOf(
            "MrBeast", "PewDiePie", "Mark Rober", "Veritasium", "Kurzgesagt", "Marques Brownlee",
            "Linus Tech Tips", "Dude Perfect", "Ryan Trahan", "Airrack",
        ),
    )

    /** Recherche de chaînes YouTube par nom. */
    fun searchChannels(query: String): List<Channel> {
        val body = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject().put("clientName", "WEB").put("clientVersion", WEB_VERSION).put("hl", "fr").put("gl", "FR"),
                ),
            )
            .put("query", query)
            .put("params", CHANNELS_FILTER)
        val (code, text) = Http.postJson(
            SEARCH_URL, body.toString(),
            mapOf(
                "X-YouTube-Client-Name" to "1",
                "X-YouTube-Client-Version" to WEB_VERSION,
                "Origin" to "https://www.youtube.com",
            ),
        )
        if (code !in 200..299) throw RedgifsApi.HttpError(code, "Recherche YouTube refusée (HTTP $code)")
        return parseChannels(JSONObject(text))
    }

    /**
     * Toutes les "channelRenderer" de la réponse, où qu'elles soient (plus robuste que de suivre
     * le chemin exact, que YouTube modifie souvent).
     */
    fun parseChannels(json: JSONObject): List<Channel> {
        val out = LinkedHashMap<String, Channel>()
        fun visit(v: Any?) {
            when (v) {
                is JSONObject -> {
                    v.optJSONObject("channelRenderer")?.let { r ->
                        val id = r.optString("channelId")
                        if (id.startsWith("UC") && id !in out) {
                            val name = text(r.opt("title")) ?: id
                            val thumbs = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                            val avatar = thumbs?.let { it.optJSONObject(it.length() - 1)?.optString("url") }
                                ?.let { if (it.startsWith("//")) "https:$it" else it }?.takeIf { it.startsWith("http") }
                            // Selon les versions : @pseudo dans subscriberCountText, abonnés dans videoCountText
                            val info = listOfNotNull(text(r.opt("subscriberCountText")), text(r.opt("videoCountText")))
                                .joinToString(" · ").ifBlank { null }
                            out[id] = Channel(id, name, avatar, info)
                        }
                    }
                    for (k in v.keys()) if (k != "channelRenderer") visit(v.opt(k))
                }
                is JSONArray -> for (i in 0 until v.length()) visit(v.opt(i))
            }
        }
        visit(json)
        return out.values.toList()
    }

    /** Texte d'un objet YouTube : {"simpleText": …} ou {"runs": [{"text": …}, …]}. */
    private fun text(v: Any?): String? {
        val o = v as? JSONObject ?: return null
        o.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return null
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text") ?: "" }.ifBlank { null }
    }

    /** Dernières vidéos d'une chaîne (flux RSS officiel). */
    fun latestVideos(channelId: String): List<Video> =
        parseFeed(Http.getText("https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"))

    fun parseFeed(xml: String): List<Video> =
        xml.split("<entry>").drop(1).mapNotNull { e ->
            val id = Regex("""<yt:videoId>([^<]+)</yt:videoId>""").find(e)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = Regex("""<title>([^<]*)</title>""").find(e)?.groupValues?.get(1)?.let(Http::decodeEntities) ?: id
            val thumb = Regex("""<media:thumbnail[^>]+url="([^"]+)"""").find(e)?.groupValues?.get(1)?.let(Http::decodeEntities)
            val published = Regex("""<published>([^<]+)</published>""").find(e)?.groupValues?.get(1)
            Video(id, title, thumb ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg", published)
        }

    // ------------------------------------------------------------------ chaînes favorites

    private fun prefs(c: Context) = c.getSharedPreferences("youtube", Context.MODE_PRIVATE)

    fun favorites(c: Context): List<Channel> {
        val arr = runCatching { JSONArray(prefs(c).getString("favorites", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Channel(o.optString("id"), o.optString("name"), o.optString("avatar").ifBlank { null }, null)
        }
    }

    fun isFavorite(c: Context, id: String) = favorites(c).any { it.id == id }

    /** Ajoute ou retire des favoris. @return true si la chaîne est maintenant en favori. */
    fun toggleFavorite(c: Context, ch: Channel): Boolean {
        val list = favorites(c).toMutableList()
        val now = list.removeAll { it.id == ch.id }.not()
        if (now) list.add(0, ch)
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("avatar", it.avatar ?: "")) }
        prefs(c).edit().putString("favorites", arr.toString()).apply()
        return now
    }
}
