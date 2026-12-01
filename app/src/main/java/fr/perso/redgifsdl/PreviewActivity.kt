package fr.perso.redgifsdl

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Aperçu avant téléchargement : pour chaque lien, ce qui va être téléchargé (miniature, titre, durée,
 * qualité), avec une case cochée par défaut. Les vidéos sont séparées en "Vidéos longues" et
 * "Courtes / reels" (≤ 1 min 30). On décoche ce qu'on ne veut pas, puis "Télécharger (N)".
 * Appui sur un en-tête (lien ou section) = coche/décoche toute la section.
 *
 * Vidéos sans miniature ni durée (pages quelconques) : l'appli lit une image et la durée
 * directement dans le fichier vidéo (en arrière-plan, sans le télécharger en entier).
 */
class PreviewActivity : Activity() {

    private class Group(val link: String, val target: Links.Target) {
        var label: String = Links.describe(target)
        var items: List<Downloader.PreviewItem> = emptyList()
        var error: String? = null
        var loading = true
    }

    /** Ligne : en-tête de lien, en-tête de section (longues / courtes), ou élément. */
    private sealed class Row(val group: Group) {
        class GroupHeader(g: Group) : Row(g)
        class Section(g: Group, val title: String, val items: List<Downloader.PreviewItem>) : Row(g)
        class Item(g: Group, val item: Downloader.PreviewItem) : Row(g)
    }

    private val groups = ArrayList<Group>()
    private val rows = ArrayList<Row>()
    private val unchecked = HashSet<String>() // clés "lien|id" décochées (tout est coché par défaut)
    private lateinit var adapter: RowAdapter
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var confirm: Button
    private lateinit var toggleAll: Button
    private lateinit var quality: Quality
    private val worker = Executors.newSingleThreadExecutor()
    private val prober = Executors.newFixedThreadPool(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy()
        setContentView(R.layout.activity_preview)
        findViewById<View>(R.id.root).applySystemBarInsets()
        title = getString(R.string.preview_title)
        actionBar?.setDisplayHomeAsUpEnabled(true)

        status = findViewById(R.id.previewStatus)
        progress = findViewById(R.id.previewProgress)
        confirm = findViewById(R.id.confirmButton)
        toggleAll = findViewById(R.id.toggleAllButton)
        quality = Quality.fromName(intent.getStringExtra(EXTRA_QUALITY))

        val list = findViewById<ListView>(R.id.previewList)
        adapter = RowAdapter(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> onRowClick(rows[pos]) }
        confirm.setOnClickListener { startDownloads() }
        toggleAll.setOnClickListener {
            val all = selectableKeys()
            if (all.all { it !in unchecked }) unchecked.addAll(all) else unchecked.removeAll(all.toSet())
            refresh()
        }

        Links.parseAll(intent.getStringExtra(EXTRA_TEXT) ?: "").forEach { (link, target) -> groups += Group(link, target) }
        if (groups.isEmpty()) {
            Toast.makeText(this, "Lien non pris en charge", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        refresh()
        // Analyse des liens un par un, en arrière-plan
        val app = applicationContext
        groups.forEach { g ->
            worker.execute {
                val silent = object : Downloader.Listener {
                    override fun onStatus(text: String) {}
                    override fun onProgress(fraction: Float?) {}
                }
                try {
                    val p = Downloader(app, silent, quality).preview(g.target)
                    runOnUiThread {
                        g.label = p.label
                        g.items = p.items
                        // Mini-clips d'aperçu des vignettes : décochés par défaut
                        p.items.filter { it.likelyPreview }.forEach { unchecked.add(key(g, it.id)) }
                        probeMissing(g)
                    }
                } catch (e: Exception) {
                    runOnUiThread { g.error = Downloader.describe(e) }
                } finally {
                    runOnUiThread {
                        g.loading = false
                        if (!isDestroyed) refresh()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Lock.guard(this)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        prober.shutdownNow()
        super.onDestroy()
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // ------------------------------------------------------------------ miniature / durée lues dans la vidéo

    private fun probeMissing(g: Group) {
        g.items.filter { (it.thumbnail == null || it.durationSec == null) && it.probeUrl != null }.take(MAX_PROBES).forEach { item ->
            prober.execute {
                val url = item.probeUrl ?: return@execute
                if (item.probeIsHls) {
                    val d = runCatching { Hls.durationSec(url, item.probeHeaders) }.getOrNull()
                    if (d != null) runOnUiThread { item.durationSec = item.durationSec ?: d; if (!isDestroyed) refresh() }
                    return@execute
                }
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(url, HashMap(item.probeHeaders + ("User-Agent" to Http.DESKTOP_UA)))
                    val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    val frame = if (item.thumbnail == null) {
                        val at = ((ms ?: 0) * 1000 / 10).coerceIn(0, 5_000_000) // ~10 % de la vidéo, 5 s max
                        r.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { RemoteThumbs.shrink(it) }
                    } else null
                    runOnUiThread {
                        if (ms != null && item.durationSec == null) item.durationSec = (ms / 1000).toInt()
                        if (frame != null) {
                            val key = RemoteThumbs.FRAME + url
                            RemoteThumbs.put(key, frame)
                            item.thumbnail = key
                        }
                        if (!isDestroyed) refresh()
                    }
                } catch (_: Exception) {
                    // fichier illisible à distance : on garde la ligne sans image
                } finally {
                    runCatching { r.release() }
                }
            }
        }
    }

    // ------------------------------------------------------------------ sélection

    private fun key(g: Group, id: String) = g.link + "|" + id

    /** Éléments qui seront vraiment téléchargés s'ils sont cochés (hors déjà présents). */
    private fun selectableKeys() = groups.flatMap { g -> g.items.filter { it.skipped == null }.map { key(g, it.id) } }

    private fun toggle(g: Group, items: List<Downloader.PreviewItem>) {
        val keys = items.filter { it.skipped == null }.map { key(g, it.id) }
        if (keys.all { it !in unchecked }) unchecked.addAll(keys) else unchecked.removeAll(keys.toSet())
    }

    private fun onRowClick(row: Row) {
        when (row) {
            is Row.GroupHeader -> toggle(row.group, row.group.items)
            is Row.Section -> toggle(row.group, row.items)
            is Row.Item -> if (row.item.skipped == null) {
                val k = key(row.group, row.item.id)
                if (!unchecked.remove(k)) unchecked.add(k)
            }
        }
        refresh()
    }

    private fun refresh() {
        rows.clear()
        for (g in groups) {
            rows += Row.GroupHeader(g)
            // Séparation vidéos longues / courtes (reels) / durée inconnue
            val main = g.items.filter { !it.likelyPreview }
            val previews = g.items.filter { it.likelyPreview }
            val long = main.filter { (it.durationSec ?: -1) > SHORT_MAX }
            val short = main.filter { it.durationSec != null && it.durationSec!! <= SHORT_MAX }
            val unknown = main.filter { it.durationSec == null }
            val sections = listOf(
                "Vidéos longues" to long,
                "Courtes / reels (≤ 1 min 30)" to short,
                "Images et durée inconnue" to unknown,
                "Aperçus de vignettes (probablement pas la vidéo de la page)" to previews,
            ).filter { it.second.isNotEmpty() }
            if (sections.size <= 1) {
                g.items.forEach { rows += Row.Item(g, it) }
            } else {
                for ((title, items) in sections) {
                    rows += Row.Section(g, "$title (${items.size})", items)
                    items.forEach { rows += Row.Item(g, it) }
                }
            }
        }
        adapter.notifyDataSetChanged()

        val loading = groups.count { it.loading }
        val found = groups.sumOf { it.items.size }
        val selected = selectableKeys().count { it !in unchecked }
        progress.visibility = if (loading > 0) View.VISIBLE else View.GONE
        status.text = when {
            loading > 0 -> "Analyse des liens… (${groups.size - loading}/${groups.size}) — $found élément(s) trouvé(s)"
            found == 0 -> "Rien à télécharger."
            else -> "$found élément(s) trouvé(s). Décoche ce que tu ne veux pas télécharger."
        }
        confirm.isEnabled = loading == 0 && selected > 0
        confirm.text = getString(R.string.download_n, selected)
        toggleAll.setText(if (selectableKeys().all { it !in unchecked }) R.string.uncheck_all else R.string.check_all)
    }

    private fun startDownloads() {
        var count = 0
        for (g in groups) {
            if (g.error != null) continue
            val wanted = g.items.filter { it.skipped == null }
            val chosen = wanted.filter { key(g, it.id) !in unchecked }
            if (chosen.isEmpty()) continue
            // Tout coché : pas de filtre (le service retélécharge la liste à jour)
            val only = if (chosen.size == wanted.size) null else chosen.map { it.id }
            DownloadService.start(this, g.link, quality, only)
            count += chosen.size
        }
        Toast.makeText(this, "$count téléchargement(s) lancé(s)", Toast.LENGTH_SHORT).show()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    private inner class RowAdapter(val context: Context) : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Item) 1 else 0

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            val g = row.group
            if (row !is Row.Item) {
                val tv = (convertView as? TextView) ?: TextView(context)
                fun countSel(items: List<Downloader.PreviewItem>) =
                    "${items.count { it.skipped == null && key(g, it.id) !in unchecked }}/${items.count { it.skipped == null }}"
                if (row is Row.GroupHeader) {
                    tv.setPadding(dp(16), dp(14), dp(16), dp(6))
                    tv.setTypeface(null, Typeface.BOLD)
                    tv.textSize = 15f
                    tv.text = when {
                        g.loading -> "${g.label}\nAnalyse…"
                        g.error != null -> "${g.label}\n✖ ${g.error}"
                        else -> "${g.label} — ${countSel(g.items)} sélectionné(s)"
                    }
                } else if (row is Row.Section) {
                    tv.setPadding(dp(16), dp(10), dp(16), dp(4))
                    tv.setTypeface(null, Typeface.BOLD_ITALIC)
                    tv.textSize = 13f
                    tv.text = "${row.title} — ${countSel(row.items)}"
                }
                return tv
            }
            val item = row.item
            val v = convertView ?: View.inflate(context, R.layout.item_preview, null)
            RemoteThumbs.load(item.thumbnail, v.findViewById<ImageView>(R.id.previewThumb))
            v.findViewById<TextView>(R.id.previewTitle).text = item.title
            v.findViewById<TextView>(R.id.previewInfo).text =
                listOfNotNull(item.durationSec?.let(::formatDuration), item.quality, item.skipped?.let { "✔ $it (ignorée)" })
                    .joinToString(" · ")
            val box = v.findViewById<CheckBox>(R.id.previewCheck)
            box.isEnabled = item.skipped == null
            box.isChecked = item.skipped == null && key(g, item.id) !in unchecked
            v.alpha = if (item.skipped == null) 1f else 0.5f
            return v
        }

        private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    }

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_QUALITY = "quality"
        /** Au-delà : "vidéo longue" ; en dessous ou égal : "courte / reel". */
        const val SHORT_MAX = 90
        private const val MAX_PROBES = 40

        /** 75 -> "1:15", 3725 -> "1:02:05" */
        fun formatDuration(sec: Int): String =
            if (sec >= 3600) String.format(Locale.FRANCE, "%d:%02d:%02d", sec / 3600, sec % 3600 / 60, sec % 60)
            else String.format(Locale.FRANCE, "%d:%02d", sec / 60, sec % 60)

        fun open(context: Context, text: String, quality: Quality) {
            context.startActivity(
                Intent(context, PreviewActivity::class.java).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_QUALITY, quality.name)
            )
        }
    }
}
