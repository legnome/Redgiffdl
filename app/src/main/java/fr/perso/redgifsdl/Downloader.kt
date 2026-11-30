package fr.perso.redgifsdl

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.UUID

/** Enchaîne extraction + téléchargement + enregistrement dans la bibliothèque privée. Thread d'arrière-plan. */
class Downloader(
    private val context: Context,
    private val listener: Listener,
    private val quality: Quality = Quality.MAX,
) {

    interface Listener {
        fun onStatus(text: String)
        /** fraction entre 0 et 1, ou null pour une progression indéterminée */
        fun onProgress(fraction: Float?)
        /** début du fichier n° index (0..total-1) */
        fun onItem(index: Int, total: Int) {}
    }

    /** [short] : résumé d'une ligne, utilisé quand plusieurs liens sont traités d'affilée. */
    class Outcome(val message: String, val success: Boolean, val short: String = message)

    // RedGIFs n'a que 2 qualités : HD (souvent 1080p) et SD (≈ 480p)
    private val api = RedgifsApi.Session(preferHd = quality.maxHeight > 480)

    /** @param only identifiants (minuscules) à télécharger, choisis dans l'aperçu ; null = tout. */
    fun run(target: Links.Target, only: Set<String>? = null): Outcome = when (target) {
        is Links.Target.RedgifsSingle -> downloadRedgifsSingle(target.id)
        is Links.Target.RedgifsCollection -> downloadCollection(target.user, target.id, only)
        is Links.Target.Page -> downloadPage(target.site, target.url, only)
    }

    // ------------------------------------------------------------ Aperçu (avant téléchargement)

    class PreviewItem(
        val id: String,
        val title: String,
        /** adresse de la miniature, ou "frame:<url>" pour une image extraite de la vidéo (voir PreviewActivity) */
        var thumbnail: String?,
        /** qualité qui sera téléchargée, ex. "1080p" (null = inconnue) */
        val quality: String?,
        /** déjà dans la bibliothèque (ou exclu d'une collection) : sera ignoré */
        val skipped: String?,
        /** durée en secondes (null = inconnue) */
        var durationSec: Int? = null,
        /**
         * Fichier à "sonder" si la miniature ou la durée manquent : on lit alors une image et la durée
         * dans la vidéo elle-même (MP4 : MediaMetadataRetriever ; HLS : durée de la playlist).
         */
        val probeUrl: String? = null,
        val probeHeaders: Map<String, String> = emptyMap(),
        val probeIsHls: Boolean = false,
        /** probablement un mini-clip d'aperçu, pas la vidéo de la page : décoché par défaut */
        val likelyPreview: Boolean = false,
    )

    class Preview(val label: String, val items: List<PreviewItem>)

    /** Ce que le lien va télécharger, sans rien télécharger (réseau seulement). */
    fun preview(target: Links.Target): Preview = when (target) {
        is Links.Target.RedgifsSingle -> {
            val m = api.gif(target.id)
            val already = target.id in Library.existingKeys(context, Site.REDGIFS, "")
            Preview(
                "RedGIFs",
                listOf(
                    PreviewItem(m.id.lowercase(), m.fileName, m.thumbnail, quality(m), if (already) "déjà téléchargée" else null, m.durationSec),
                ),
            )
        }
        is Links.Target.RedgifsCollection -> {
            val info = api.collectionInfo(target.user, target.id)
            val saved = CollectionStore.get(context, target.user, target.id)
            val folder = saved?.folder ?: Library.folderFor(info.name)
            val existing = (Library.existingKeys(context, Site.REDGIFS, folder) + LibraryMeta.originKeys(context, folder))
            val excluded = saved?.excluded ?: emptySet()
            val items = api.collectionItems(target.user, target.id).map { m ->
                val key = m.id.lowercase()
                PreviewItem(
                    key, m.fileName, m.thumbnail, quality(m),
                    when (key) {
                        in existing -> "déjà téléchargée"
                        in excluded -> "exclue (supprimée par toi)"
                        else -> null
                    },
                    m.durationSec,
                )
            }
            Preview("Collection « ${info.name} »", items)
        }
        is Links.Target.Page -> {
            val items = RedgifsApi.retrying { Extractors.forSite(target.site).resolve(target.url) }
            val existing = Library.existingKeys(context, target.site, "")
            Preview(
                Links.describe(target),
                items.map { r ->
                    val v = runCatching { Extractors.pick(r.variants, quality) }.getOrNull()
                    val plan = v?.plan
                    PreviewItem(
                        r.id.lowercase(), r.title ?: r.id, r.thumbnail, v?.height?.let { "${it}p" },
                        if (r.id.lowercase() in existing) "déjà téléchargée" else null,
                        r.durationSec,
                        probeUrl = when (plan) {
                            is Plan.Direct -> plan.url.takeIf { plan.ext in setOf("mp4", "m4v", "webm", "mov") }
                            is Plan.Split -> plan.videoUrl
                            is Plan.Hls -> plan.url
                            else -> null
                        },
                        probeHeaders = when (plan) {
                            is Plan.Direct -> plan.headers
                            is Plan.Split -> plan.headers
                            is Plan.Hls -> plan.headers
                            else -> emptyMap()
                        },
                        probeIsHls = plan is Plan.Hls,
                        likelyPreview = r.preview,
                    )
                },
            )
        }
    }

    // ------------------------------------------------------------ RedGIFs

    private fun downloadRedgifsSingle(id: String): Outcome {
        listener.onStatus("Connexion à RedGIFs…")
        listener.onProgress(null)
        val folder = Library.folderFor(null)
        if (id in (Library.existingKeys(context, Site.REDGIFS, folder) + LibraryMeta.originKeys(context, folder))) {
            return Outcome("Déjà dans la bibliothèque (RedGIFs) : rien à faire.", true, "RedGIFs $id : déjà là")
        }
        val media = api.gif(id)
        listener.onItem(0, 1)
        val file = downloadRedgifs(media, folder) { written, total ->
            listener.onStatus("Téléchargement de ${media.fileName} (${quality(media)})… ${sizes(written, total)}")
            listener.onProgress(fraction(written, total))
        }
        val note = if (media.isHd) " (HD)" else " (SD)"
        return Outcome(
            "Vidéo ajoutée à la bibliothèque$note :\nRedGIFs › ${Library.label(folder)} › ${file.name}",
            true, "RedGIFs : ${file.name}",
        )
    }

    private fun downloadCollection(user: String, collectionId: String, only: Set<String>?): Outcome {
        listener.onStatus("Lecture de la collection…")
        listener.onProgress(null)
        val info = api.collectionInfo(user, collectionId)

        // Collection déjà connue : on garde son dossier d'origine (même si elle a été renommée).
        val saved = CollectionStore.get(context, user, collectionId)
        val folder = saved?.folder ?: run {
            val base = Library.folderFor(info.name)
            // Deux collections différentes portant le même nom : dossiers distincts
            val other = CollectionStore.forFolder(context, base)
            if (other != null) "$base ($collectionId)" else base
        }
        CollectionStore.remember(context, user, collectionId, info.name, folder)

        val items = api.collectionItems(user, collectionId)
        if (items.isEmpty()) {
            return Outcome("La collection « ${info.name} » est vide.", true, "« ${info.name} » : vide")
        }

        // Vérification AVANT téléchargement : ce qui est déjà dans le dossier est ignoré,
        // ainsi que les vidéos que tu as supprimées.
        val existing = (Library.existingKeys(context, Site.REDGIFS, folder) + LibraryMeta.originKeys(context, folder))
        val excluded = saved?.excluded ?: emptySet()
        val already = items.filter { it.id.lowercase() in existing }
        val skipped = items.filter { it.id.lowercase() !in existing && it.id.lowercase() in excluded }
        val todo = items.filter {
            it.id.lowercase() !in existing && it.id.lowercase() !in excluded && (only == null || it.id.lowercase() in only)
        }

        val header = "Collection « ${info.name} » : ${items.size} vidéo(s), " +
            "${already.size} déjà téléchargée(s)" +
            (if (skipped.isNotEmpty()) ", ${skipped.size} exclue(s)" else "") +
            ", ${todo.size} à télécharger"
        if (todo.isEmpty()) {
            return Outcome("$header.\nTout est déjà dans la bibliothèque.", true, "« ${info.name} » : à jour")
        }

        val failed = ArrayList<String>()
        var sdCount = 0
        todo.forEachIndexed { index, media ->
            val label = "$header\n\n${index + 1}/${todo.size} : ${media.fileName} (${quality(media)})"
            listener.onStatus(label)
            listener.onItem(index, todo.size)
            try {
                downloadRedgifs(media, folder) { written, total ->
                    listener.onStatus("$label\n${sizes(written, total)}")
                    listener.onProgress((index + (fraction(written, total) ?: 0f)) / todo.size)
                }
                if (!media.isHd) sdCount++
            } catch (e: Exception) {
                failed += "${media.id} : ${describe(e)}"
            }
            listener.onProgress((index + 1f) / todo.size)
        }

        val ok = todo.size - failed.size
        val sb = StringBuilder()
        sb.append("Collection « ").append(info.name).append(" » terminée\n")
        sb.append("• ").append(ok).append(" téléchargée(s)")
        if (sdCount > 0) sb.append(" (dont ").append(sdCount).append(" en SD)")
        sb.append("\n• ").append(already.size).append(" déjà présente(s), ignorée(s)")
        if (skipped.isNotEmpty()) {
            sb.append("\n• ").append(skipped.size).append(" exclue(s) (supprimées par toi)")
        }
        appendFailures(sb, failed)
        sb.append("\n\nBibliothèque › RedGIFs › ").append(Library.label(folder))
        val short = "« ${info.name} » : $ok nouvelle(s)" + (if (failed.isNotEmpty()) ", ${failed.size} en échec" else "")
        return Outcome(sb.toString(), failed.isEmpty(), short)
    }

    private fun downloadRedgifs(
        media: RedgifsApi.Media,
        folder: String,
        onProgress: (Long, Long) -> Unit,
    ): File = RedgifsApi.retrying {
        // En cas d'échec, Library.save supprime le fichier partiel : chaque tentative repart de zéro.
        val conn = api.openStream(media)
        try {
            conn.inputStream.use { input ->
                Library.save(context, Site.REDGIFS, folder, media.fileName, input, conn.contentLengthLong, onProgress)
            }
        } finally {
            conn.disconnect()
        }
    }.also { rememberAccount(it, Site.REDGIFS, media.userName) }

    /** Retient le compte proposé par le site pour cette vidéo (à valider dans « À classer »). */
    private fun rememberAccount(file: File, site: Site, account: String?) {
        if (account.isNullOrBlank()) return
        LibraryMeta.put(context, Library.keyOf(file.name), site, account, confirmed = false)
    }

    // ------------------------------------------------------------ Autres sites

    private fun downloadPage(site: Site, url: String, only: Set<String>?): Outcome {
        listener.onStatus("Analyse de la page ${site.label}…")
        listener.onProgress(null)
        val items = RedgifsApi.retrying { Extractors.forSite(site).resolve(url) }

        val existing = Library.existingKeys(context, site, "")
        val already = items.filter { it.id.lowercase() in existing }
        val todo = items.filter { it.id.lowercase() !in existing && (only == null || it.id.lowercase() in only) }
        if (todo.isEmpty()) {
            return Outcome("Déjà dans la bibliothèque (${site.label}) : rien à faire.", true, "${site.label} : déjà là")
        }

        val saved = ArrayList<Pair<File, Int?>>()
        val failed = ArrayList<String>()
        var alreadyLate = 0
        todo.forEachIndexed { index, listed ->
            val name = listed.title?.take(50) ?: listed.id
            val label = (if (todo.size > 1) "${site.label} : ${index + 1}/${todo.size}\n" else "${site.label}\n") + name
            listener.onStatus(label)
            listener.onItem(index, todo.size)
            try {
                // Élément d'une page de liste : on ouvre sa page pour trouver la vraie vidéo
                val item = resolveListed(listed, label)
                if (item.id.lowercase() in Library.existingKeys(context, site, "")) {
                    alreadyLate++
                    return@forEachIndexed
                }
                saved += fetch(site, item) { f, detail ->
                    listener.onStatus("$label\n$detail")
                    listener.onProgress(f?.let { (index + it) / todo.size })
                }.also { rememberAccount(it.first, site, item.account ?: listed.account) }
            } catch (e: Exception) {
                if (todo.size == 1) throw e
                failed += "$name : ${describe(e)}"
            }
        }

        if (todo.size == 1) {
            val (file, height) = saved.single()
            val q = height?.let { " (${it}p)" } ?: ""
            return Outcome(
                "Vidéo ajoutée à la bibliothèque$q :\n${site.label} › ${file.name}",
                true, "${site.label} : ${file.name}",
            )
        }
        val sb = StringBuilder("${site.label} : ${saved.size} fichier(s) téléchargé(s)")
        if (already.size + alreadyLate > 0) sb.append("\n• ").append(already.size + alreadyLate).append(" déjà présent(s), ignoré(s)")
        appendFailures(sb, failed)
        return Outcome(sb.toString(), failed.isEmpty(), "${site.label} : ${saved.size} fichier(s)")
    }

    /** Élément d'une page de liste (sans fichier connu) : ouvre sa page et renvoie la vidéo trouvée. */
    private fun resolveListed(item: Resolved, label: String): Resolved {
        val page = item.pageUrl ?: return item
        if (item.variants.isNotEmpty()) return item
        listener.onStatus("$label\nOuverture de la page de la vidéo…")
        val target = Links.parse(page) as? Links.Target.Page
            ?: throw RedgifsApi.ApiException("Lien de vidéo non reconnu : $page")
        val found = RedgifsApi.retrying {
            // Page web quelconque : la vidéo de CETTE page (jamais une nouvelle liste de liens)
            if (target.site == Site.WEB) GenericExtractor.resolveVideo(target.url) else Extractors.forSite(target.site).resolve(target.url)
        }
        val main = found.firstOrNull { !it.preview && it.variants.isNotEmpty() }
            ?: throw RedgifsApi.ApiException("Aucune vidéo trouvée sur la page de la vidéo (${Http.hostOf(target.url)})")
        // Le titre de la liste et le compte lu dans l'adresse de la page de liste restent prioritaires
        return Resolved(
            main.id, item.title ?: main.title, main.variants, main.availableAt, main.notes,
            main.thumbnail ?: item.thumbnail, main.durationSec ?: item.durationSec, false, item.account ?: main.account,
        )
    }

    /** Télécharge un élément selon son plan. @return le fichier et la hauteur choisie (si connue). */
    private fun fetch(site: Site, item: Resolved, report: (Float?, String) -> Unit): Pair<File, Int?> {
        waitUntilAvailable(item, report)
        val tried = ArrayList<String>()
        // Source + type déjà refusés : inutile d'essayer leurs autres qualités (même cause, ex. jeton YouTube)
        val refusedKinds = HashSet<String>()
        var attempts = 0
        for (variant in candidates(item.variants)) {
            if (kindKey(variant) in refusedKinds) continue
            if (attempts++ >= MAX_CANDIDATES) break
            try {
                return fetchVariant(site, item, variant, report) to variant.height
            } catch (e: RedgifsApi.HttpError) {
                // Format refusé (ex. YouTube : jeton exigé, adresse expirée) : on essaie le suivant
                if (e.code !in REFUSED && tried.isEmpty()) throw e
                tried += label(variant) + " : HTTP ${e.code}"
                if (e.code !in REFUSED) break
                refusedKinds += kindKey(variant)
                report(null, "Format refusé (HTTP ${e.code}), essai d'un autre…")
            }
        }
        val details = if (item.notes.isEmpty()) "" else "\n\nAutres refus :\n" + item.notes.joinToString("\n")
        throw RedgifsApi.ApiException(
            (if (tried.isEmpty()) "Aucun format téléchargeable" else "Tous les formats ont été refusés :\n" + tried.joinToString("\n")) + details
        )
    }

    /** Pub YouTube d'avant-vidéo : les fichiers ne sont servis qu'une fois sa durée écoulée. */
    private fun waitUntilAvailable(item: Resolved, report: (Float?, String) -> Unit) {
        while (true) {
            val left = item.availableAt - System.currentTimeMillis()
            if (left <= 0) return
            report(null, "Attente imposée par YouTube (pub) : ${(left + 999) / 1000} s…")
            Thread.sleep(minOf(left, 1000L))
        }
    }

    private fun kindKey(v: Variant) = "${v.source}|${v.plan.javaClass.simpleName}"

    /** Ordre d'essai : le format choisi, puis les autres ≤ qualité demandée (meilleur d'abord), puis au-dessus. */
    private fun candidates(variants: List<Variant>): List<Variant> {
        val first = Extractors.pick(variants, quality)
        val rest = variants.filter { it !== first }
        val within = rest.filter { (it.height ?: 0) <= quality.maxHeight }.sortedByDescending { it.height ?: -1 }
        val above = rest.filter { (it.height ?: 0) > quality.maxHeight }.sortedBy { it.height }
        return listOf(first) + within + above
    }

    private fun label(v: Variant): String {
        val kind = when (v.plan) {
            is Plan.Hls -> "HLS"
            is Plan.Split -> if (v.plan.container == "webm") "VP9+Opus" else "vidéo+son"
            else -> "MP4"
        }
        return listOfNotNull(v.source, v.height?.let { "${it}p" }, kind).joinToString(" ")
    }

    /** Télécharge une variante selon son plan. */
    private fun fetchVariant(site: Site, item: Resolved, variant: Variant, report: (Float?, String) -> Unit): File {
        val q = variant.height?.let { "${it}p" } ?: "qualité d'origine"
        val tmpDir = File(context.cacheDir, "dl").apply { mkdirs() }
        fun tmp(ext: String) = File(tmpDir, UUID.randomUUID().toString() + "." + ext)

        val file = when (val plan = variant.plan) {
            is Plan.Direct -> RedgifsApi.retrying {
                val conn = Http.openOk(plan.url, plan.headers)
                try {
                    val name = Library.fileNameFor(item.title, item.id, plan.ext)
                    conn.inputStream.use { input ->
                        Library.save(context, site, "", name, input, conn.contentLengthLong) { w, t ->
                            report(fraction(w, t), "$q · ${sizes(w, t)}")
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }

            is Plan.Redgifs -> {
                val media = api.gif(plan.id)
                val ext = media.fileName.substringAfterLast('.', "mp4")
                RedgifsApi.retrying {
                    val conn = api.openStream(media)
                    try {
                        conn.inputStream.use { input ->
                            val name = Library.fileNameFor(item.title, item.id, ext)
                            Library.save(context, site, "", name, input, conn.contentLengthLong) { w, t ->
                                report(fraction(w, t), "${quality(media)} · ${sizes(w, t)}")
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            }

            is Plan.Hls -> {
                val video = tmp("ts")
                val audio = plan.audioUrl?.let { tmp("ts") }
                val out = tmp("mp4")
                try {
                    val videoShare = if (audio != null) 0.75f else 0.95f
                    val fmp4 = Hls.download(plan.url, plan.headers, video) { d, t ->
                        report(videoShare * d / t, "$q · segment $d/$t")
                    }
                    if (audio != null) {
                        Hls.download(plan.audioUrl, plan.headers, audio) { d, t ->
                            report(videoShare + 0.2f * d / t, "$q · audio $d/$t")
                        }
                    }
                    report(null, "$q · assemblage…")
                    val name = Library.fileNameFor(item.title, item.id, "mp4")
                    if (fmp4 && audio == null) {
                        Library.importFile(context, site, "", name, video)
                    } else {
                        try {
                            Remux.mux(listOfNotNull(video, audio), out)
                            Library.importFile(context, site, "", name, out)
                        } catch (e: Exception) {
                            // Assemblage impossible : on garde le flux brut (lisible tel quel par le lecteur)
                            val ext = if (fmp4) "mp4" else "ts"
                            Library.importFile(context, site, "", Library.fileNameFor(item.title, item.id, ext), video)
                        }
                    }
                } finally {
                    video.delete()
                    audio?.delete()
                    out.delete()
                }
            }

            is Plan.Split -> {
                val ext = plan.container
                val video = tmp(ext)
                val audio = tmp(if (ext == "webm") "weba" else "m4a")
                val out = tmp(ext)
                try {
                    val onVideo = { w: Long, t: Long -> report((fraction(w, t) ?: 0f) * 0.75f, "$q · vidéo ${sizes(w, t)}") }
                    val videoSize = plan.videoSize
                    if (videoSize != null && videoSize > 0) {
                        Http.downloadChunked(plan.videoUrl, plan.headers, video, videoSize, onProgress = onVideo)
                    } else {
                        RedgifsApi.retrying { Http.download(plan.videoUrl, plan.headers, video, onVideo) }
                    }
                    val audioUrl = plan.audioUrl
                    val hasAudio = audioUrl != null && try {
                        val onAudio = { w: Long, t: Long -> report(0.75f + (fraction(w, t) ?: 0f) * 0.2f, "$q · son ${sizes(w, t)}") }
                        val audioSize = plan.audioSize
                        if (audioSize != null && audioSize > 0) {
                            Http.downloadChunked(audioUrl, plan.headers, audio, audioSize, onProgress = onAudio)
                        } else {
                            RedgifsApi.retrying { Http.download(audioUrl, plan.headers, audio, onAudio) }
                        }
                        true
                    } catch (e: RedgifsApi.HttpError) {
                        // Son refusé (ex. YouTube 403) : pas de vidéo muette, on passe au format suivant
                        if (e.code in REFUSED) throw e
                        false
                    } catch (e: java.io.IOException) {
                        false // ex. Reddit : piste son absente à l'origine
                    }
                    report(null, "$q · assemblage…")
                    val name = Library.fileNameFor(item.title, item.id, ext)
                    if (!hasAudio) {
                        Library.importFile(context, site, "", name, video) // vidéo sans piste son à l'origine
                    } else {
                        try {
                            Remux.mux(listOf(video, audio), out, webm = ext == "webm")
                            Library.importFile(context, site, "", name, out)
                        } catch (e: Exception) {
                            Library.importFile(context, site, "", name, video) // au pire : sans le son
                        }
                    }
                } finally {
                    video.delete()
                    audio.delete()
                    out.delete()
                }
            }
        }
        report(1f, q)
        return file
    }

    private fun appendFailures(sb: StringBuilder, failed: List<String>) {
        if (failed.isEmpty()) return
        sb.append("\n• ").append(failed.size).append(" en échec :")
        failed.forEach { sb.append("\n   - ").append(it) }
    }

    companion object {
        /** Codes HTTP qui font passer au format suivant. */
        private val REFUSED = setOf(401, 403, 404, 410)
        private const val MAX_CANDIDATES = 12

        fun describe(e: Exception): String = when (e) {
            is RedgifsApi.ApiException -> e.message ?: "Erreur API"
            is java.net.UnknownHostException -> "Pas de connexion Internet (ou site bloqué par ton opérateur)"
            is java.net.SocketTimeoutException -> "Délai dépassé, réessaie"
            is javax.net.ssl.SSLException -> "Connexion sécurisée refusée (site bloqué ? essaie avec un VPN)"
            else -> "${e.javaClass.simpleName} : ${e.message}"
        }

        private fun quality(m: RedgifsApi.Media) = if (m.isHd) "HD" else "SD"

        private fun fraction(written: Long, total: Long): Float? =
            if (total > 0) (written.toFloat() / total).coerceIn(0f, 1f) else null

        private fun mb(bytes: Long) = String.format(Locale.FRANCE, "%.1f Mo", bytes / 1_048_576.0)

        private fun sizes(written: Long, total: Long) =
            if (total > 0) "${mb(written)} / ${mb(total)}" else mb(written)
    }
}
