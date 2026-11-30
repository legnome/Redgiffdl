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

    class Entry(val file: File, val site: Site, var name: String?, var source: String?, val collection: String? = null) {
        /** nom modifié par l'utilisateur : plus jamais remplacé par une suggestion */
        var edited = false
    }

    const val SRC_SITE = "compte du site"
    const val SRC_TITLE = "début du titre"
    const val SRC_KNOWN = "nom déjà connu"
    const val SRC_FREQUENT = "nom fréquent"
    const val SRC_ONLINE = "retrouvé sur Internet"

    /**
     * Vidéos à classer : celles de la racine des sites ET celles des collections RedGIFs (une fois classée,
     * la vidéo quitte sa collection ; la mise à jour de la collection ne la retélécharge pas).
     * Copies censurées exclues : elles suivent leur original.
     */
    fun unclassified(context: Context): List<File> =
        Site.entries.filter { it != Site.FAV }.flatMap { site ->
            val dir = Library.siteDir(context, site)
            val collections = dir.listFiles()
                ?.filter { it.isDirectory && CollectionStore.forFolder(context, it.name) != null }
                ?.sortedBy { it.name.lowercase() } ?: emptyList()
            (Library.media(dir) + collections.flatMap { Library.media(it) }).filter { !it.name.contains(" - censuré") }
        }

    /** Noms déjà connus : dossiers Fav, dossiers de compte, comptes déjà validés. */
    fun knownNames(context: Context): Map<String, String> { // clé de comparaison -> nom à afficher
        val out = LinkedHashMap<String, String>()
        fun add(n: String?) {
            val name = n?.trim().orEmpty()
            val k = Names.key(name)
            if (k.length >= MIN_KEY) out.putIfAbsent(k, name)
        }
        File(Library.root(context), Site.FAV.label).listFiles()?.filter { it.isDirectory }?.forEach { add(it.name) }
        LibraryMeta.all(context).values.filter { it.confirmed }.forEach { add(it.account) }
        return out
    }

    /** Longueur minimale d'une clé de nom pour être cherchée dans un titre (évite les faux positifs). */
    const val MIN_KEY = 6

    /** Nom connu contenu dans le titre (n'importe où, accents/casse/ponctuation ignorés) ; le plus long l'emporte. */
    fun knownIn(text: String, known: Map<String, String>): String? {
        val t = Names.key(text)
        return known.entries.filter { it.key.length >= MIN_KEY && t.contains(it.key) }.maxByOrNull { it.key.length }?.value
    }

    fun pendingCount(context: Context): Int = unclassified(context).size

    /** Propositions immédiates (sans Internet) : compte mémorisé au téléchargement, sinon début du titre. */
    fun entries(context: Context): List<Entry> {
        val known = knownNames(context)
        return unclassified(context).mapNotNull { f ->
            val (site, folder) = Library.locate(context, f) ?: return@mapNotNull null
            val coll = folder.takeIf { it.isNotEmpty() }
            val info = LibraryMeta.get(context, Library.keyOf(f.name))
            val fromSite = info?.account
            val title = Names.titleOf(f.name)
            val knownName = knownIn(title, known)
            when {
                fromSite != null -> Entry(f, site, fromSite, SRC_SITE, coll)
                knownName != null -> Entry(f, site, knownName, SRC_KNOWN, coll)
                else -> {
                    val guess = Names.guessFromTitle(title)
                    Entry(f, site, guess, if (guess != null) SRC_TITLE else null, coll)
                }
            }
        }
    }

    // ------------------------------------------------------------------ recherche des noms qui reviennent

    /** Un nom qui revient dans les titres, avec les vidéos concernées. */
    class Candidate(val name: String, val entries: List<Entry>)

    private val STOP = (
        // mots courants du genre, trop génériques pour être un nom
        "video videos vid porn porno pornhub xxx sex sexe hd full new onlyfans only fans fan fansly cum cumming cumshot " +
        "cuck cuckold cuckolding joi cei jerk off encouragement boy girl guy woman man watch featuring english subtitles " +
        "subtitle french francais amateur amateurs hot sexy teen big tits ass anal blowjob pov milf babe babes naked nude " +
        "nudes best free leak leaked leaks exclusive official clip clips scene scenes part edging edge drink challenge " +
        "minutes minute min hours vlog compilation compil tease teasing solo masturbation masturbating orgasm fuck fucking " +
        "gets getting give gives giving makes made make take takes taking like love loves lets let want wants need " +
        "from with without this that these those what when where which while will your yours mine ours their them they " +
        "you she her him his its our and the for but not are was were has have had been being into over under about " +
        "after before again then than also just more most some any all one two three four five six " +
        "les des une aux avec sans pour dans sur sous par chez entre vers cette cet ces mon ton son ses mes tes nos vos leurs " +
        "est sont etait fait faire tres plus moins aussi mais donc car comme quand dont alors encore deja jamais toujours"
        ).split(' ').toHashSet()

    private class Tok(val orig: String, val norm: String)

    private fun tokens(title: String): List<Tok> =
        // Mots séparés aussi aux apostrophes : « Rousset's » donne « Rousset » (le « s » seul est ignoré)
        Regex("""[\p{L}\p{N}]+""").findAll(title).map { m -> Tok(m.value, Names.key(m.value)) }
            .filter { it.norm.isNotEmpty() }.toList()

    private fun validGram(g: List<Tok>): Boolean {
        if (g.any { it.norm in STOP || it.norm.length < 3 || it.norm.all { c -> c.isDigit() } }) return false
        if (g.size == 1) return g[0].norm.length >= 5 && g[0].orig.first().isUpperCase() && g[0].orig.drop(1).any { it.isLowerCase() }
        return true
    }

    /**
     * Cherche, dans les titres de TOUTES les vidéos à classer, les suites de 1 à 3 mots qui reviennent
     * (« Madelaine Rousset », « SweetieFox »…) : mots courants du genre exclus, noms déjà connus exclus.
     * Plus une suite revient dans de vidéos différentes, plus elle est haut dans la liste.
     */
    fun candidates(entries: List<Entry>, known: Map<String, String>): List<Candidate> {
        val docs = entries.map { tokens(Names.titleOf(it.file.name)) }
        val files = HashMap<String, MutableSet<Int>>()
        val forms = HashMap<String, HashMap<String, Int>>()
        for ((i, toks) in docs.withIndex()) {
            for (n in 1..3) {
                if (toks.size < n) continue
                for (st in 0..toks.size - n) {
                    val g = toks.subList(st, st + n)
                    if (!validGram(g)) continue
                    val k = g.joinToString(" ") { it.norm }
                    if (Names.key(k) in known) continue
                    files.getOrPut(k) { HashSet() } += i
                    forms.getOrPut(k) { HashMap() }.merge(g.joinToString(" ") { it.orig }, 1, Int::plus)
                }
            }
        }
        val ranked = files.entries
            .filter { it.value.size >= (if (it.key.contains(' ')) 2 else 3) }
            .sortedWith(compareByDescending<Map.Entry<String, MutableSet<Int>>> { it.value.size }.thenByDescending { it.key.split(' ').size })
        val accepted = ArrayList<Pair<String, Int>>() // clé, nombre de vidéos
        for ((k, set) in ranked.map { it.key to it.value }) {
            val words = k.split(' ')
            val redundant = accepted.any { (a, df) ->
                val aw = a.split(' ')
                val contained = aw.size > words.size && (" $a ").contains(" $k ")      // k est dans a
                val contains = words.size > aw.size && (" $k ").contains(" $a ")       // a est dans k
                (contained && set.size <= df * 1.5) || contains
            }
            if (!redundant) accepted += k to set.size
            if (accepted.size >= 25) break
        }
        return accepted.map { (k, _) ->
            val form = forms[k]!!.maxByOrNull { it.value }!!.key
                .split(' ').joinToString(" ") { w -> if (w.none { it.isUpperCase() }) w.replaceFirstChar { c -> c.uppercase() } else w }
            Candidate(form, files[k]!!.map { entries[it] })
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
