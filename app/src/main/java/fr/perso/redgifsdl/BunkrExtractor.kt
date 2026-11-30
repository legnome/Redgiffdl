package fr.perso.redgifsdl

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Bunkr (bunkr.si, .cr, .ci, .fi…) : calqué sur l'extracteur de gallery-dl (gallery_dl/extractor/bunkr.py).
 * La vidéo de la page n'est pas le vrai fichier (d'où le seul bouton « DL ») : on lit le `data-file-id` de la page,
 * on interroge l'API de téléchargement, on déchiffre l'adresse reçue (XOR avec "SECRET_KEY_<heure>"), et on la
 * télécharge avec le bon Referer (sans lui : HTTP 403). Les albums (/a/…) donnent la liste de leurs fichiers.
 */
object BunkrExtractor : Extractor {

    private const val ROOT_API = "https://apidl.bunkr.ru"
    private const val ROOT_DL = "https://get.bunkrr.su"
    private const val ENDPOINT = "$ROOT_API/api/_001_v2"

    /** Domaines actuels, essayés l'un après l'autre si le premier refuse (protection Cloudflare). */
    private val DOMAINS = listOf(
        "bunkr.si", "bunkr.cr", "bunkr.ci", "bunkr.fi", "bunkr.ph", "bunkr.pk", "bunkr.ps",
        "bunkr.sk", "bunkr.ws", "bunkr.ac", "bunkr.black", "bunkr.red", "bunkr.media", "bunkr.site",
    )
    private val LEGACY = setOf(
        "bunkr.ax", "bunkr.cat", "bunkr.ru", "bunkrr.ru", "bunkr.su", "bunkrr.su", "bunkr.la", "bunkr.is", "bunkr.to",
    )

    private fun err(msg: String): Nothing = throw RedgifsApi.ApiException(msg)

    override fun resolve(url: String): List<Resolved> {
        val uri = URI(url)
        val host = (uri.host ?: err("Lien Bunkr invalide")).lowercase().removePrefix("www.").removePrefix("app.")
        val path = (uri.path ?: "").trimEnd('/')
        val root = if (host in LEGACY) "https://${DOMAINS.first()}" else "https://$host"
        val m = Regex("""^/([a-z])/([^/?#]+)""").find(path) ?: err("Lien Bunkr non reconnu (il faut /f/…, /v/…, /i/… ou /a/…)")
        return when (m.groupValues[1]) {
            "a" -> album(root, m.groupValues[2])
            else -> listOf(file(root, path, m.groupValues[2]))
        }
    }

    /** Charge une page ; si le domaine est refusé (403 / panne), essaie d'autres domaines de Bunkr. */
    private fun page(root: String, path: String): Pair<String, String> {
        val roots = listOf(root) + DOMAINS.map { "https://$it" }.filter { it != root }.shuffled().take(3)
        var last: Exception? = null
        for (r in roots) {
            try {
                return Http.getText(r + path) to r
            } catch (e: RedgifsApi.HttpError) {
                last = e
                if (e.code != 403 && e.code < 500 && e.code != 429) throw e
            } catch (e: java.io.IOException) {
                last = e
            }
        }
        err(
            "Bunkr refuse l'accès (${(last as? RedgifsApi.HttpError)?.code?.let { "HTTP $it" } ?: last?.javaClass?.simpleName}) : " +
                "protection du site. Réessaie plus tard, ou avec un VPN."
        )
    }

    // ------------------------------------------------------------------ fichier

    private fun file(root: String, path: String, slug: String): Resolved {
        val (html, usedRoot) = page(root, path)
        val dataId = Regex("""data-file-id="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: err("Bunkr : fichier introuvable sur la page (supprimé, ou page modifiée)")
        val name = Regex("""<h1[^>]*>([^<]*)<""").find(html)?.groupValues?.get(1)
            ?.let { Http.decodeEntities(it).trim() }?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.ifBlank { null }
        val fileUrl = apiUrl(dataId)
        val ext = (name?.substringAfterLast('.', "") ?: "").lowercase().takeIf { it.length in 2..4 }
            ?: GenericExtractor.extOf(fileUrl).takeIf { it.length in 2..4 } ?: "mp4"
        val headers = mapOf("Referer" to "$ROOT_DL/file/$dataId")
        return Resolved(
            slug, name?.substringBeforeLast('.') ?: slug,
            listOf(Variant(GenericExtractor.heightOf(fileUrl), Plan.Direct(fileUrl, headers, ext))),
            thumbnail = ogImage(html),
        )
    }

    /** API de téléchargement : adresse du fichier (à utiliser tout de suite, elle est liée à l'heure). */
    private fun apiUrl(dataId: String): String {
        val (code, body) = Http.postJson(
            ENDPOINT, JSONObject().put("id", dataId).toString(),
            mapOf("Referer" to "$ROOT_DL/file/$dataId", "Origin" to ROOT_DL),
        )
        if (code !in 200..299) throw RedgifsApi.HttpError(code, "Bunkr : l'API a refusé la demande (HTTP $code)")
        val j = JSONObject(body)
        val url = if (j.optBoolean("encrypted")) decrypt(j.getString("url"), j.getLong("timestamp")) else j.optString("url")
        if (!url.startsWith("http")) err("Bunkr : l'API n'a pas donné d'adresse de fichier")
        return url
    }

    /** gallery-dl util.decrypt_xor : base64, puis XOR avec "SECRET_KEY_" + (horodatage // 3600) répété. */
    fun decrypt(encrypted: String, timestamp: Long): String {
        val key = ("SECRET_KEY_" + (timestamp / 3600)).toByteArray()
        val raw = java.util.Base64.getMimeDecoder().decode(encrypted)
        return String(ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.size].toInt()).toByte() }, Charsets.UTF_8)
    }

    // ------------------------------------------------------------------ album

    class AlbumFile(val dataId: String, val name: String, val slug: String)

    /** Fichiers de `window.albumFiles = [ … ]` (format de gallery-dl : blocs séparés par "\n},\n"). */
    fun parseAlbum(html: String): List<AlbumFile> {
        val start = html.indexOf("window.albumFiles = [")
        if (start < 0) return emptyList()
        val body = html.substring(start + "window.albumFiles = [".length).substringBefore("</script>")
        return body.split("\n},\n").mapNotNull { item ->
            val id = Regex("""(?:^|[\s{,])id:\s*(\d+)\s*,""").find(item)?.groupValues?.get(1) ?: return@mapNotNull null
            fun str(key: String): String? =
                Regex("""(?:^|[\s{,])$key:\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')""").find(item)?.groupValues?.get(1)?.let { lit ->
                    runCatching { JSONObject("{\"v\":" + (if (lit.startsWith("'")) "\"" + lit.substring(1, lit.length - 1).replace("\\'", "'").replace("\"", "\\\"") + "\"" else lit) + "}").getString("v") }.getOrNull()
                }
            val slug = str("slug") ?: return@mapNotNull null
            AlbumFile(id, str("original") ?: slug, slug)
        }
    }

    private fun album(root: String, id: String): List<Resolved> {
        val (html, usedRoot) = page(root, "/a/$id?advanced=1")
        val albumName = Regex("""property="og:title" content="([^"]*)"""").find(html)?.groupValues?.get(1)
            ?.let { Http.decodeEntities(Http.decodeEntities(it)) }?.trim()?.ifBlank { null }
        val files = parseAlbum(html)
        if (files.isEmpty()) err("Bunkr : album vide ou page modifiée")
        // Chaque fichier est résolu au moment du téléchargement (son adresse API est liée à l'heure)
        val account = albumName?.takeIf { it.length in 2..60 }
        return files.map { f ->
            Resolved(
                f.slug, f.name.substringBeforeLast('.'), emptyList(), account = account, pageUrl = "$usedRoot/f/${f.slug}",
            )
        }
    }
}
