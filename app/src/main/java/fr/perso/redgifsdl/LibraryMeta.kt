package fr.perso.redgifsdl

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Mémoire des comptes : pour chaque vidéo (clé = Library.keyOf du nom de fichier), le compte / l'actrice /
 * le youtubeur, le site d'origine, et si tu as validé ce nom (confirmed). Fichier privé library_meta.json.
 */
object LibraryMeta {

    data class Info(val site: Site, val account: String?, val confirmed: Boolean)

    private val lock = Any()
    private var cache: MutableMap<String, Info>? = null

    private fun file(c: Context) = File(c.filesDir, "library_meta.json")

    private fun load(c: Context): MutableMap<String, Info> {
        cache?.let { return it }
        val map = LinkedHashMap<String, Info>()
        val f = file(c)
        if (f.exists()) {
            runCatching {
                val o = JSONObject(f.readText())
                for (k in o.keys()) {
                    val v = o.getJSONObject(k)
                    val site = Site.fromLabel(v.optString("site")) ?: continue
                    map[k] = Info(site, v.optString("account").ifBlank { null }, v.optBoolean("confirmed", false))
                }
            }
        }
        cache = map
        return map
    }

    private fun store(c: Context, map: Map<String, Info>) {
        val o = JSONObject()
        map.forEach { (k, v) ->
            o.put(k, JSONObject().put("site", v.site.label).put("account", v.account ?: "").put("confirmed", v.confirmed))
        }
        val tmp = File(c.filesDir, "library_meta.json.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(file(c))
    }

    fun get(c: Context, key: String): Info? = synchronized(lock) { load(c)[key] }

    /** Enregistre le compte d'une vidéo. Un nom déjà validé n'est jamais remplacé par une suggestion. */
    fun put(c: Context, key: String, site: Site, account: String?, confirmed: Boolean) = synchronized(lock) {
        val map = load(c)
        val old = map[key]
        if (old != null && old.confirmed && !confirmed) return@synchronized
        map[key] = Info(site, account?.trim()?.ifBlank { null } ?: old?.account, confirmed)
        store(c, map)
    }

    fun all(c: Context): Map<String, Info> = synchronized(lock) { HashMap(load(c)) }

    fun remove(c: Context, key: String) = synchronized(lock) {
        if (load(c).remove(key) != null) store(c, load(c))
    }
}
