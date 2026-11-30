package fr.perso.redgifsdl

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * « À classer » : pour chaque nouvelle vidéo, l'appli PROPOSE le compte / l'actrice / le youtubeur
 * (compte donné par le site, sinon début du titre, sinon retrouvé sur Internet pour les anciennes vidéos).
 * Tu valides ou tu corriges (appui sur une ligne), puis « Tout valider » : chaque vidéo nommée va dans le
 * dossier de son compte, et les comptes qui ont au moins 2 vidéos sont déplacés dans Fav.
 */
class ClassifyActivity : Activity() {

    private var entries: List<Classifier.Entry> = emptyList()
    private lateinit var adapter: EntryAdapter
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var confirm: Button
    private lateinit var namesButton: Button
    private var candidates: List<Classifier.Candidate> = emptyList()
    private val lookups = Executors.newFixedThreadPool(3)
    private val worker = Executors.newSingleThreadExecutor()
    private var pendingLookups = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy()
        setContentView(R.layout.activity_classify)
        findViewById<View>(R.id.root).applySystemBarInsets()
        title = getString(R.string.classify_title)
        actionBar?.setDisplayHomeAsUpEnabled(true)

        status = findViewById(R.id.classifyStatus)
        progress = findViewById(R.id.classifyProgress)
        confirm = findViewById(R.id.classifyConfirm)
        namesButton = findViewById(R.id.classifyNames)
        namesButton.setOnClickListener { chooseFrequentNames() }
        adapter = EntryAdapter(this)
        val list = findViewById<ListView>(R.id.classifyList)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> editName(entries[pos]) }
        confirm.setOnClickListener { validateAll() }
    }

    override fun onResume() {
        super.onResume()
        if (Lock.guard(this)) return
        load()
    }

    override fun onDestroy() {
        lookups.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun load() {
        val app = applicationContext
        worker.execute {
            val list = Classifier.entries(app)
            // Noms qui reviennent dans les titres de toutes les vidéos à classer
            val found = runCatching { Classifier.candidates(list, Classifier.knownNames(app)) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                entries = list
                candidates = found
                adapter.notifyDataSetChanged()
                refreshStatus()
                // Anciennes vidéos : recherche du compte sur Internet (RedGIFs, YouTube, X, Reddit)
                list.filter { it.source != Classifier.SRC_SITE && it.site in LOOKUP_SITES }.forEach { e ->
                    pendingLookups++
                    lookups.execute {
                        val found = Classifier.lookupOnline(e.site, e.file.name)
                        runOnUiThread {
                            pendingLookups--
                            if (found != null && !e.edited) {
                                e.name = found
                                e.source = Classifier.SRC_ONLINE
                            }
                            if (!isDestroyed) {
                                adapter.notifyDataSetChanged()
                                refreshStatus()
                            }
                        }
                    }
                }
                refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        val named = entries.count { !it.name.isNullOrBlank() }
        progress.visibility = if (pendingLookups > 0) View.VISIBLE else View.GONE
        status.text = when {
            entries.isEmpty() -> "Rien à classer."
            pendingLookups > 0 -> "${entries.size} vidéo(s) à classer — recherche des comptes… ($pendingLookups restantes)"
            else -> "${entries.size} vidéo(s) à classer, $named avec un nom proposé. Touche une ligne pour corriger le nom."
        }
        confirm.isEnabled = named > 0
        confirm.text = getString(R.string.classify_confirm_n, named)
        namesButton.visibility = if (candidates.isEmpty()) View.GONE else View.VISIBLE
        namesButton.text = "🔎 Noms fréquents trouvés dans tes titres (${candidates.size})"
    }

    /** Liste des noms qui reviennent : ce que tu coches est attribué à toutes les vidéos concernées. */
    private fun chooseFrequentNames() {
        val labels = candidates.map { "${it.name} — ${it.entries.size} vidéos" }.toTypedArray()
        val checked = BooleanArray(candidates.size)
        AlertDialog.Builder(this)
            .setTitle("Coche les vrais noms")
            .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("Attribuer") { _, _ ->
                var n = 0
                candidates.forEachIndexed { i, c ->
                    if (!checked[i]) return@forEachIndexed
                    c.entries.filter { !it.edited }.forEach { e ->
                        e.name = c.name
                        e.source = Classifier.SRC_FREQUENT
                        n++
                    }
                }
                adapter.notifyDataSetChanged()
                refreshStatus()
                Toast.makeText(this, "$n vidéo(s) nommée(s). Vérifie puis « Tout valider ».", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun editName(e: Classifier.Entry) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(e.name ?: "")
            setSelection(text.length)
            hint = getString(R.string.classify_hint)
        }
        val box = android.widget.FrameLayout(this).apply {
            val m = (20 * resources.displayMetrics.density).toInt()
            setPadding(m, m / 2, m, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(Names.titleOf(e.file.name).take(60))
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                val n = input.text.toString().trim()
                e.name = n.ifEmpty { null }
                e.edited = true
                e.source = if (n.isEmpty()) null else "saisi par toi"
                adapter.notifyDataSetChanged()
                refreshStatus()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun validateAll() {
        val app = applicationContext
        confirm.isEnabled = false
        val snapshot = entries.toList()
        worker.execute {
            val result = runCatching { Classifier.apply(app, snapshot) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { r ->
                    val fav = if (r.fav.moved > 0) "\nFav : ${r.fav.moved} vidéo(s) déplacée(s) dans ${r.fav.folders} dossier(s)." else ""
                    Toast.makeText(this, "${r.classified} vidéo(s) classée(s).$fav", Toast.LENGTH_LONG).show()
                }.onFailure { Toast.makeText(this, "Échec du classement : ${it.message}", Toast.LENGTH_LONG).show() }
                load()
            }
        }
    }

    private inner class EntryAdapter(val context: Context) : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: View.inflate(context, R.layout.item_folder, null)
            val e = entries[position]
            v.findViewById<TextView>(R.id.title).text = e.name?.takeIf { it.isNotBlank() } ?: "— nom à saisir —"
            v.findViewById<TextView>(R.id.subtitle).text =
                listOfNotNull(e.site.label, e.collection?.let { "collection $it" }, e.source, Names.titleOf(e.file.name).take(40))
                    .joinToString(" · ")
            Thumbs.load(context, e.file, v.findViewById<ImageView>(R.id.thumb))
            return v
        }
    }

    companion object {
        private val LOOKUP_SITES = setOf(Site.REDGIFS, Site.YOUTUBE, Site.TWITTER, Site.REDDIT)
    }
}
