package fr.perso.redgifsdl

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Bibliothèque privée : les fichiers sont dans le stockage interne de l'appli
 * (/data/data/<appli>/files/library), inaccessible aux autres applis :
 * invisibles dans la Galerie, Google Photos et les gestionnaires de fichiers.
 * Attention : ce dossier est effacé si l'appli est désinstallée.
 *
 * Organisation : library/<Site>/… ; pour RedGIFs, les vidéos seules à la racine du site
 * et une collection = un sous-dossier. Pour les autres sites, tout à la racine du site.
 */
object Library {

    /** Nom affiché pour la racine RedGIFs (vidéos téléchargées une par une). */
    const val SINGLES_LABEL = "À classer"

    /** Nombre minimal de vidéos d'un même compte pour le regrouper dans Fav. */
    const val FAV_MIN = 2

    private const val PART = ".part"
    private const val LAYOUT_MARKER = ".layout2"

    class Folder(val name: String, val dir: File, val count: Int) {
        val isSingles get() = name.isEmpty()
        val label get() = if (isSingles) SINGLES_LABEL else name
    }

    class SiteEntry(val site: Site, val count: Int, val cover: File?)

    @Volatile
    private var layoutChecked = false

    fun root(context: Context): File {
        val r = File(context.filesDir, "library")
        if (!layoutChecked) {
            synchronized(this) {
                if (!layoutChecked) {
                    migrateLayout(context, r)
                    layoutChecked = true
                }
            }
        }
        return r.apply { mkdirs() }
    }

    /**
     * Versions ≤ 2.3 : tout était directement dans library/ (RedGIFs uniquement).
     * On déplace l'ensemble dans library/RedGIFs par simple renommage de dossier.
     */
    private fun migrateLayout(context: Context, r: File) {
        if (File(r, LAYOUT_MARKER).exists()) return
        val hasOld = r.isDirectory && (r.list()?.isNotEmpty() == true)
        if (hasOld) {
            val tmp = File(context.filesDir, "library_old")
            if (r.renameTo(tmp)) {
                r.mkdirs()
                if (!tmp.renameTo(File(r, Site.REDGIFS.label))) {
                    // Échec improbable : on remet en place pour ne rien perdre
                    r.delete()
                    tmp.renameTo(r)
                    return
                }
            } else {
                return
            }
        }
        r.mkdirs()
        File(r, LAYOUT_MARKER).createNewFile()
    }

    fun siteDir(context: Context, site: Site): File = File(root(context), site.label)

    /** [folder] : "" pour la racine du site, sinon le sous-dossier (collection RedGIFs). */
    fun dir(context: Context, site: Site, folder: String): File =
        if (folder.isEmpty()) siteDir(context, site) else File(siteDir(context, site), folder)

    /** "" pour les vidéos seules, sinon le nom (nettoyé) de la collection. */
    fun folderFor(collectionName: String?): String = if (collectionName == null) "" else sanitize(collectionName)

    fun label(folder: String) = folder.ifEmpty { SINGLES_LABEL }

    fun sanitize(name: String, max: Int = 80): String {
        val cleaned = name
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim().trim('.').trim()
            .take(max).trim()
        return cleaned.ifEmpty { "Collection" }
    }

    /** Nom de fichier lisible avec l'identifiant entre crochets : "Titre [id].mp4" (ou "id.mp4" sans titre). */
    fun fileNameFor(title: String?, id: String, ext: String): String {
        val t = title?.let { sanitize(it, 60) }?.takeIf { it != "Collection" }
        return if (t == null) "$id.$ext" else "$t [$id].$ext"
    }

    private val BRACKET_ID = Regex("""\[([^\[\]]+)]\s*(?:\(\d+\))?\.[A-Za-z0-9]+$""")

    /**
     * Clé d'identification d'un fichier déjà téléchargé.
     * "Titre [abc123].mp4" -> "abc123" ; sinon (RedGIFs) l'identifiant en minuscules :
     * "NavyAdolescentRabbit.mp4", "NavyAdolescentRabbit (1).mp4" et
     * "NavyAdolescentRabbit-mobile.mp4" donnent tous "navyadolescentrabbit".
     */
    fun keyOf(fileName: String): String {
        BRACKET_ID.find(fileName)?.let { return it.groupValues[1].lowercase() }
        return fileName.lowercase()
            .substringBeforeLast('.')
            .replace(Regex("""\s*\(\d+\)$"""), "")
            .removeSuffix("-mobile")
    }

    private fun isMedia(f: File) = f.isFile && !f.name.endsWith(PART) && !f.name.startsWith(".")

    /**
     * Clés des fichiers déjà présents (voir [keyOf]). Pour une collection ([folder] non vide) : ceux de son
     * dossier. Sinon : ceux de TOUTE la bibliothèque, car une vidéo classée par compte ou déplacée dans Fav
     * n'est plus à la racine du site mais ne doit pas être retéléchargée.
     */
    fun existingKeys(context: Context, site: Site, folder: String): Set<String> =
        if (folder.isEmpty()) allKeys(context)
        else dir(context, site, folder).listFiles()?.filter(::isMedia)?.mapTo(HashSet()) { keyOf(it.name) } ?: emptySet()

    fun allKeys(context: Context): Set<String> =
        root(context).walkTopDown().filter(::isMedia).mapTo(HashSet()) { keyOf(it.name) }

    /** Sites ayant au moins un fichier : Fav d'abord, puis dans l'ordre de l'énumération. */
    fun sites(context: Context): List<SiteEntry> = Site.entries.sortedBy { it != Site.FAV }.mapNotNull { site ->
        val all = allMedia(siteDir(context, site))
        if (all.isEmpty()) null else SiteEntry(site, all.size, all.first())
    }

    /** Le site a-t-il des sous-dossiers non vides (collections, comptes) ? */
    fun hasSubfolders(context: Context, site: Site): Boolean =
        siteDir(context, site).listFiles()?.any { it.isDirectory && media(it).isNotEmpty() } == true

    // ------------------------------------------------------------------ classement par compte et Fav

    /** Dossier de compte du site : celui qui existe déjà pour ce nom (accents/casse près), sinon un nouveau. */
    private fun accountFolder(context: Context, parent: File, account: String): File {
        val k = Names.key(account)
        parent.listFiles()?.firstOrNull {
            it.isDirectory && Names.key(it.name) == k && CollectionStore.forFolder(context, it.name) == null
        }?.let { return it }
        var name = sanitize(account, 60)
        if (parent.name != Site.FAV.label && CollectionStore.forFolder(context, name) != null) name = "$name (compte)"
        return File(parent, name)
    }

    /** Déplace le fichier (et sa copie censurée, ses zones) dans [targetDir]. @return le fichier à son nouvel emplacement. */
    private fun moveWithCompanions(context: Context, file: File, targetDir: File): File {
        if (!targetDir.isDirectory && !targetDir.mkdirs()) throw IOException("Impossible de créer ${targetDir.name}")
        val src = file.parentFile ?: throw IOException("Dossier introuvable")
        val base = file.nameWithoutExtension
        val target = uniqueFile(targetDir, file.name)
        if (!file.renameTo(target)) throw IOException("Impossible de déplacer ${file.name}")
        Thumbs.forget(context, file)
        File(src, ".${file.name}.zones.json").takeIf { it.isFile }?.renameTo(File(targetDir, ".${target.name}.zones.json"))
        src.listFiles()?.filter { it.isFile && it.name.startsWith("$base - censuré") }?.forEach { c ->
            val dest = uniqueFile(targetDir, c.name)
            if (c.renameTo(dest)) Thumbs.forget(context, c)
        }
        return target
    }

    /**
     * Classe une vidéo de la racine d'un site dans le dossier de son compte (le nom est celui que tu as validé).
     * @return le fichier à son nouvel emplacement, ou null si ce n'est pas une vidéo à classer.
     */
    fun classify(context: Context, file: File, account: String): File? {
        val (site, folder) = locate(context, file) ?: return null
        val name = account.trim()
        // À la racine d'un site ou dans une collection (sinon : déjà classée ou dans Fav)
        val fromCollection = folder.isNotEmpty() && CollectionStore.forFolder(context, folder) != null
        if (site == Site.FAV || (folder.isNotEmpty() && !fromCollection) || name.isEmpty()) return null
        val target = moveWithCompanions(context, file, accountFolder(context, siteDir(context, site), name))
        LibraryMeta.put(context, keyOf(target.name), site, name, confirmed = true, origin = folder.takeIf { fromCollection })
        return target
    }

    class FavResult(val moved: Int, val folders: Int)

    /**
     * Regroupe dans Fav/<nom> toutes les vidéos classées (nom validé) dont le compte a au moins [FAV_MIN]
     * vidéos, tous sites confondus (« Madelaine Rousset » = « madelaine_rousset »). Les fichiers sont déplacés.
     * Seules les vidéos dont tu as validé le compte sont déplacées.
     */
    fun regroupFav(context: Context): FavResult {
        val meta = LibraryMeta.all(context)
        val favRoot = siteDir(context, Site.FAV)
        val favDirs = HashMap<String, File>()
        val favCount = HashMap<String, Int>()
        favRoot.listFiles()?.filter { it.isDirectory }?.forEach { d ->
            favDirs[Names.key(d.name)] = d
            favCount[Names.key(d.name)] = media(d).size
        }
        val outside = LinkedHashMap<String, MutableList<Pair<File, String>>>() // clé de compte -> (fichier, nom d'origine)
        for (site in Site.entries) {
            if (site == Site.FAV) continue
            siteDir(context, site).listFiles()?.filter { it.isDirectory }?.forEach { d ->
                media(d).forEach { f ->
                    val info = meta[keyOf(f.name)]
                    val account = info?.account
                    if (info != null && info.confirmed && account != null && Names.key(account).isNotEmpty()) {
                        outside.getOrPut(Names.key(account)) { ArrayList() } += f to account
                    }
                }
            }
        }
        var moved = 0
        val touched = HashSet<String>()
        for ((k, files) in outside) {
            if (files.size + (favCount[k] ?: 0) < FAV_MIN) continue
            val dir = favDirs[k] ?: run {
                // Graphie la plus soignée : avec majuscules d'abord (« SweetieFox » plutôt que « sweetiefox »), puis la plus fréquente
                val display = files.groupingBy { it.second }.eachCount().entries
                    .sortedWith(compareByDescending<Map.Entry<String, Int>> { e -> e.key.any { it.isUpperCase() } }.thenByDescending { it.value })
                    .firstOrNull()?.key ?: files.first().second
                File(favRoot, sanitize(display, 60))
            }
            for ((f, _) in files) {
                runCatching { moveWithCompanions(context, f, dir) }.onSuccess { moved++; touched += k }
            }
        }
        // Dossiers de compte laissés vides : supprimés
        for (site in Site.entries) {
            siteDir(context, site).listFiles()
                ?.filter { it.isDirectory && it.list()?.isEmpty() == true && CollectionStore.forFolder(context, it.name) == null }
                ?.forEach { it.delete() }
        }
        return FavResult(moved, touched.size)
    }

    /** Taille totale (octets) des fichiers de la bibliothèque, tous sites confondus. */
    fun totalSize(context: Context): Long =
        root(context).walkTopDown().filter(::isMedia).sumOf { it.length() }

    /** Tous les fichiers d'un dossier et de ses sous-dossiers, du plus récent au plus ancien. */
    fun allMedia(dir: File): List<File> =
        dir.walkTopDown().filter(::isMedia).sortedByDescending { it.lastModified() }.toList()

    /** Dossiers non vides d'un site : "Vidéos seules" d'abord, puis les collections par ordre alphabétique. */
    fun folders(context: Context, site: Site): List<Folder> {
        val root = siteDir(context, site)
        val result = ArrayList<Folder>()
        val singles = media(root).size
        if (singles > 0) result += Folder("", root, singles)
        root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() }?.forEach { d ->
            val n = media(d).size
            if (n > 0) result += Folder(d.name, d, n)
        }
        return result
    }

    /** Fichiers d'un dossier, du plus récent au plus ancien. */
    fun media(dir: File): List<File> =
        dir.listFiles()?.filter(::isMedia)?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun isImage(f: File) = f.extension.lowercase() in setOf("jpg", "jpeg", "png", "gif", "webp")

    /** Site et dossier d'un fichier de la bibliothèque. */
    fun locate(context: Context, file: File): Pair<Site, String>? {
        val rel = runCatching { file.relativeTo(root(context)).path }.getOrNull() ?: return null
        val parts = rel.split(File.separatorChar)
        val site = Site.fromLabel(parts.firstOrNull()) ?: return null
        return site to (if (parts.size >= 3) parts[1] else "")
    }

    /** Écrit d'abord dans un fichier ".part", renommé seulement si le téléchargement est complet. */
    fun save(
        context: Context,
        site: Site,
        folder: String,
        fileName: String,
        input: InputStream,
        totalBytes: Long,
        onProgress: (written: Long, total: Long) -> Unit,
    ): File {
        val dir = dir(context, site, folder)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Impossible de créer le dossier ${label(folder)}")
        val target = uniqueFile(dir, fileName)
        val part = File(dir, target.name + PART)
        try {
            FileOutputStream(part).use { out -> copy(input, out, totalBytes, onProgress) }
            if (!part.renameTo(target)) throw IOException("Impossible de finaliser ${target.name}")
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        return target
    }

    /** Range un fichier déjà complet (ex. vidéo réassemblée dans le cache) dans la bibliothèque. */
    fun importFile(context: Context, site: Site, folder: String, fileName: String, src: File): File {
        val dir = dir(context, site, folder)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Impossible de créer le dossier ${label(folder)}")
        val target = uniqueFile(dir, fileName)
        if (!src.renameTo(target)) {
            val part = File(dir, target.name + PART)
            try {
                src.inputStream().use { input -> FileOutputStream(part).use { input.copyTo(it, 64 * 1024) } }
                if (!part.renameTo(target)) throw IOException("Impossible de finaliser ${target.name}")
            } catch (e: Exception) {
                part.delete()
                throw e
            }
            src.delete()
        }
        return target
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "mp4")
        var file = File(dir, fileName)
        var n = 1
        while (file.exists()) file = File(dir, "$base (${n++}).$ext")
        return file
    }

    fun delete(context: Context, file: File) {
        file.delete()
        File(file.parentFile, ".${file.name}.zones.json").delete() // zones de censure (CensorJob)
        Thumbs.forget(context, file)
    }

    /**
     * Suppression demandée par l'utilisateur : si le fichier vient d'une collection RedGIFs,
     * il est noté comme exclu pour que la mise à jour ne le retélécharge pas.
     */
    fun removeByUser(context: Context, file: File) {
        val location = locate(context, file)
        delete(context, file)
        if (location != null && location.first == Site.REDGIFS && location.second.isNotEmpty()) {
            CollectionStore.exclude(context, location.second, keyOf(file.name))
        }
    }

    /** Supprime le dossier ; pour une collection RedGIFs, oublie aussi son lien. */
    fun deleteFolder(context: Context, site: Site, folder: Folder) {
        media(folder.dir).forEach { delete(context, it) }
        if (!folder.isSingles) {
            folder.dir.deleteRecursively()
            if (site == Site.REDGIFS) CollectionStore.forgetFolder(context, folder.name)
        }
    }

    private fun copy(input: InputStream, out: OutputStream, total: Long, onProgress: (Long, Long) -> Unit) {
        val buf = ByteArray(64 * 1024)
        var written = 0L
        var lastReport = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            written += n
            if (written - lastReport >= 128 * 1024) {
                lastReport = written
                onProgress(written, total)
            }
        }
        if (total > 0 && written < total) throw IOException("Téléchargement interrompu ($written / $total octets)")
        onProgress(written, total)
    }

    // --- Migration des anciennes versions (Téléchargements/RedGIFs, public) vers la bibliothèque privée ---

    private const val OLD_ROOT = "RedGIFs"

    /**
     * Déplace les fichiers de Téléchargements/RedGIFs (créés par les versions précédentes)
     * dans la bibliothèque privée, puis supprime les originaux. @return le nombre de fichiers déplacés.
     */
    fun migrateFromDownloads(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) migrateMediaStore(context) else migrateLegacy(context)

    /** "Download/RedGIFs/" -> "", "Download/RedGIFs/Ma collection/" -> "Ma collection" */
    private fun folderFromOldPath(relativePath: String): String =
        relativePath.trimEnd('/').substringAfter("${Environment.DIRECTORY_DOWNLOADS}/$OLD_ROOT", "")
            .trim('/').substringBefore('/')

    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private fun migrateMediaStore(context: Context): Int {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val items = ArrayList<Triple<Long, String, String>>() // id, nom, dossier
        // Sans permission, MediaStore ne renvoie que les fichiers créés par cette appli.
        resolver.query(
            collection,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
            ),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$OLD_ROOT/%"),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                items += Triple(c.getLong(0), name, folderFromOldPath(c.getString(2) ?: ""))
            }
        }
        var moved = 0
        for ((id, name, folder) in items) {
            val uri = ContentUris.withAppendedId(collection, id)
            try {
                if (keyOf(name) !in existingKeys(context, Site.REDGIFS, folder)) {
                    resolver.openInputStream(uri)?.use { input -> save(context, Site.REDGIFS, folder, name, input, -1) { _, _ -> } }
                        ?: continue
                }
                resolver.delete(uri, null, null)
                moved++
            } catch (_: Exception) {
                // on laisse l'original en place, nouvel essai au prochain lancement
            }
        }
        return moved
    }

    @Suppress("DEPRECATION")
    private fun migrateLegacy(context: Context): Int {
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            return 0
        }
        val oldRoot = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), OLD_ROOT)
        if (!oldRoot.isDirectory) return 0
        var moved = 0
        val sources = (oldRoot.listFiles()?.toList() ?: emptyList()).flatMap { f ->
            if (f.isDirectory) (f.listFiles()?.map { f.name to it } ?: emptyList()) else listOf("" to f)
        }
        for ((folder, file) in sources) {
            if (!file.isFile) continue
            try {
                if (keyOf(file.name) !in existingKeys(context, Site.REDGIFS, folder)) {
                    file.inputStream().use { save(context, Site.REDGIFS, folder, file.name, it, file.length()) { _, _ -> } }
                }
                file.delete()
                android.media.MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
                moved++
            } catch (_: Exception) {
            }
        }
        oldRoot.listFiles()?.filter { it.isDirectory }?.forEach { it.delete() } // seulement si vides
        oldRoot.delete()
        return moved
    }
}
