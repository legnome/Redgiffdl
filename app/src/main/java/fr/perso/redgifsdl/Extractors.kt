package fr.perso.redgifsdl

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** Ce qu'un extracteur trouve sur une page : une ou plusieurs vidéos, chacune en plusieurs qualités. */
class Resolved(
    /** identifiant stable (sert à détecter les doublons) */
    val id: String,
    val title: String?,
    /** de la meilleure à la moins bonne qualité */
    val variants: List<Variant>,
    /** heure (ms) à partir de laquelle les fichiers sont servis (pub YouTube d'avant-vidéo), 0 = tout de suite */
    val availableAt: Long = 0,
    /** remarques de l'extraction (sources refusées…), affichées si le téléchargement échoue */
    val notes: List<String> = emptyList(),
    /** miniature (aperçu avant téléchargement) */
    val thumbnail: String? = null,
    /** durée en secondes, si le site la donne */
    val durationSec: Int? = null,
    /** probablement un mini-clip d'aperçu (vignette de vidéo associée) et non la vidéo de la page */
    val preview: Boolean = false,
    /** compte / actrice / youtubeur qui a publié la vidéo, si le site le donne */
    val account: String? = null,
    /** page à ouvrir au moment du téléchargement pour trouver la vidéo (élément d'une page de liste) */
    val pageUrl: String? = null,
)

/** Durée ISO 8601 ("PT1H2M3S", "PT45.5S") -> secondes. */
internal fun isoDuration(s: String?): Int? {
    val m = Regex("""^P(?:\d+D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$""").find(s?.trim() ?: return null) ?: return null
    val (h, mi, se) = m.destructured
    if (h.isEmpty() && mi.isEmpty() && se.isEmpty()) return null
    return (h.toIntOrNull() ?: 0) * 3600 + (mi.toIntOrNull() ?: 0) * 60 + (se.toDoubleOrNull()?.toInt() ?: 0)
}

/** Durée depuis les balises meta (og:video:duration, video:duration, itemprop=duration) ou le JSON-LD. */
internal fun htmlDuration(html: String): Int? {
    Regex("""<meta[^>]+(?:property|name)=["'](?:og:video:duration|video:duration|og:duration)["'][^>]+content=["'](\d+)["']""")
        .find(html)?.let { return it.groupValues[1].toIntOrNull() }
    Regex("""itemprop=["']duration["'][^>]+content=["'](P[^"']+)["']""").find(html)?.let { return isoDuration(it.groupValues[1]) }
    Regex(""""duration"\s*:\s*"(P[^"]+)"""").find(html)?.let { return isoDuration(it.groupValues[1]) }
    return null
}

/** Contenu de la balise <meta property="og:image"> (miniature de la page). */
internal fun ogImage(html: String): String? =
    Regex("""<meta[^>]+property=["']og:image(?::secure_url)?["'][^>]+content=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
        ?.let(Http::decodeEntities)?.takeIf { it.startsWith("http") }

/** [source] : origine du format (ex. appli YouTube simulée), affichée si tout échoue. */
class Variant(val height: Int?, val plan: Plan, val source: String? = null)

/** Comment récupérer le fichier. */
sealed class Plan {
    data class Direct(val url: String, val headers: Map<String, String> = emptyMap(), val ext: String = "mp4") : Plan()
    data class Hls(val url: String, val audioUrl: String?, val headers: Map<String, String> = emptyMap()) : Plan()
    /** vidéo et audio séparés (Reddit), réunis ensuite */
    data class Split(
        val videoUrl: String,
        val audioUrl: String?,
        val headers: Map<String, String> = emptyMap(),
        /** tailles connues à l'avance (YouTube) : téléchargement par morceaux */
        val videoSize: Long? = null,
        val audioSize: Long? = null,
        /** "mp4" ou "webm" (VP9 + Opus) */
        val container: String = "mp4",
    ) : Plan()
    /** vidéo RedGIFs (via l'API à jeton) */
    data class Redgifs(val id: String) : Plan()
}

interface Extractor {
    fun resolve(url: String): List<Resolved>
}

object Extractors {
    fun forSite(site: Site): Extractor = when (site) {
        Site.XVIDEOS, Site.XNXX -> XvideosExtractor
        Site.PORNHUB, Site.TUBE8 -> PornhubExtractor
        Site.TWITTER -> TwitterExtractor
        Site.REDDIT -> RedditExtractor
        Site.YOUTUBE -> YoutubeExtractor
        Site.EPORNER -> EpornerExtractor
        Site.WEB -> GenericExtractor
        Site.BUNKR -> BunkrExtractor
        Site.FAV -> throw IllegalArgumentException("Fav n'est pas un site de téléchargement")
        Site.REDGIFS -> throw IllegalArgumentException("RedGIFs passe par RedgifsApi")
    }

    /** Choix de la variante selon la qualité demandée. */
    fun pick(variants: List<Variant>, quality: Quality): Variant {
        require(variants.isNotEmpty())
        if (quality == Quality.MAX) return variants.first()
        val known = variants.filter { it.height != null }
        known.filter { it.height!! <= quality.maxHeight }.maxByOrNull { it.height!! }?.let { return it }
        variants.firstOrNull { it.height == null }?.let { return it }
        return known.minBy { it.height!! }
    }

    /** Trie les variantes : hauteur décroissante (inconnue à la fin), ordre d'origine sinon. */
    fun sorted(list: List<Variant>) = list.sortedByDescending { it.height ?: -1 }

    fun hlsVariants(master: String, headers: Map<String, String>): List<Variant> =
        Hls.variants(master, headers).map { Variant(it.height, Plan.Hls(it.url, it.audioUrl, headers)) }
}

private fun err(msg: String): Nothing = throw RedgifsApi.ApiException(msg)

// ---------------------------------------------------------------- XVideos / XNXX

/**
 * Les pages contiennent : html5player.setVideoTitle('…'), setVideoUrlLow('…mp4'),
 * setVideoUrlHigh('…mp4') et setVideoHLS('…m3u8') ; le HLS a les meilleures qualités (jusqu'à 1080p/4K).
 */
object XvideosExtractor : Extractor {
    internal fun js(html: String, fn: String) =
        Regex("""html5player\.$fn\(\s*'((?:\\'|[^'])*)'""").find(html)?.groupValues?.get(1)?.replace("\\'", "'")

    override fun resolve(url: String): List<Resolved> {
        val headers = mapOf("Cookie" to "disclaimer_display=1")
        val html = Http.getText(url, headers)
        val path = URI(url).path ?: ""
        val id = Regex("""/video[.-]?([a-z0-9]+)""", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1)
            ?: path.trim('/').substringBefore('/')
        val title = js(html, "setVideoTitle")
            ?: Regex("""<meta property="og:title" content="([^"]*)"""").find(html)?.groupValues?.get(1)?.let(Http::decodeEntities)

        val variants = ArrayList<Variant>()
        js(html, "setVideoHLS")?.let { hls ->
            runCatching { variants += Extractors.hlsVariants(hls, emptyMap()) }
        }
        // MP4 directs : "High" ≈ 360-480p, "Low" ≈ 240p (moins bons que le HLS, mais toujours là en secours)
        js(html, "setVideoUrlHigh")?.let { variants += Variant(360, Plan.Direct(it)) }
        js(html, "setVideoUrlLow")?.let { variants += Variant(240, Plan.Direct(it)) }
        if (variants.isEmpty()) {
            err("Aucune vidéo trouvée sur la page (vidéo supprimée, privée, ou page de vérification d'âge)")
        }
        val thumb = js(html, "setThumbUrl169") ?: js(html, "setThumbUrl") ?: ogImage(html)
        return listOf(
            Resolved(
                id, title, Extractors.sorted(variants), thumbnail = thumb, durationSec = htmlDuration(html),
                account = js(html, "setUploaderName")?.ifBlank { null },
            )
        )
    }
}

// ---------------------------------------------------------------- Pornhub

/**
 * La page contient "var flashvars_XXXX = {...}" avec "mediaDefinitions" : des flux HLS par qualité,
 * et un lien "get_media" qui renvoie la liste des MP4 directs.
 */
object PornhubExtractor : Extractor {
    private val HEADERS = mapOf(
        "Cookie" to "age_verified=1; accessAgeDisclaimerPH=1; accessAgeDisclaimerUK=1; accessPH=1; platform=pc",
    )

    override fun resolve(url: String): List<Resolved> {
        // Même lecteur sur les sites du groupe Aylo : Pornhub (…?viewkey=…) et Tube8 (/porn-video/<id>/)
        val siteName = if (URI(url).host?.contains("tube8") == true) "Tube8" else "Pornhub"
        val html = try {
            Http.getText(url, HEADERS)
        } catch (e: RedgifsApi.HttpError) {
            if (e.code in setOf(403, 451)) err(blockedMessage(siteName) + " (HTTP ${e.code})")
            throw e
        }
        val viewkey = Regex("""viewkey=([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/porn-video/(\d+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/(\d{5,})/?(?:[?#]|$)""").find(url)?.groupValues?.get(1)
            ?: err("Lien $siteName sans identifiant de vidéo")
        val title = Regex("""<meta property="og:title" content="([^"]*)"""").find(html)?.groupValues?.get(1)
            ?.let(Http::decodeEntities)

        val defs = mediaDefinitions(html) ?: run {
            val blocked = listOf(
                "not available in your country", "pas disponible dans votre pays", "age verification",
                "vérification de l'âge", "aylo", "restricted", "suspendu", "blocked",
            ).any { html.contains(it, ignoreCase = true) }
            err(
                if (blocked) blockedMessage(siteName)
                else "Aucune vidéo trouvée sur la page $siteName (supprimée, privée ou page modifiée). " +
                    "Si tu es en France, ces sites bloquent l'accès : essaie avec un VPN."
            )
        }

        val variants = ArrayList<Variant>()
        for (i in 0 until defs.length()) {
            val d = defs.optJSONObject(i) ?: continue
            val videoUrl = d.optString("videoUrl").takeIf { it.startsWith("http") } ?: continue
            when (d.optString("format")) {
                "mp4" -> if (d.optBoolean("remote") || videoUrl.contains("get_media")) {
                    runCatching {
                        val list = JSONArray(Http.getText(videoUrl, HEADERS))
                        for (j in 0 until list.length()) {
                            val m = list.optJSONObject(j) ?: continue
                            val u = m.optString("videoUrl").takeIf { it.startsWith("http") } ?: continue
                            variants += Variant(qualityOf(m.opt("quality")), Plan.Direct(u, HEADERS))
                        }
                    }
                } else {
                    variants += Variant(qualityOf(d.opt("quality")), Plan.Direct(videoUrl, HEADERS))
                }
                "hls" -> variants += Variant(qualityOf(d.opt("quality")), Plan.Hls(videoUrl, null, HEADERS))
            }
        }
        if (variants.isEmpty()) err("Aucun flux vidéo exploitable sur la page Pornhub")
        // À hauteur égale, MP4 direct (plus simple) avant HLS
        val sorted = variants.sortedWith(
            compareByDescending<Variant> { it.height ?: -1 }.thenBy { if (it.plan is Plan.Direct) 0 else 1 }
        )
        val duration = Regex(""""video_duration"\s*:\s*"?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: htmlDuration(html)
        return listOf(Resolved(viewkey, title, sorted, thumbnail = ogImage(html), durationSec = duration))
    }

    private fun blockedMessage(site: String) =
        "$site (groupe Aylo, comme Pornhub, YouPorn et RedTube) bloque l'accès depuis la France " +
            "(loi sur la vérification d'âge) : essaie avec un VPN"

    /** Extrait le tableau JSON "mediaDefinitions" (comptage des crochets). */
    internal fun mediaDefinitions(html: String): JSONArray? {
        val key = html.indexOf("\"mediaDefinitions\"")
        if (key < 0) return null
        val start = html.indexOf('[', key)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var i = start
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> if (--depth == 0) return runCatching { JSONArray(html.substring(start, i + 1)) }.getOrNull()
            }
            i++
        }
        return null
    }

    private fun qualityOf(q: Any?): Int? = when (q) {
        is Number -> q.toInt()
        is String -> q.filter { it.isDigit() }.toIntOrNull()
        is JSONArray -> (0 until q.length()).mapNotNull { qualityOf(q.opt(it)) }.maxOrNull()
        else -> null
    }
}

// ---------------------------------------------------------------- Twitter / X

/**
 * 1. API "syndication" de Twitter (celle des tweets intégrés, sans compte)
 * 2. secours : API publiques fxtwitter puis vxtwitter (utile pour les tweets marqués "sensibles")
 */
object TwitterExtractor : Extractor {

    internal class Vid(val variants: List<Variant>, val thumb: String?, val duration: Int? = null)

    /** Un post avec ses médias ([media] : vidéos / GIF d'abord, puis images, dans le même ordre partout). */
    internal class Found(val text: String?, val user: String?, val media: List<Vid>, val id: String = "")

    private const val MAX_ACCOUNT_MEDIA = 150

    /**
     * Un post (vidéos, GIF, images) ou un compte (liste de ses médias, à cocher dans l'aperçu).
     * Post : API "syndication" de X (tweets intégrés, sans compte), puis fxtwitter, puis vxtwitter.
     * Compte : API « médias d'un profil » d'FxEmbed (api.fxtwitter.com/2/profile/<pseudo>/media), puis la page
     * publique d'intégration de la timeline (syndication.twitter.com).
     */
    override fun resolve(url: String): List<Resolved> {
        val tweetId = Links.TWEET_ID.find(URI(url).path ?: "")?.groupValues?.get(1)
        if (tweetId != null) return tweet(tweetId)
        val handle = Links.twitterHandle(url) ?: err("Lien X/Twitter non reconnu (ni un post, ni un compte)")
        return account(handle)
    }

    private fun tweet(id: String): List<Resolved> {
        val found = listOf(::syndication, ::fxtwitter, ::vxtwitter).firstNotNullOfOrNull { source ->
            runCatching { source(id) }.getOrNull()?.takeIf { it.media.isNotEmpty() }
        } ?: err("Aucune vidéo ni image trouvée dans ce post (supprimé, privé, ou sans média)")
        return resolvedOf(found)
    }

    private fun account(handle: String): List<Resolved> {
        val errors = ArrayList<String>()
        val founds = listOf(::fxProfile, ::syndicationProfile).firstNotNullOfOrNull { source ->
            runCatching { source(handle) }.onFailure { errors += it.message ?: it.javaClass.simpleName }.getOrNull()
                ?.takeIf { f -> f.isNotEmpty() }
        } ?: err(
            "Aucun média trouvé sur @$handle : compte privé, sans vidéo ni image, ou X refuse la lecture sans connexion." +
                (if (errors.isNotEmpty()) "\n(" + errors.distinct().joinToString(" ; ") + ")" else "")
        )
        val seen = HashSet<String>()
        return founds.flatMap { resolvedOf(it) }.filter { seen.add(it.id) }.take(MAX_ACCOUNT_MEDIA)
    }

    /** Un post -> un élément par média (identifiant : id du post, suivi de -1, -2… s'il y a plusieurs médias). */
    private fun resolvedOf(f: Found): List<Resolved> {
        val text = f.text?.replace(Regex("""https?://t\.co/\S+"""), "")?.replace(Regex("""\s+"""), " ")?.trim()?.take(60)
        val title = listOfNotNull(f.user?.let { "@$it" }, text?.ifBlank { null }).joinToString(" ").ifBlank { null }
        return f.media.mapIndexed { i, v ->
            Resolved(
                if (f.media.size > 1) "${f.id}-${i + 1}" else f.id, title, v.variants, thumbnail = v.thumb,
                durationSec = v.duration, account = f.user?.let { "@$it" },
            )
        }
    }

    // ------------------------------------------------------------------ images

    /** Image en taille d'origine (pbs.twimg.com : ?name=orig). */
    fun photoOriginal(url: String): String =
        if (url.contains("pbs.twimg.com/media/") && !url.contains("name=")) url.substringBefore('?') + "?name=orig" else url

    private fun photoVid(url: String): Vid {
        val ext = GenericExtractor.extOf(url.substringBefore('?')).takeIf { it in setOf("jpg", "jpeg", "png", "webp") } ?: "jpg"
        val thumb = if (url.contains("pbs.twimg.com/media/") && !url.contains("name=")) url.substringBefore('?') + "?name=small" else url
        return Vid(listOf(Variant(null, Plan.Direct(photoOriginal(url), ext = ext))), thumb)
    }

    // ------------------------------------------------------------------ un post

    private fun heightFromUrl(u: String): Int? =
        Regex("""/(\d{2,4})x(\d{2,4})/""").find(u)?.let { minOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }

    private fun mp4Variants(arr: JSONArray?, urlKey: String = "url", typeKey: String = "content_type"): List<Variant> {
        if (arr == null) return emptyList()
        val list = ArrayList<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            val u = v.optString(urlKey).takeIf { it.startsWith("http") } ?: continue
            if (v.optString(typeKey, "video/mp4") != "video/mp4" && !u.contains(".mp4")) continue
            list += v.optLong("bitrate", 0) to u
        }
        return list.sortedByDescending { it.first }.map { Variant(heightFromUrl(it.second), Plan.Direct(it.second)) }
    }

    /** Médias au format "legacy" de X (syndication, timeline intégrée) : vidéos / GIF puis images. */
    private fun legacyVids(details: JSONArray?): List<Vid> {
        val videos = ArrayList<Vid>()
        val photos = ArrayList<Vid>()
        if (details == null) return emptyList()
        for (i in 0 until details.length()) {
            val m = details.optJSONObject(i) ?: continue
            when (m.optString("type")) {
                "video", "animated_gif" -> {
                    val vi = m.optJSONObject("video_info")
                    val variants = mp4Variants(vi?.optJSONArray("variants")).takeIf { it.isNotEmpty() } ?: continue
                    val ms = vi?.optLong("duration_millis", 0) ?: 0
                    videos += Vid(variants, m.optString("media_url_https").takeIf { u -> u.startsWith("http") }, (ms / 1000).toInt().takeIf { d -> d > 0 })
                }
                "photo" -> m.optString("media_url_https").takeIf { it.startsWith("http") }?.let { photos += photoVid(it) }
            }
        }
        return videos + photos
    }

    private fun syndication(id: String): Found {
        val token = syndicationToken(id)
        val json = JSONObject(Http.getText("https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=fr&token=$token"))
        return Found(
            json.optString("text").ifBlank { null }, json.optJSONObject("user")?.optString("screen_name"),
            legacyVids(json.optJSONArray("mediaDetails")), id,
        )
    }

    private fun fxtwitter(id: String): Found {
        val tweet = JSONObject(Http.getText("https://api.fxtwitter.com/status/$id")).optJSONObject("tweet")
            ?: err("fxtwitter : tweet introuvable")
        val media = tweet.optJSONObject("media")
        val arr = media?.optJSONArray("videos") ?: JSONArray()
        val videos = (0 until arr.length()).mapNotNull { i ->
            val v = arr.optJSONObject(i) ?: return@mapNotNull null
            val fromVariants = mp4Variants(v.optJSONArray("variants"))
            val list = fromVariants.ifEmpty {
                val u = v.optString("url").takeIf { it.startsWith("http") } ?: return@mapNotNull null
                val h = minOf(v.optInt("width", 0), v.optInt("height", 0)).takeIf { it > 0 }
                listOf(Variant(h, Plan.Direct(u)))
            }
            Vid(list, v.optString("thumbnail_url").takeIf { it.startsWith("http") }, v.optDouble("duration", 0.0).toInt().takeIf { it > 0 })
        }
        val pa = media?.optJSONArray("photos") ?: JSONArray()
        val photos = (0 until pa.length()).mapNotNull { i ->
            pa.optJSONObject(i)?.optString("url")?.takeIf { it.startsWith("http") }?.let(::photoVid)
        }
        return Found(tweet.optString("text").ifBlank { null }, tweet.optJSONObject("author")?.optString("screen_name"), videos + photos, id)
    }

    private fun vxtwitter(id: String): Found {
        val json = JSONObject(Http.getText("https://api.vxtwitter.com/Twitter/status/$id"))
        val arr = json.optJSONArray("media_extended") ?: JSONArray()
        val videos = ArrayList<Vid>()
        val photos = ArrayList<Vid>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val u = m.optString("url").takeIf { it.startsWith("http") } ?: continue
            when (m.optString("type")) {
                "video", "gif" -> {
                    val size = m.optJSONObject("size")
                    val h = size?.let { minOf(it.optInt("width", 0), it.optInt("height", 0)) }?.takeIf { it > 0 }
                    videos += Vid(
                        listOf(Variant(h, Plan.Direct(u))), m.optString("thumbnail_url").takeIf { it.startsWith("http") },
                        (m.optLong("duration_millis", 0) / 1000).toInt().takeIf { it > 0 },
                    )
                }
                "image" -> photos += photoVid(u)
            }
        }
        return Found(json.optString("text").ifBlank { null }, json.optString("user_screen_name").ifBlank { null }, videos + photos, id)
    }

    // ------------------------------------------------------------------ un compte

    /** API « médias d'un profil » d'FxEmbed : 100 posts par page, 3 pages au plus (cursor.bottom). */
    private fun fxProfile(handle: String): List<Found> {
        val out = ArrayList<Found>()
        var cursor: String? = null
        for (page in 0 until 3) {
            val q = "count=100" + (cursor?.let { "&cursor=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val json = JSONObject(Http.getText("https://api.fxtwitter.com/2/profile/${URLEncoder.encode(handle, "UTF-8")}/media?$q"))
            val results = json.optJSONArray("results") ?: break
            if (results.length() == 0) break
            for (i in 0 until results.length()) results.optJSONObject(i)?.let { st -> statusFound(st)?.let { out += it } }
            cursor = json.optJSONObject("cursor")?.optString("bottom")?.takeIf { it.isNotBlank() && it != "null" } ?: break
            if (out.sumOf { it.media.size } >= MAX_ACCOUNT_MEDIA) break
        }
        return out
    }

    /** Un post de la réponse FxEmbed v2 (champ media : videos[], photos[]). */
    internal fun statusFound(st: JSONObject): Found? {
        val id = st.optString("id").takeIf { it.isNotBlank() } ?: return null
        val media = st.optJSONObject("media") ?: return null
        val vids = ArrayList<Vid>()
        val videos = media.optJSONArray("videos")
        for (i in 0 until (videos?.length() ?: 0)) videos?.optJSONObject(i)?.let { v2Video(it) }?.let { vids += it }
        val photos = media.optJSONArray("photos")
        for (i in 0 until (photos?.length() ?: 0)) {
            val ph = photos?.optJSONObject(i) ?: continue
            val url = ph.optString("url").takeIf { it.startsWith("http") } ?: continue
            val gif = ph.optString("transcode_url").takeIf { ph.optString("type") == "gif" && it.startsWith("http") }
            vids += if (gif != null) Vid(listOf(Variant(null, Plan.Direct(gif))), url) else photoVid(url)
        }
        if (vids.isEmpty()) return null
        val text = st.optString("text").ifBlank { null }
        return Found(text, st.optJSONObject("author")?.optString("screen_name")?.ifBlank { null }, vids, id)
    }

    private fun v2Video(v: JSONObject): Vid? {
        val formats = v.optJSONArray("formats")
        val mp4 = ArrayList<Triple<Int?, Long, Pair<String, Boolean>>>() // hauteur, débit, (adresse, h264 ?)
        for (i in 0 until (formats?.length() ?: 0)) {
            val f = formats?.optJSONObject(i) ?: continue
            val u = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            if (f.optString("container") != "mp4" && !u.contains(".mp4")) continue
            val h = minOf(f.optInt("width", 0), f.optInt("height", 0)).takeIf { it > 0 }
            mp4 += Triple(h, f.optLong("bitrate", 0), u to (f.optString("codec").let { it.isEmpty() || it == "h264" }))
        }
        // Une variante par hauteur : H.264 d'abord (lu partout), sinon le meilleur débit
        val variants = mp4.groupBy { it.first }.values.map { g -> g.sortedWith(compareByDescending<Triple<Int?, Long, Pair<String, Boolean>>> { it.third.second }.thenByDescending { it.second }).first() }
            .sortedByDescending { it.first ?: -1 }.map { Variant(it.first, Plan.Direct(it.third.first)) }
            .ifEmpty {
                val u = v.optString("url").takeIf { it.startsWith("http") } ?: return null
                listOf(Variant(minOf(v.optInt("width", 0), v.optInt("height", 0)).takeIf { it > 0 }, Plan.Direct(u)))
            }
        return Vid(variants, v.optString("thumbnail_url").takeIf { it.startsWith("http") }, v.optDouble("duration", 0.0).toInt().takeIf { it > 0 })
    }

    /** Repli : timeline intégrée publique (syndication.twitter.com), données dans __NEXT_DATA__. */
    private fun syndicationProfile(handle: String): List<Found> {
        val html = Http.getText("https://syndication.twitter.com/srv/timeline-profile/screen-name/${URLEncoder.encode(handle, "UTF-8")}?showReplies=false")
        val data = Regex("""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?: err("timeline publique indisponible")
        return parseSyndicationTimeline(JSONObject(data))
    }

    internal fun parseSyndicationTimeline(root: JSONObject): List<Found> {
        val entries = root.optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("timeline")?.optJSONArray("entries")
            ?: return emptyList()
        val out = ArrayList<Found>()
        for (i in 0 until entries.length()) {
            val t = entries.optJSONObject(i)?.optJSONObject("content")?.optJSONObject("tweet") ?: continue
            if (t.has("retweeted_status")) continue // reposts : pas des médias du compte
            val id = t.optString("id_str").takeIf { it.isNotBlank() } ?: continue
            val media = legacyVids((t.optJSONObject("extended_entities") ?: t.optJSONObject("entities"))?.optJSONArray("media"))
            if (media.isEmpty()) continue
            out += Found(
                t.optString("full_text").ifBlank { t.optString("text") }.ifBlank { null },
                t.optJSONObject("user")?.optString("screen_name")?.ifBlank { null }, media, id,
            )
        }
        return out
    }

    /** Jeton exigé par l'API syndication : ((id / 1e15) * π).toString(36) sans les 0 ni le point (calcul JavaScript). */
    fun syndicationToken(id: String): String =
        jsToString36((id.toDouble() / 1e15) * Math.PI).replace(Regex("(0+|\\.)"), "")

    /** Reproduction de Number.prototype.toString(36) de JavaScript (algorithme de V8) pour un nombre positif. */
    fun jsToString36(value: Double): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
        var integer = Math.floor(value)
        var fraction = value - integer
        var delta = maxOf(0.5 * (Math.nextUp(value) - value), Math.nextUp(0.0))
        val frac = StringBuilder()
        if (fraction >= delta) {
            do {
                fraction *= 36
                delta *= 36
                val digit = fraction.toInt()
                frac.append(chars[digit])
                fraction -= digit
                if (fraction > 0.5 || (fraction == 0.5 && (digit and 1) == 1)) {
                    if (fraction + delta > 1) {
                        // arrondi au supérieur avec propagation de la retenue
                        while (true) {
                            if (frac.isEmpty()) {
                                integer += 1
                                break
                            }
                            val d = chars.indexOf(frac[frac.length - 1])
                            if (d + 1 < 36) {
                                frac.setCharAt(frac.length - 1, chars[d + 1])
                                break
                            }
                            frac.setLength(frac.length - 1)
                        }
                        break
                    }
                }
            } while (fraction >= delta)
        }
        val intPart = StringBuilder()
        var n = integer
        do {
            val r = n % 36
            intPart.insert(0, chars[r.toInt()])
            n = (n - r) / 36
        } while (n > 0)
        return if (frac.isEmpty()) intPart.toString() else "$intPart.$frac"
    }
}

// ---------------------------------------------------------------- Reddit

/**
 * API JSON publique de Reddit (URL du post + ".json").
 * Vidéos hébergées sur Reddit : flux DASH (vidéo et audio séparés, réunis ensuite).
 * Posts qui pointent vers RedGIFs / Imgur / i.redd.it : récupérés aussi.
 */
object RedditExtractor : Extractor {
    private val HEADERS = mapOf("Cookie" to "over18=1")

    override fun resolve(url: String): List<Resolved> {
        var u = url
        val host = URI(u).host?.lowercase() ?: ""
        // Liens courts (redd.it, v.redd.it, /r/x/s/…) : suivre la redirection jusqu'au post
        if (host == "redd.it" || host == "v.redd.it" || Regex("""/s/[A-Za-z0-9]+""").containsMatchIn(URI(u).path ?: "")) {
            u = runCatching { Http.finalUrl(u, HEADERS) }.getOrDefault(u)
            if (URI(u).path?.contains("/comments/") != true) {
                // Redirection non suivie (page HTML intermédiaire) : on cherche le lien du post dans la page
                val page = runCatching { Http.getText(url, HEADERS) }.getOrDefault("")
                postPath(page)?.let { u = "https://www.reddit.com$it" }
            }
        }
        val path = URI(u).path?.trimEnd('/') ?: err("Lien Reddit invalide")
        if (!path.contains("/comments/")) err("Ce lien Reddit n'est pas un post (il faut un lien …/comments/… ou un lien de partage)")
        val errors = ArrayList<String>()
        val postId = Regex("""/comments/([a-z0-9]+)""").find(path)?.groupValues?.get(1)
        val json = listOfNotNull(
            "https://www.reddit.com$path.json?raw_json=1",
            "https://old.reddit.com$path.json?raw_json=1",
            postId?.let { "https://www.reddit.com/comments/$it.json?raw_json=1" },
        ).firstNotNullOfOrNull { api ->
            try {
                JSONArray(Http.getText(api, HEADERS))
            } catch (e: Exception) {
                errors += (if (e is RedgifsApi.HttpError) "HTTP ${e.code}" else e.javaClass.simpleName)
                null
            }
        } ?: run {
            // Dernier recours : la vidéo directement dans la page du post (lecteur Reddit, flux HLS)
            runCatching { GenericExtractor.resolve("https://www.reddit.com$path/") }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { return it }
            err("Reddit refuse l'accès à ce post (${errors.distinct().joinToString(", ")}). Réessaie plus tard, ou vérifie dans le navigateur que le post existe toujours.")
        }
        var post = json.getJSONObject(0).getJSONObject("data").getJSONArray("children")
            .getJSONObject(0).getJSONObject("data")
        post.optJSONArray("crosspost_parent_list")?.optJSONObject(0)?.let { post = it }

        val id = post.optString("id")
        val title = post.optString("title").ifBlank { null }
        val author = post.optString("author").takeIf { it.isNotBlank() && it != "[deleted]" }
        val thumb = post.optJSONObject("preview")?.optJSONArray("images")?.optJSONObject(0)
            ?.optJSONObject("source")?.optString("url")?.takeIf { it.startsWith("http") }
            ?: post.optString("thumbnail").takeIf { it.startsWith("http") }

        // 1. Vidéo hébergée par Reddit
        val rv = post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("preview")?.optJSONObject("reddit_video_preview")
        if (rv != null) {
            return listOf(
                Resolved(id, title, redditVideo(rv), thumbnail = thumb, durationSec = rv.optInt("duration", 0).takeIf { it > 0 }, account = author)
            )
        }

        // 2. Galerie (images / GIF animés)
        if (post.optBoolean("is_gallery")) {
            val meta = post.optJSONObject("media_metadata")
            val items = post.optJSONObject("gallery_data")?.optJSONArray("items")
            if (meta != null && items != null) {
                val list = (0 until items.length()).mapNotNull { i ->
                    val mid = items.optJSONObject(i)?.optString("media_id") ?: return@mapNotNull null
                    val s = meta.optJSONObject(mid)?.optJSONObject("s") ?: return@mapNotNull null
                    val mp4 = s.optString("mp4").takeIf { it.startsWith("http") }
                    val img = s.optString("u").takeIf { it.startsWith("http") } ?: s.optString("gif").takeIf { it.startsWith("http") }
                    val plan = when {
                        mp4 != null -> Plan.Direct(mp4)
                        img != null -> Plan.Direct(img, ext = extOf(img, "jpg"))
                        else -> return@mapNotNull null
                    }
                    Resolved("$id-${i + 1}", title, listOf(Variant(null, plan)), thumbnail = img ?: thumb)
                }
                if (list.isNotEmpty()) return list
            }
        }

        // 3. Lien externe
        val link = post.optString("url_overridden_by_dest").ifBlank { post.optString("url") }
        RedgifsApi.parse(link)?.let { t ->
            if (t is RedgifsApi.Target.Single) {
                return listOf(Resolved(id, title, listOf(Variant(null, Plan.Redgifs(t.id))), thumbnail = thumb))
            }
        }
        val linkHost = runCatching { URI(link).host?.lowercase() }.getOrNull() ?: ""
        when {
            linkHost.endsWith("imgur.com") && link.endsWith(".gifv") ->
                return listOf(Resolved(id, title, listOf(Variant(null, Plan.Direct(link.removeSuffix(".gifv") + ".mp4"))), thumbnail = thumb))
            linkHost == "i.redd.it" || linkHost.endsWith("imgur.com") && Regex("""\.(mp4|gif|jpe?g|png)$""").containsMatchIn(link) ->
                return listOf(Resolved(id, title, listOf(Variant(null, Plan.Direct(link, ext = extOf(link, "jpg")))), thumbnail = thumb ?: link))
        }
        err("Pas de vidéo dans ce post Reddit" + (if (linkHost.isNotEmpty()) " (lien vers $linkHost)" else ""))
    }

    private fun extOf(url: String, default: String) =
        url.substringBefore('?').substringAfterLast('.', default).lowercase().takeIf { it.length in 2..4 } ?: default

    /** Chemin "/r/…/comments/…" trouvé dans une page Reddit (lien canonique, permalien…). */
    internal fun postPath(html: String): String? =
        Regex("""(?:https://(?:www|old|new)\.reddit\.com)?(/r/[A-Za-z0-9_]+/comments/[a-z0-9]+(?:/[^"'\s<>?#]*)?)""").find(html)?.groupValues?.get(1)

    private fun redditVideo(rv: JSONObject): List<Variant> {
        val fallback = rv.optString("fallback_url").takeIf { it.startsWith("http") }
        val dash = rv.optString("dash_url").takeIf { it.startsWith("http") }
        // Base "https://v.redd.it/<id>/"
        val base = (fallback ?: dash)?.substringBefore('?')?.substringBeforeLast('/')?.plus("/")
            ?: err("Vidéo Reddit sans URL")

        if (dash != null) {
            runCatching { parseMpd(Http.getText(dash, HEADERS), base) }.getOrNull()?.let { (videos, audio) ->
                if (videos.isNotEmpty()) {
                    return videos.sortedByDescending { it.first }.map { (h, v) -> Variant(h, Plan.Split(v, audio, HEADERS)) }
                }
            }
        }
        // Secours : fallback_url (sans son) + fichier audio deviné
        val video = fallback ?: err("Vidéo Reddit sans flux exploitable")
        val audio = listOf("DASH_AUDIO_128.mp4", "DASH_AUDIO_64.mp4", "DASH_audio.mp4", "audio")
            .map { base + it }.firstOrNull { Http.exists(it, HEADERS) }
        val h = rv.optInt("height", 0).takeIf { it > 0 }?.let { minOf(it, rv.optInt("width", it)) }
        return listOf(Variant(h, Plan.Split(video, audio, HEADERS)))
    }

    /** @return (liste (hauteur, url vidéo), url audio ou null) */
    fun parseMpd(mpd: String, base: String): Pair<List<Pair<Int?, String>>, String?> {
        val videos = ArrayList<Pair<Int?, String>>()
        var audio: Pair<Long, String>? = null
        val repRe = Regex("""<Representation\b([^>]*)>(.*?)</Representation>""", RegexOption.DOT_MATCHES_ALL)
        fun attr(a: String, name: String) = Regex("""\b$name="([^"]*)"""").find(a)?.groupValues?.get(1)
        for (set in mpd.split("<AdaptationSet").drop(1)) {
            val head = set.substringBefore('>')
            val isAudio = head.contains("audio", ignoreCase = true)
            for (m in repRe.findAll(set)) {
                val a = m.groupValues[1]
                val baseUrl = Regex("""<BaseURL>([^<]+)</BaseURL>""").find(m.groupValues[2])?.groupValues?.get(1)?.trim() ?: continue
                val full = Http.resolve(base, URLDecoder.decode(baseUrl, "UTF-8"))
                val repIsAudio = isAudio || attr(a, "mimeType")?.startsWith("audio") == true
                if (repIsAudio) {
                    val bw = attr(a, "bandwidth")?.toLongOrNull() ?: 0
                    if (audio == null || bw > audio.first) audio = bw to full
                } else {
                    val w = attr(a, "width")?.toIntOrNull()
                    val h = attr(a, "height")?.toIntOrNull()
                    videos += (if (w != null && h != null) minOf(w, h) else h) to full
                }
            }
        }
        return videos to audio?.second
    }
}

// ---------------------------------------------------------------- YouTube

/**
 * API interne de YouTube ("InnerTube", /youtubei/v1/player), en se présentant comme une appli officielle
 * dont les adresses de téléchargement ne sont ni chiffrées ni soumises au jeton anti-robot.
 *
 * Calqué sur yt-dlp (version de nov. 2026) : sans moteur JavaScript, il n'utilise que le client
 * "visionos" (YouTube sur Apple Vision Pro). Les clients iOS/Android exigent désormais un jeton
 * ("PO token") et ne servent qu'en dernier recours. Avant la requête, la page de la vidéo est visitée
 * pour obtenir l'identifiant de visiteur et les cookies, comme le fait yt-dlp.
 *
 * Pub avant la vidéo : YouTube refuse les fichiers (403) tant que sa durée n'est pas écoulée ;
 * [Resolved.availableAt] indique quand le téléchargement peut commencer (voir Downloader).
 *
 * Si ça casse : comparer CLIENTS avec INNERTUBE_CLIENTS dans yt_dlp/extractor/youtube/_base.py.
 */
object YoutubeExtractor : Extractor {

    private class Client(
        val name: String,
        val id: Int,
        val version: String,
        val userAgent: String,
        val extra: Map<String, Any>,
    )

    private val CLIENTS = listOf(
        Client(
            "VISIONOS", 101, "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            mapOf("deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471"),
        ),
        Client(
            "IOS", 5, "21.26.4",
            "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone", "osVersion" to "18.3.2.22D82"),
        ),
        Client(
            "ANDROID", 3, "21.26.364",
            "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
            mapOf("androidSdkVersion" to 30, "osName" to "Android", "osVersion" to "11"),
        ),
    )

    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

    /** Session : identifiant de visiteur + cookies récupérés sur la page de la vidéo. */
    private class Session(var visitorData: String?, val cookies: String?)

    override fun resolve(url: String): List<Resolved> {
        val id = Links.youtubeId(url) ?: err("Lien YouTube sans identifiant de vidéo")
        val session = runCatching { openSession(id) }.getOrElse { Session(null, null) }
        val errors = ArrayList<String>()
        var title: String? = null
        var duration: Int? = null
        var author: String? = null
        var availableAt = 0L
        val collected = ArrayList<Variant>()
        for (client in CLIENTS) {
            for (attempt in 0..1) {
                val hadVisitor = session.visitorData != null
                val json = try {
                    player(client, id, session)
                } catch (e: Exception) {
                    errors += "${client.name} : ${e.message ?: e.javaClass.simpleName}"
                    break
                }
                json.optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
                    ?.let { session.visitorData = it }
                val status = json.optJSONObject("playabilityStatus")
                if (status?.optString("status") != "OK") {
                    errors += "${client.name} : " + (status?.optString("reason")?.takeIf { it.isNotBlank() } ?: status?.optString("status") ?: "réponse vide")
                    // Un 2e essai avec l'identifiant de visiteur obtenu peut lever la vérification "robot"
                    if (attempt == 0 && !hadVisitor && session.visitorData != null) continue
                    break
                }
                val details = json.optJSONObject("videoDetails")
                if (details?.optBoolean("isLive") == true) err("Les directs YouTube ne sont pas pris en charge")
                val variants = json.optJSONObject("streamingData")?.let { variantsFrom(it, client) } ?: emptyList()
                if (variants.isEmpty()) {
                    errors += "${client.name} : aucun format téléchargeable"
                    break
                }
                if (title == null) title = details?.optString("title")?.takeIf { it.isNotBlank() }
                if (duration == null) duration = details?.optString("lengthSeconds")?.toIntOrNull()?.takeIf { it > 0 }
                if (author == null) author = details?.optString("author")?.takeIf { it.isNotBlank() }
                val wait = adWaitSeconds(json)
                if (wait > 0) {
                    availableAt = maxOf(availableAt, System.currentTimeMillis() + wait * 1000L)
                } else if (!accessible(variants.first())) {
                    // (test impossible pendant l'attente d'une pub : les fichiers sont refusés jusque-là)
                    errors += "${client.name} : accès au fichier refusé"
                    break
                }
                collected += variants
                break
            }
        }
        // Formats de toutes les applis qui ont répondu : si l'un est refusé (403) au téléchargement,
        // le suivant est essayé automatiquement (voir Downloader).
        if (collected.isNotEmpty()) {
            return listOf(
                Resolved(id, title, collected, availableAt, errors, thumbnail = "https://i.ytimg.com/vi/$id/hqdefault.jpg", durationSec = duration, account = author)
            )
        }
        val all = errors.joinToString("\n")
        err(
            when {
                listOf("bot", "robot", "Sign in", "Connectez-vous").any { all.contains(it, ignoreCase = true) } ->
                    "YouTube demande de confirmer que tu n'es pas un robot : réessaie plus tard ou depuis un autre réseau (Wi-Fi / 4G)"
                listOf(" age", "âge").any { all.contains(it, ignoreCase = true) } ->
                    "Vidéo YouTube soumise à une limite d'âge (connexion requise) : non prise en charge"
                listOf("private", "privée", "unavailable", "indisponible").any { all.contains(it, ignoreCase = true) } ->
                    "Vidéo YouTube privée ou indisponible"
                else -> "YouTube a refusé le téléchargement :\n$all"
            }
        )
    }

    /** Visite de la page de la vidéo (comme yt-dlp) : VISITOR_DATA + cookies de session. */
    private fun openSession(id: String): Session {
        val c = Http.open("https://www.youtube.com/watch?v=$id&bpctr=9999999999&has_verified=1")
        try {
            val html = c.inputStream.bufferedReader().use { it.readText() }
            val cookies = c.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
                .map { it.substringBefore(';') }
                .filter { it.contains('=') }
                .joinToString("; ")
                .ifBlank { null }
            val visitor = Regex(""""VISITOR_DATA"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            return Session(visitor, cookies)
        } finally {
            c.disconnect()
        }
    }

    private fun player(c: Client, id: String, session: Session): JSONObject {
        val client = JSONObject()
            .put("clientName", c.name)
            .put("clientVersion", c.version)
            .put("userAgent", c.userAgent)
            .put("hl", "en")
        c.extra.forEach { (k, v) -> client.put(k, v) }
        session.visitorData?.let { client.put("visitorData", it) }
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put(
                "playbackContext",
                JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS")),
            )
        val headers = HashMap<String, String>()
        headers["User-Agent"] = c.userAgent
        headers["X-YouTube-Client-Name"] = c.id.toString()
        headers["X-YouTube-Client-Version"] = c.version
        headers["Origin"] = "https://www.youtube.com"
        session.visitorData?.let { headers["X-Goog-Visitor-Id"] = it }
        session.cookies?.let { headers["Cookie"] = it }
        val (code, text) = Http.postJson(PLAYER_URL, body.toString(), headers)
        if (code !in 200..299) throw RedgifsApi.HttpError(code, "HTTP $code")
        return JSONObject(text)
    }

    /**
     * Durée (s) de la pub d'avant-vidéo, pendant laquelle les fichiers sont refusés
     * (même calcul que _get_available_at_timestamp de yt-dlp : durée, ou délai avant "Ignorer").
     */
    internal fun adWaitSeconds(pr: JSONObject): Int {
        val renderers = ArrayList<JSONObject>()
        pr.optJSONArray("adPlacements")?.let { arr ->
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i)?.optJSONObject("adPlacementRenderer") ?: continue
                val kind = r.optJSONObject("config")?.optJSONObject("adPlacementConfig")?.optString("kind")
                if (kind != "AD_PLACEMENT_KIND_START") continue
                r.optJSONObject("renderer")?.optJSONObject("instreamVideoAdRenderer")?.let { renderers += it }
            }
        }
        pr.optJSONArray("adSlots")?.let { arr ->
            for (i in 0 until arr.length()) {
                val slot = arr.optJSONObject(i)?.optJSONObject("adSlotRenderer") ?: continue
                val trigger = slot.optJSONObject("adSlotMetadata")?.optString("triggerEvent")
                if (trigger != "SLOT_TRIGGER_EVENT_BEFORE_CONTENT") continue
                val content = slot.optJSONObject("fulfillmentContent")?.optJSONObject("fulfilledLayout")
                    ?.optJSONObject("playerBytesAdLayoutRenderer")?.optJSONObject("renderingContent") ?: continue
                content.optJSONObject("instreamVideoAdRenderer")?.let { renderers += it }
                content.optJSONObject("playerBytesSequentialLayoutRenderer")?.optJSONArray("sequentialLayouts")?.let { seq ->
                    for (j in 0 until seq.length()) {
                        seq.optJSONObject(j)?.optJSONObject("playerBytesAdLayoutRenderer")?.optJSONObject("renderingContent")
                            ?.optJSONObject("instreamVideoAdRenderer")?.let { renderers += it }
                    }
                }
            }
        }
        var total = 0.0
        for (r in renderers) {
            val skip = r.optDouble("skipOffsetMilliseconds", Double.NaN).takeIf { !it.isNaN() }?.div(1000)
            val length = Regex("""(?:^|&)length_seconds=(\d+)""").findAll(r.optString("playerVars"))
                .lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
            total += skip ?: length ?: 0.0
        }
        return Math.ceil(total).toInt()
    }

    private class Fmt(
        val url: String,
        val mime: String,
        val height: Int?,
        val bitrate: Long,
        val size: Long?,
        val defaultAudio: Boolean,
    )

    private fun formats(arr: JSONArray?): List<Fmt> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val f = arr.optJSONObject(i) ?: return@mapNotNull null
            // Pas d'URL directe = signature chiffrée (non géré) : format ignoré
            val u = f.optString("url").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            if (f.optBoolean("isDrc")) return@mapNotNull null
            val w = f.optInt("width", 0)
            val h = f.optInt("height", 0)
            Fmt(
                u,
                f.optString("mimeType"),
                if (w > 0 && h > 0) minOf(w, h) else h.takeIf { it > 0 },
                f.optLong("bitrate", 0),
                f.optString("contentLength").toLongOrNull(),
                f.optJSONObject("audioTrack")?.optBoolean("audioIsDefault", false) ?: true,
            )
        }
    }

    /** Formats retenus pour une réponse "streamingData" (avec la 1re appli de la liste). */
    internal fun variantsFor(sd: JSONObject): List<Variant> = variantsFrom(sd, CLIENTS.first())

    private fun variantsFrom(sd: JSONObject, client: Client): List<Variant> =
        rawVariants(sd, client).map { Variant(it.height, it.plan, client.name) }

    private fun bestAudio(list: List<Fmt>, mimePrefix: String) = list.filter { it.mime.startsWith(mimePrefix) }
        .sortedWith(compareByDescending<Fmt> { it.defaultAudio }.thenByDescending { it.bitrate })
        .firstOrNull()

    /** Rang de préférence d'un codec vidéo (plus petit = mieux) ; null = non pris en charge. */
    private fun videoRank(mime: String): Int? = when {
        mime.startsWith("video/mp4") && mime.contains("avc1") -> 0 // H.264 : lu partout
        mime.startsWith("video/mp4") && (mime.contains("hvc1") || mime.contains("hev1")) -> 1 // HEVC en MP4
        // VP9 + Opus en WebM : l'assemblage WebM avec Opus n'existe qu'à partir d'Android 10
        mime.startsWith("video/webm") && mime.contains("vp9") && android.os.Build.VERSION.SDK_INT !in 1..28 -> 2
        else -> null
    }

    private fun rawVariants(sd: JSONObject, client: Client): List<Variant> {
        val headers = mapOf("User-Agent" to client.userAgent)
        val result = ArrayList<Variant>()

        val adaptive = formats(sd.optJSONArray("adaptiveFormats"))
        val m4a = bestAudio(adaptive, "audio/mp4")
        val opus = bestAudio(adaptive, "audio/webm")
        // Une variante par hauteur : meilleur codec pris en charge, puis meilleur débit
        adaptive.filter { it.height != null && videoRank(it.mime) != null }
            .groupBy { it.height }
            .forEach { (_, list) ->
                val v = list.sortedWith(compareBy<Fmt> { videoRank(it.mime) }.thenByDescending { it.bitrate })
                    .firstOrNull { (if (it.mime.startsWith("video/webm")) opus else m4a) != null } ?: return@forEach
                val webm = v.mime.startsWith("video/webm")
                val audio = (if (webm) opus else m4a)!!
                result += Variant(
                    v.height,
                    Plan.Split(v.url, audio.url, headers, v.size, audio.size, container = if (webm) "webm" else "mp4"),
                )
            }
        // MP4 tout-en-un (généralement 360p)
        formats(sd.optJSONArray("formats")).filter { it.mime.startsWith("video/mp4") }
            .forEach { result += Variant(it.height, Plan.Direct(it.url, headers)) }
        // HLS (selon le client)
        sd.optString("hlsManifestUrl").takeIf { it.startsWith("http") }?.let { hls ->
            runCatching { result += Extractors.hlsVariants(hls, headers) }
        }
        // À hauteur égale : vidéo+son séparés (meilleur débit) avant tout-en-un, puis HLS
        return result.sortedWith(
            compareByDescending<Variant> { it.height ?: -1 }.thenBy {
                when (it.plan) {
                    is Plan.Split -> 0
                    is Plan.Direct -> 1
                    else -> 2
                }
            }
        )
    }

    /** Teste la variante principale (les adresses peuvent exiger un jeton que ce client n'a pas). */
    private fun accessible(v: Variant): Boolean = when (val p = v.plan) {
        is Plan.Split -> Http.probe(p.videoUrl, p.headers) && (p.audioUrl == null || Http.probe(p.audioUrl, p.headers))
        is Plan.Direct -> Http.probe(p.url, p.headers)
        else -> true
    }
}

// ---------------------------------------------------------------- Eporner

/**
 * Calqué sur l'extracteur Eporner de yt-dlp : la page contient un hash de 32 caractères hexadécimaux ;
 * transformé (chaque bloc de 8 -> base 36), il donne accès à /xhr/video/<id> qui liste les MP4
 * par qualité ("1080p(30fps)", …) et un flux HLS.
 */
object EpornerExtractor : Extractor {

    override fun resolve(url: String): List<Resolved> {
        // La page peut rediriger vers une autre adresse : l'identifiant est pris sur l'adresse finale
        val c = Http.openOk(url)
        val html: String
        val finalUrl: String
        try {
            finalUrl = c.url.toString()
            html = c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
        val id = Links.EPORNER_ID.find(URI(finalUrl).path ?: "")?.groupValues?.get(1)
            ?: Links.EPORNER_ID.find(URI(url).path ?: "")?.groupValues?.get(1)
            ?: err("Lien Eporner sans identifiant de vidéo")
        val hash = Regex("""hash\s*[:=]\s*["']([\da-f]{32})""").find(html)?.groupValues?.get(1)
            ?: err("Aucune vidéo trouvée sur la page Eporner (supprimée, ou page de vérification d'âge)")
        val title = Regex("""<meta property="og:title" content="([^"]*)"""").find(html)?.groupValues?.get(1)?.let(Http::decodeEntities)
            ?: Regex("""<title>(.+?) - EPORNER""").find(html)?.groupValues?.get(1)?.let(Http::decodeEntities)

        val headers = mapOf("Referer" to finalUrl)
        val json = JSONObject(
            Http.getText(
                "https://www.eporner.com/xhr/video/$id?hash=${calcHash(hash)}" +
                    "&device=generic&domain=www.eporner.com&fallback=false",
                headers,
            )
        )
        if (json.has("available") && !json.optBoolean("available", true)) {
            err("Eporner : " + json.optString("message", "vidéo indisponible"))
        }
        val variants = variantsFrom(json.optJSONObject("sources") ?: err("Eporner : aucune source vidéo"), headers)
        if (variants.isEmpty()) err("Eporner : aucun format téléchargeable")
        return listOf(Resolved(id, title, variants, thumbnail = ogImage(html), durationSec = htmlDuration(html)))
    }

    /** yt-dlp calc_hash : chaque bloc de 8 caractères hexadécimaux -> base 36 (0-9a-z), concaténés. */
    fun calcHash(hash: String): String =
        (0 until 32 step 8).joinToString("") { java.lang.Long.parseLong(hash.substring(it, it + 8), 16).toString(36) }

    /** Formats de "sources" : MP4 par qualité (ex. "1080p(30fps)"), puis HLS en secours. */
    internal fun variantsFrom(sources: JSONObject, headers: Map<String, String>): List<Variant> {
        val result = ArrayList<Variant>()
        for (kind in sources.keys()) {
            val formats = sources.optJSONObject(kind) ?: continue
            for (formatId in formats.keys()) {
                val src = formats.optJSONObject(formatId)?.optString("src")?.takeIf { it.startsWith("http") } ?: continue
                if (kind == "hls") {
                    runCatching { result += Extractors.hlsVariants(src, headers) }
                } else {
                    val height = Regex("""(\d+)[pP]""").find(formatId)?.groupValues?.get(1)?.toIntOrNull()
                    result += Variant(height, Plan.Direct(src, headers))
                }
            }
        }
        // À hauteur égale : MP4 direct avant HLS
        return result.sortedWith(
            compareByDescending<Variant> { it.height ?: -1 }.thenBy { if (it.plan is Plan.Direct) 0 else 1 }
        )
    }
}
