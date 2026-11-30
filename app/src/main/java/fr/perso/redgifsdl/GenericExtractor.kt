package fr.perso.redgifsdl

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.security.MessageDigest

/**
 * Extracteur "n'importe quel lien" : trouve les vidéos d'une page web quelconque.
 *
 * Inspiré de l'extracteur "generic" de yt-dlp (yt_dlp/extractor/generic.py, common.py
 * _parse_html5_media_entries) et de jsoup (lecture du HTML par sélecteurs CSS). Dans l'ordre :
 *  1. lien direct vers une vidéo (type MIME / extension) ou un flux HLS ;
 *  2. balises <video>, <amp-video>, <source> (src, data-src, data-video-src, data-source, poster) ;
 *  3. JSON-LD schema.org VideoObject (contentUrl, embedUrl, thumbnailUrl, name) ;
 *  4. balises meta og:video, twitter:player:stream ;
 *  5. lecteurs JS courants (JW Player, Flowplayer, "file:" / "video_url:") ;
 *  6. toute adresse .mp4 / .m3u8 / .webm / .mov dans le code source (y compris "https:\/\/…") ;
 *  7. lecteurs intégrés (iframe, twitter:player) d'un site déjà pris en charge -> extracteur de ce site ;
 *  8. redirection <meta http-equiv="refresh">.
 * Les éléments trouvés sont proposés dans l'aperçu, où l'on décoche ce qu'on ne veut pas.
 */
object GenericExtractor : Extractor {

    private const val MAX_PAGE = 8 * 1024 * 1024
    private const val MAX_ITEMS = 100
    private val VIDEO_EXT = setOf("mp4", "m4v", "webm", "mov", "m3u8")
    // Faux positifs écartés (comme check_video de yt-dlp)
    private val NOT_VIDEO_EXT = setOf("swf", "png", "jpg", "jpeg", "gif", "webp", "srt", "sbv", "sub", "vtt", "ttml", "js", "css", "xml", "json", "html")

    private val RAW_URL = Regex(
        """https?:(?:\\?/){2}[^\s"'<>()\\]+?\.(?:mp4|m4v|webm|mov|m3u8)(?:\?[^\s"'<>]*)?(?=["'\s<>)\\]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val PLAYER_PATTERNS = listOf(
        // JW Player : jwplayer("x").setup({ file: "…" }) / sources: [{ file: "…" }]
        Regex("""(?s)(?:jw_plugins|JWPlayerOptions|jwplayer\s*\(\s*["'][^'"]+["']\s*\)\s*\.setup).*?['"]?file['"]?\s*:\s*["'](.*?)["']"""),
        Regex("""flashvars:\s*['"](?:.*&)?file=(http[^'"&]*)"""),
        Regex("""[^A-Za-z0-9]?(?:file|source)=(http[^'"&]*)"""),
        Regex("""[^A-Za-z0-9]?(?:file|video_url)["']?:\s*["'](http[^'"]+)["']"""),
        // Flowplayer
        Regex("""(?s)flowplayer\("[^"]+",\s*\{[^}]+?\}\s*,\s*\{[^}]+?["']?clip["']?\s*:\s*\{\s*["']?url["']?\s*:\s*["']([^"']+)["']"""),
    )

    private class Candidate(
        val url: String,
        var thumb: String?,
        var title: String?,
        var duration: Int? = null,
        var preview: Boolean = false,
    )

    // Mots qui désignent une vignette / un aperçu plutôt que le lecteur principal
    private val PREVIEW_WORDS = Regex(
        """(?i)preview|thumb|teaser|hover|related|recommend|suggest|trailer|rollover|similar|miniature|vignette|\bcard\b|\btile\b|video-?item|\bgrid\b"""
    )
    private val AD_OR_SOCIAL = Regex(
        """(?i)doubleclick|googlesyndication|googletagmanager|facebook\.com|twitter\.com|x\.com/|instagram|disqus|recaptcha|adserver|exoclick|juicyads|trafficjunky|/ads?/|banner"""
    )
    private val PREVIEW_URL = Regex("""(?i)preview|trailer|teaser|/thumbs?/|vthumb|/vp/|_pv\.|-pv\.""")

    /** Page quelconque : une vidéo, plusieurs vidéos, ou une page de liste de vidéos (studio, actrice…). */
    override fun resolve(url: String): List<Resolved> = resolveTop(url, allowListing = true)

    /**
     * Page d'UNE vidéo (ouverte depuis une liste) : on veut le fichier de cette vidéo, jamais une nouvelle liste
     * (une page de vidéo contient des liens vers d'autres vidéos, qui ne sont pas la sienne).
     */
    fun resolveVideo(url: String): List<Resolved> = resolveTop(url, allowListing = false)

    private fun resolveTop(url: String, allowListing: Boolean): List<Resolved> {
        val first = runCatching { resolve(url, followRefresh = true, allowListing = allowListing) }
        val firstList = first.getOrNull()
        if (firstList != null && firstList.any { !it.preview }) return firstList
        // Page mobile (m.site.com) : le lecteur n'y est pas toujours dans la page ; on essaie la version bureau
        desktopUrl(url)?.let { desktop ->
            val second = runCatching { resolve(desktop, followRefresh = true, allowListing = allowListing) }.getOrNull()
            if (second != null && second.any { !it.preview }) return second
        }
        return firstList ?: throw (first.exceptionOrNull() ?: RedgifsApi.ApiException("Aucune vidéo trouvée sur cette page"))
    }

    /** "https://m.site.com/video/1" -> "https://www.site.com/video/1" (null si l'adresse n'est pas mobile). */
    fun desktopUrl(url: String): String? {
        val host = runCatching { URI(url).host }.getOrNull() ?: return null
        val m = Regex("""^(?:m|mobile|touch)\.(.+)$""", RegexOption.IGNORE_CASE).find(host) ?: return null
        return url.replaceFirst(host, "www." + m.groupValues[1])
    }

    private fun resolve(url: String, followRefresh: Boolean, depth: Int = 0, allowListing: Boolean = true): List<Resolved> {
        // 1. Lien direct ?
        val c = Http.openOk(url, mapOf("Accept" to "text/html,application/xhtml+xml,video/*,*/*;q=0.8"))
        val finalUrl: String
        val html: String
        try {
            finalUrl = c.url.toString()
            val type = (c.contentType ?: "").lowercase()
            val ext = extOf(finalUrl)
            if (type.startsWith("video/") || (ext in VIDEO_EXT && ext != "m3u8" && !type.contains("html"))) {
                return listOf(direct(finalUrl, null, fileTitle(finalUrl), null))
            }
            if (type.contains("mpegurl") || ext == "m3u8") {
                return listOf(resolved(finalUrl, fileTitle(finalUrl), null, null))
            }
            if (type.isNotEmpty() && !type.contains("html") && !type.contains("text") && !type.contains("xml")) {
                throw RedgifsApi.ApiException("Ce lien n'est ni une page web ni une vidéo ($type)")
            }
            html = c.inputStream.use { input ->
                val bytes = input.readNBytesCompat(MAX_PAGE)
                String(bytes, Charsets.UTF_8)
            }
        } finally {
            c.disconnect()
        }

        // Lecture simple du HTML ; si la page n'a pas de vidéo principale, navigateur invisible (JavaScript exécuté)
        val first = runCatching { analyze(html, finalUrl, followRefresh, emptyList(), depth, allowListing) }
        val firstList = first.getOrNull()
        if (firstList != null && firstList.any { !it.preview }) return firstList
        val page = WebSniffer.load(finalUrl)
        if (page != null) {
            // Adresse finale du navigateur : la page a pu rediriger (JavaScript) vers un autre site
            val second = runCatching {
                analyze(page.html.ifBlank { html }, page.url ?: finalUrl, false, page.urls, depth, allowListing)
            }.getOrNull()
            if (second != null && second.any { !it.preview }) return second
        }
        return firstList ?: throw (first.exceptionOrNull() ?: RedgifsApi.ApiException("Aucune vidéo trouvée sur cette page"))
    }

    /**
     * Analyse d'une page : vidéos, aperçus, liste de vidéos (page de studio / d'actrice).
     * [sniffed] : adresses demandées par la page pendant son exécution (navigateur invisible).
     */
    internal fun analyze(
        html: String, finalUrl: String, followRefresh: Boolean, sniffed: List<String>, depth: Int = 0, allowListing: Boolean = true,
    ): List<Resolved> {
        val doc = Jsoup.parse(html, finalUrl)
        val pageTitle = meta(doc, "og:title") ?: doc.title().takeIf { it.isNotBlank() }
        val pageThumb = metaUrl(doc, "og:image") ?: metaUrl(doc, "twitter:image")
        val found = LinkedHashMap<String, Candidate>()
        /** [trusted] : source sûre d'être une vidéo (balise <video>, VideoObject…), même sans extension. */
        fun add(
            raw: String?, thumb: String? = null, title: String? = null, trusted: Boolean = false,
            duration: Int? = null, preview: Boolean = false,
        ) {
            val u = normalize(raw, finalUrl) ?: return
            val ext = extOf(u)
            if (ext in NOT_VIDEO_EXT) return
            if (!trusted && ext !in VIDEO_EXT && !looksLikeVideo(u)) return
            val isPreview = preview || PREVIEW_URL.containsMatchIn(u.substringBefore('?'))
            val key = u.substringBefore('#')
            val existing = found[key]
            if (existing == null) {
                if (found.size < MAX_ITEMS) found[key] = Candidate(u, thumb, title, duration, isPreview)
            } else {
                if (existing.thumb == null) existing.thumb = thumb
                if (existing.title == null) existing.title = title
                if (existing.duration == null) existing.duration = duration
                if (!isPreview) existing.preview = false // vue ailleurs comme vidéo principale
            }
        }

        // 1b. Lecteur KVS (très répandu : xmegadrive et des centaines de "tubes") : adresses signées à décoder
        for (k in kvsVideos(html, finalUrl)) {
            add(k.url, k.thumb, k.title, trusted = true)
        }

        // 2. Balises HTML5
        for (v in doc.select("video, amp-video, dl8-video, dl8-live-video")) {
            val poster = v.absUrl("poster").ifBlank { null }
            val isPreview = isPreviewElement(v)
            for (attr in listOf("src", "data-src", "data-video-src", "data-source")) {
                add(v.attr(attr), poster, trusted = true, preview = isPreview)
            }
            for (s in v.select("source")) {
                add(s.attr("src").ifBlank { s.attr("data-src") }, poster, trusted = true, preview = isPreview)
            }
        }
        // 2b. Adresses vidéo dans les attributs de n'importe quel élément (data-video-url, lien "télécharger"…),
        //     y compris relatives ("/media/x.mp4") que la recherche brute du code source ne voit pas
        for (el in doc.getAllElements()) {
            if (el.tagName() in setOf("video", "source", "script", "style", "img")) continue
            for (a in el.attributes()) {
                val v = a.value
                if (v.length < 6 || v.length > 600 || v.contains(' ')) continue
                val e = extOf(v)
                if (e in VIDEO_EXT || (a.key.startsWith("data-") && Regex("""(?i)\.(?:mp4|m3u8|webm)(?:[?&#]|$)""").containsMatchIn(v))) {
                    add(v, el.absUrl("data-poster").ifBlank { el.absUrl("poster") }.ifBlank { null }, preview = isPreviewElement(el))
                }
            }
        }
        // 3. JSON-LD VideoObject
        val delegates = LinkedHashSet<String>()
        for (s in doc.select("script[type=application/ld+json]")) {
            runCatching { videoObjects(s.data()) }.getOrDefault(emptyList()).forEach { o ->
                val thumb = thumbOf(o.opt("thumbnailUrl"))
                val name = o.optString("name").ifBlank { null }
                add(o.optString("contentUrl"), thumb, name, trusted = true, duration = isoDuration(o.optString("duration")))
                o.optString("embedUrl").takeIf { it.startsWith("http") }?.let { delegates += it }
            }
        }
        // 4. Meta
        // og:video seulement si son type est une vidéo (pas un lecteur Flash/HTML), comme yt-dlp
        val ogVideoIsVideo = meta(doc, "og:video:type")?.startsWith("video/") == true
        for (p in listOf("og:video:secure_url", "og:video:url", "og:video")) add(meta(doc, p), pageThumb, trusted = ogVideoIsVideo)
        add(meta(doc, "twitter:player:stream"), pageThumb, trusted = true)
        // 5. Lecteurs JS
        for (re in PLAYER_PATTERNS) re.findAll(html).forEach { add(it.groupValues[1], pageThumb) }
        // 6. Adresses brutes dans le code source (y compris échappées en JSON : https:\/\/…, /)
        val unescaped = html.replace("\\u002F", "/").replace("\\u002f", "/").replace("\\u0026", "&").replace("\\/", "/")
        RAW_URL.findAll(unescaped).forEach { add(it.value) }
        // 6b. Adresses demandées par la page pendant son exécution : mp4 / webm / mov, et un seul flux HLS
        //     (le premier : la playlist maître, avant les playlists de chaque qualité)
        sniffed.filter { extOf(it) in VIDEO_EXT && extOf(it) != "m3u8" }.forEach { add(it) }
        sniffed.firstOrNull { extOf(it) == "m3u8" }?.let { add(it) }

        // 7. Lecteurs intégrés de sites pris en charge
        doc.select("iframe[src], embed[src], iframe[data-src]").forEach { el ->
            el.absUrl("src").ifBlank { el.absUrl("data-src") }.takeIf { it.startsWith("http") }?.let { delegates += it }
        }
        metaUrl(doc, "twitter:player")?.let { delegates += it }
        val fromDelegates = ArrayList<Resolved>()
        for (d in delegates.take(10)) {
            when (val t = Links.parse(d)) {
                is Links.Target.Page -> if (t.site != Site.WEB) {
                    runCatching { Extractors.forSite(t.site).resolve(t.url) }.getOrNull()?.let { fromDelegates += it }
                }
                is Links.Target.RedgifsSingle -> fromDelegates += Resolved(
                    t.id, pageTitle, listOf(Variant(null, Plan.Redgifs(t.id))), thumbnail = pageThumb,
                )
                else -> Unit
            }
        }

        if (found.none { !it.value.preview } && fromDelegates.isEmpty() && depth < 1) {
            // 7a. Page "embed" d'un lecteur intégré (iframe) : la vidéo y est souvent, pas dans la page elle-même
            val embeds = doc.select("iframe[src], iframe[data-src]").map { it.absUrl("src").ifBlank { it.absUrl("data-src") } }
                .filter { it.startsWith("http") && !AD_OR_SOCIAL.containsMatchIn(it) && it.substringBefore('#') != finalUrl }
                .distinct().take(3)
            for (e in embeds) {
                val r = runCatching { resolve(e, followRefresh = false, depth = depth + 1, allowListing = false) }.getOrNull() ?: continue
                val main = r.filter { !it.preview }
                if (main.isNotEmpty()) {
                    // Titre et miniature de la page d'origine, plus parlants que ceux de la page embed
                    return main.mapIndexed { i, m ->
                        Resolved(
                            m.id, if (main.size == 1) pageTitle ?: m.title else m.title, m.variants, m.availableAt, m.notes,
                            m.thumbnail ?: pageThumb.takeIf { main.size == 1 }, m.durationSec ?: htmlDuration(html).takeIf { main.size == 1 },
                            false, m.account, m.pageUrl,
                        )
                    }
                }
            }
        }
        if (found.isEmpty() && fromDelegates.isEmpty()) {
            // 7b. Page de liste (studio, actrice, chaîne) : les vidéos sont des liens vers d'autres pages
            if (allowListing) listing(doc, finalUrl, html)?.let { return it }
            // 8. Redirection <meta http-equiv="refresh" content="0; url=…">
            if (followRefresh) {
                doc.select("meta[http-equiv~=(?i)refresh]").firstOrNull()?.attr("content")
                    ?.let { Regex("""(?i)url\s*=\s*'?([^'"]+)""").find(it)?.groupValues?.get(1) }
                    ?.let { normalize(it, finalUrl) }
                    ?.takeIf { it != finalUrl }
                    ?.let { return resolve(it, followRefresh = false, allowListing = allowListing) }
            }
            throw RedgifsApi.ApiException(
                "Aucune vidéo trouvée sur cette page. Elle est peut-être chargée par JavaScript après l'ouverture, " +
                    "ou protégée (connexion, DRM).\n(Page lue : ${diagnose(html, doc)})"
            )
        }

        val headers = mapOf("Referer" to finalUrl)
        // Vidéos de la page d'abord, aperçus (mini-clips des vignettes) à la fin
        val list = found.values.sortedBy { it.preview }
        val pageDuration = htmlDuration(html)
        val mainCount = list.count { !it.preview }
        val items = list.mapIndexed { i, cand ->
            // Plusieurs vidéos : numéro en tête (sinon coupé par les "…" et toutes les lignes se ressemblent)
            val title = cand.title ?: when {
                cand.preview -> "Aperçu ${i - mainCount + 1}" + (pageTitle?.let { " — $it" } ?: "")
                list.size == 1 -> pageTitle
                mainCount == 1 -> pageTitle
                else -> "Vidéo ${i + 1}" + (pageTitle?.let { " — $it" } ?: "")
            } ?: fileTitle(cand.url)
            // Miniature / durée de la page seulement si une seule vidéo (sinon trompeuses)
            val single = list.size == 1 || (mainCount == 1 && !cand.preview)
            val thumb = cand.thumb ?: pageThumb.takeIf { single }
            val duration = cand.duration ?: pageDuration.takeIf { single }
            resolved(cand.url, title, thumb, headers).let {
                Resolved(it.id, it.title, it.variants, it.availableAt, it.notes, it.thumbnail, duration, cand.preview)
            }
        }
        // Rien d'autre que des aperçus de vignettes : probablement une page de liste de vidéos
        if (allowListing && items.none { !it.preview } && fromDelegates.isEmpty()) listing(doc, finalUrl, html)?.let { return it }
        // Page de vidéo sans vidéo principale (que des aperçus) : message clair avec ce qui a été lu
        if (!allowListing && items.none { !it.preview } && fromDelegates.isEmpty()) {
            throw RedgifsApi.ApiException(
                "Aucune vidéo principale sur cette page (que des aperçus de vignettes).\n(Page lue : ${diagnose(html, doc)})"
            )
        }
        return fromDelegates + items
    }

    // ------------------------------------------------------------------ pages de liste (studio, actrice, chaîne)

    private val VIDEO_PAGE = Regex(
        """(?i)/(?:videos?|watch|view|v|clips?|scenes?|movies?|porn-video|hd-porn|porn|vid|play)/[^/?#]+|/video-[\w-]+|/[a-z0-9][a-z0-9-]*-\d{4,}/?$|/\d{5,}(?:/|$)"""
    )
    private val NOT_VIDEO_PAGE = Regex(
        """(?i)/(?:studios?|models?|pornstars?|actors?|actress(?:es)?|channels?|categor(?:y|ies)|tags?|search|login|register|users?|creators?|performers?|profile|pages?|upload|contact|dmca|terms|about|privacy)(?:/|$)"""
    )
    private val ACCOUNT_PATH = Regex(
        """(?i)/(?:studios?|models?|pornstars?|actors?|actress(?:es)?|channels?|users?|creators?|performers?|profile|artists?)/([^/?#]+)"""
    )
    private val TIME = Regex("""\b(\d{1,2}:\d{2}(?::\d{2})?)\b""")

    /** "/studio/madelaine-rousset" -> "Madelaine Rousset" (compte lu dans l'adresse de la page), sinon null. */
    fun accountFromUrl(url: String): String? {
        val path = runCatching { URI(url).path }.getOrNull() ?: return null
        val slug = ACCOUNT_PATH.find(path)?.groupValues?.get(1)?.takeIf { !it.matches(Regex("""\d+""")) } ?: return null
        val words = slug.replace(Regex("""[-_+]+"""), " ").replace(Regex("""\s+\d{3,}$"""), "").trim().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        return words.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    }

    /** "12:34" / "1:02:05" -> secondes */
    internal fun clock(text: String): Int? {
        val parts = TIME.find(text)?.groupValues?.get(1)?.split(':')?.map { it.toIntOrNull() ?: return null } ?: return null
        return parts.fold(0) { acc, n -> acc * 60 + n }
    }

    private class Card(val url: String, var title: String?, var thumb: String?, var duration: Int?)

    private fun cards(doc: Document, pageUrl: String): List<Card> {
        val host = runCatching { URI(pageUrl).host?.removePrefix("www.") }.getOrNull() ?: return emptyList()
        val out = LinkedHashMap<String, Card>()
        for (a in doc.select("a[href]")) {
            val abs = a.absUrl("href").substringBefore('#')
            if (!abs.startsWith("http") || abs == pageUrl.substringBefore('#')) continue
            val uri = runCatching { URI(abs) }.getOrNull() ?: continue
            if (uri.host?.removePrefix("www.") != host) continue
            val path = uri.path ?: continue
            if (!VIDEO_PAGE.containsMatchIn(path) || NOT_VIDEO_PAGE.containsMatchIn(path)) continue
            val img = a.selectFirst("img")
            val thumb = img?.let { i ->
                listOf("data-src", "data-original", "data-lazy-src", "data-thumb", "src").firstNotNullOfOrNull { k ->
                    i.absUrl(k).takeIf { it.startsWith("http") }
                } ?: i.attr("srcset").substringBefore(' ').takeIf { it.isNotBlank() }?.let { normalize(it, pageUrl) }
            }
            val title = (a.attr("title").ifBlank { img?.attr("alt").orEmpty() }.ifBlank { a.text() })
                .replace(Regex("""\s+"""), " ").trim().takeIf { it.length >= 3 && !TIME.matches(it) }
            val dur = clock(a.text()) ?: a.parent()?.let { clock(it.text().take(200)) }
            if (thumb == null && (title == null || title.length < 8)) continue // lien de navigation, pas une vignette
            val key = abs
            val c = out[key]
            if (c == null) {
                if (out.size < MAX_ITEMS) out[key] = Card(abs, title, thumb, dur)
            } else {
                if (c.thumb == null) c.thumb = thumb
                if (c.title == null || (title != null && title.length > c.title!!.length)) c.title = title ?: c.title
                if (c.duration == null) c.duration = dur
            }
        }
        return out.values.toList()
    }

    /**
     * Page de liste : liens vers des pages de vidéos (miniature, titre, durée). Chaque vidéo est résolue
     * au moment du téléchargement ([Resolved.pageUrl]). Suit jusqu'à 3 pages suivantes (rel="next").
     */
    private fun listing(doc: Document, pageUrl: String, html: String): List<Resolved>? {
        val all = LinkedHashMap<String, Card>()
        cards(doc, pageUrl).forEach { all[it.url] = it }
        var next = doc.selectFirst("a[rel=next], link[rel=next]")?.absUrl("href")?.takeIf { it.startsWith("http") }
        var pages = 0
        while (next != null && pages < 3 && all.size < MAX_ITEMS) {
            val nextHtml = runCatching { Http.getText(next!!, mapOf("Referer" to pageUrl)) }.getOrNull() ?: break
            val nextDoc = Jsoup.parse(nextHtml, next)
            cards(nextDoc, next).forEach { if (all.size < MAX_ITEMS) all.putIfAbsent(it.url, it) }
            next = nextDoc.selectFirst("a[rel=next], link[rel=next]")?.absUrl("href")?.takeIf { it.startsWith("http") && it != next }
            pages++
        }
        if (all.size < 2) return null
        val account = accountFromUrl(pageUrl)
        return all.values.map { c ->
            Resolved(
                idOf(c.url), c.title ?: fileTitle(c.url), emptyList(), thumbnail = c.thumb, durationSec = c.duration,
                account = account, pageUrl = c.url,
            )
        }
    }

    /** Un élément trouvé -> variantes (HLS : qualités de la playlist ; sinon fichier direct). */
    private fun resolved(url: String, title: String?, thumb: String?, headers: Map<String, String>?): Resolved {
        if (extOf(url) == "m3u8") {
            val h = headers ?: emptyMap()
            val variants = runCatching { Extractors.hlsVariants(url, h) }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: listOf(Variant(null, Plan.Hls(url, null, h)))
            return Resolved(idOf(url), title, variants, thumbnail = thumb)
        }
        return direct(url, headers, title, thumb)
    }

    private fun direct(url: String, headers: Map<String, String>?, title: String?, thumb: String?): Resolved {
        val ext = extOf(url).takeIf { it in setOf("mp4", "m4v", "webm", "mov") } ?: "mp4"
        return Resolved(idOf(url), title, listOf(Variant(heightOf(url), Plan.Direct(url, headers ?: emptyMap(), ext))), thumbnail = thumb)
    }

    // ------------------------------------------------------------------ lecteur KVS

    class KvsVideo(val url: String, val thumb: String?, val title: String?, val label: String?)

    /**
     * Lecteur KVS (Kernel Video Sharing, "kt_player") : les vidéos sont dans `var flashvars = {…}`
     * (video_url, video_alt_url2…, license_code). Les adresses "function/0/…" ont un hachage mélangé
     * à partir du code de licence : même algorithme que _kvs_get_real_url de yt-dlp.
     */
    fun kvsVideos(html: String, pageUrl: String): List<KvsVideo> {
        if (!html.contains("kt_player", ignoreCase = true) && !html.contains("license_code")) return emptyList()
        val start = Regex("""var\s+flashvars\s*=\s*\{""").find(html)?.range?.last ?: return emptyList()
        // Objet entre accolades (guillemets respectés)
        var depth = 0
        var quote = 0.toChar()
        var end = -1
        var i = start
        while (i < html.length) {
            val c = html[i]
            if (quote != 0.toChar()) {
                if (c == '\\') i++ else if (c == quote) quote = 0.toChar()
            } else when (c) {
                '\'', '"' -> quote = c
                '{' -> depth++
                '}' -> if (--depth == 0) { end = i; break }
            }
            i++
        }
        if (end < 0) return emptyList()
        val body = html.substring(start, end + 1)
        val vars = LinkedHashMap<String, String>() // ordre de la page conservé (video_url avant les alternatives)
        Regex("""['"]?(\w+)['"]?\s*:\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")""").findAll(body).forEach { m ->
            vars.putIfAbsent(m.groupValues[1], (m.groups[2]?.value ?: m.groups[3]?.value ?: "").replace("\\/", "/"))
        }
        val license = vars["license_code"] ?: ""
        val thumb = vars["preview_url"]?.let { normalize(it, pageUrl) }
        val title = vars["video_title"]?.let(Http::decodeEntities)?.ifBlank { null }
        return vars.keys.filter { Regex("""^video_(?:url|alt_url\d*)$""").matches(it) }.mapNotNull { key ->
            val raw = vars[key] ?: return@mapNotNull null
            if (!raw.contains("/get_file/") && !Regex("""(?i)\.(?:mp4|m3u8|webm)""").containsMatchIn(raw)) return@mapNotNull null
            val real = runCatching { kvsRealUrl(raw, license) }.getOrNull() ?: return@mapNotNull null
            KvsVideo(real, thumb, title, vars["${key}_text"])
        }
    }

    fun kvsLicenseToken(licenseCode: String): List<Int> {
        val lc = licenseCode.replace("$", "")
        val values = lc.map { it.digitToInt() }
        val mod = lc.replace('0', '1')
        val center = mod.length / 2
        val front = java.math.BigInteger(mod.substring(0, center + 1))
        val back = java.math.BigInteger(mod.substring(center))
        val m = front.subtract(back).abs().multiply(java.math.BigInteger.valueOf(4)).toString().take(center + 1)
        return m.flatMapIndexed { index, ch -> (0 until 4).map { off -> (values[index + off] + ch.digitToInt()) % 10 } }
    }

    fun kvsRealUrl(videoUrl: String, licenseCode: String): String {
        if (!videoUrl.startsWith("function/0/")) return videoUrl
        val raw = videoUrl.removePrefix("function/0/")
        val m = Regex("""^(https?://[^/]+)(/[^?#]*)(.*)$""").find(raw) ?: return raw
        val token = kvsLicenseToken(licenseCode)
        val parts = m.groupValues[2].split('/').toMutableList()
        if (token.size < 32 || parts.size < 4 || parts[3].length < 32) return raw
        val hash = parts[3].take(32)
        val indices = IntArray(32) { it }
        var accum = 0
        for (src in 31 downTo 0) {
            accum += token[src]
            val dest = (src + accum) % 32
            val t = indices[src]; indices[src] = indices[dest]; indices[dest] = t
        }
        parts[3] = indices.joinToString("") { hash[it].toString() } + parts[3].substring(32)
        return m.groupValues[1] + parts.joinToString("/") + m.groupValues[3]
    }

    // ------------------------------------------------------------------ aperçus et diagnostic

    /** Mini-clip d'une vignette plutôt que le lecteur de la page ? */
    private fun isPreviewElement(el: org.jsoup.nodes.Element): Boolean {
        if (el.hasAttr("controls")) return false
        var e: org.jsoup.nodes.Element? = el
        var depth = 0
        while (e != null && depth < 5) {
            if (PREVIEW_WORDS.containsMatchIn(e.className() + " " + e.id())) return true
            e = e.parent()
            depth++
        }
        // Clip muet qui boucle tout seul, sans contrôles : typique d'un aperçu au survol
        return el.hasAttr("muted") && (el.hasAttr("loop") || el.hasAttr("autoplay"))
    }

    private fun diagnose(html: String, doc: Document): String {
        val raw = html.replace("\\/", "/")
        return listOf(
            "${html.length / 1024} Ko",
            "${doc.select("video").size} balise(s) video",
            "${Regex("""(?i)\.mp4""").findAll(raw).count()} mp4",
            "${Regex("""(?i)\.m3u8""").findAll(raw).count()} m3u8",
            "${doc.select("iframe").size} iframe(s)",
            if (html.contains("kt_player")) "lecteur KVS" else null,
            if (Regex("""(?i)captcha|cloudflare|just a moment|verify you are human|age.?verif""").containsMatchIn(html)) "page de protection/vérification" else null,
        ).filterNotNull().joinToString(", ")
    }

    // ------------------------------------------------------------------ utilitaires (testés sur PC)

    /** Identifiant stable : empreinte de l'adresse sans paramètres (souvent des jetons qui expirent). */
    fun idOf(url: String): String {
        val base = url.substringBefore('?').substringBefore('#')
        val md = MessageDigest.getInstance("SHA-1").digest(base.toByteArray())
        return md.take(6).joinToString("") { "%02x".format(it) }
    }

    fun extOf(url: String): String =
        url.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()

    fun heightOf(url: String): Int? =
        Regex("""(?i)(?:^|[^0-9])(2160|1440|1080|720|540|480|360|240|144)p""").find(url)?.groupValues?.get(1)?.toIntOrNull()

    private fun looksLikeVideo(u: String) = Regex("""(?i)/(?:videos?|media|stream)/|\.(?:mp4|webm|m3u8)""").containsMatchIn(u)

    private fun fileTitle(url: String) = url.substringBefore('?').substringAfterLast('/').substringBeforeLast('.').ifBlank { null }

    /** Adresse absolue nettoyée (échappements HTML/JSON), ou null si ce n'est pas une adresse http(s). */
    fun normalize(raw: String?, base: String): String? {
        if (raw.isNullOrBlank()) return null
        val s = Http.decodeEntities(raw.trim()).replace("\\/", "/")
        if (s.startsWith("data:") || s.startsWith("blob:") || s.startsWith("javascript:")) return null
        val abs = runCatching { URI(base).resolve(s.replace(" ", "%20")).toString() }.getOrNull() ?: return null
        return abs.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    /** Contenu brut d'une balise meta (texte). */
    private fun meta(doc: Document, name: String): String? =
        doc.select("meta[property=$name], meta[name=$name]").firstOrNull()?.attr("content")?.trim()?.takeIf { it.isNotBlank() }

    /** Contenu d'une balise meta qui est une adresse (rendue absolue). */
    private fun metaUrl(doc: Document, name: String): String? = normalize(meta(doc, name), doc.location())

    /** Objets VideoObject d'un bloc JSON-LD (objet, tableau ou @graph). */
    fun videoObjects(json: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun visit(v: Any?) {
            when (v) {
                is JSONArray -> for (i in 0 until v.length()) visit(v.opt(i))
                is JSONObject -> {
                    val type = v.opt("@type")
                    val isVideo = type == "VideoObject" || (type is JSONArray && (0 until type.length()).any { type.opt(it) == "VideoObject" })
                    if (isVideo) out += v
                    visit(v.opt("@graph"))
                    visit(v.opt("video"))
                }
            }
        }
        val t = json.trim()
        visit(if (t.startsWith("[")) JSONArray(t) else JSONObject(t))
        return out
    }

    private fun thumbOf(v: Any?): String? = when (v) {
        is String -> v.takeIf { it.startsWith("http") }
        is JSONArray -> (0 until v.length()).firstNotNullOfOrNull { thumbOf(v.opt(it)) }
        is JSONObject -> v.optString("url").takeIf { it.startsWith("http") }
        else -> null
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
