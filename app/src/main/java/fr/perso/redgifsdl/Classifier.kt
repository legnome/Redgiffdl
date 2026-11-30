package fr.perso.redgifsdl

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/**
 * Vidéos à classer = celles qui sont à la racine d'un site (hors collections RedGIFs, Fav et dossiers de compte).
 * Pour chacune, l'appli PROPOSE un nom ; c'est toi qui le valides ou le corriges (ClassifyActivity).
 */
object Classifier {

    class Entry(val file: File, val site: Site, var name: String?, var source: String?) {
        /** nom modifié par l'utilisateur : plus jamais remplacé par une suggestion */
        var edited = false
    }

    const val SRC_SITE = "compte du site"
    const val SRC_TITLE = "début du titre"
    const val SRC_ONLINE = "retrouvé sur Internet"

    /** Vidéos à la racine des sites, hors copies censurées (elles suivent leur original). */
    fun unclassified(context: Context): List<File> =
        Site.entries.filter { it != Site.FAV }.flatMap { site ->
            Library.media(Library.siteDir(context, site)).filter { !it.name.contains(" - censuré") }
        }

    fun pendingCount(context: Context): Int = unclassified(context).size

    /** Propositions immédiates (sans Internet) : compte mémorisé au téléchargement, sinon début du titre. */
    fun entries(context: Context): List<Entry> = unclassified(context).mapNotNull { f ->
        val (site, _) = Library.locate(context, f) ?: return@mapNotNull null
        val info = LibraryMeta.get(context, Library.keyOf(f.name))
        val fromSite = info?.account
        if (fromSite != null) {
            Entry(f, site, fromSite, SRC_SITE)
        } else {
            val guess = Names.guessFromTitle(Names.titleOf(f.name))
            Entry(f, site, guess, if (guess != null) SRC_TITLE else null)
        }
    }

    /**
     * Retrouve le compte d'une ancienne vidéo avec son identifiant (Internet) : RedGIFs, YouTube, X, Reddit.
     * @return null si le site ne permet pas de le retrouver ou si la recherche échoue.
     */
    fun lookupOnline(site: Site, fileName: String): String? = runCatching {
        val bracket = Names.bracketId(fileName) // casse conservée (YouTube)
        when (site) {
            Site.REDGIFS -> RedgifsApi.Session().gif(Library.keyOf(fileName)).userName
            Site.YOUTUBE -> bracket?.let { id ->
                val u = URLEncoder.encode("https://www.youtube.com/watch?v=$id", "UTF-8")
                JSONObject(Http.getText("https://www.youtube.com/oembed?url=$u&format=json")).optString("author_name").ifBlank { null }
            }
            Site.TWITTER -> bracket?.substringBefore('-')?.let { id ->
                JSONObject(Http.getText("https://api.fxtwitter.com/status/$id")).optJSONObject("tweet")
                    ?.optJSONObject("author")?.optString("screen_name")?.takeIf { it.isNotBlank() }?.let { "@$it" }
            }
            Site.REDDIT -> bracket?.substringBefore('-')?.let { id ->
                JSONArray(Http.getText("https://www.reddit.com/comments/$id.json?raw_json=1", mapOf("Cookie" to "over18=1")))
                    .getJSONObject(0).getJSONObject("data").getJSONArray("children").getJSONObject(0).getJSONObject("data")
                    .optString("author").takeIf { it.isNotBlank() && it != "[deleted]" }
            }
            else -> null
        }
    }.getOrNull()

    /** Valide les noms : classe chaque vidéo nommée, puis regroupe dans Fav. */
    class Result(val classified: Int, val fav: Library.FavResult)

    fun apply(context: Context, entries: List<Entry>): Result {
        var n = 0
        for (e in entries) {
            val name = e.name?.trim().orEmpty()
            if (name.isEmpty() || !e.file.exists()) continue
            if (runCatching { Library.classify(context, e.file, name) }.getOrNull() != null) n++
        }
        return Result(n, Library.regroupFav(context))
    }
}
