package fr.perso.redgifsdl

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors

/**
 * Page YouTube intégrée : recherche de youtubeurs, "Mes chaînes" (★) et listes de youtubeurs proposés.
 * Un appui sur une chaîne (ou un nom proposé) ouvre ses dernières vidéos (ChannelActivity).
 */
class YoutubeActivity : Activity() {

    /** Ligne : titre de section, chaîne, ou nom proposé (recherché au clic). */
    private sealed class Row {
        class Header(val title: String) : Row()
        class Ch(val channel: YoutubeApi.Channel) : Row()
        class Suggestion(val name: String) : Row()
    }

    private val rows = ArrayList<Row>()
    private var results: List<YoutubeApi.Channel>? = null
    private var lastQuery = ""
    private lateinit var adapter: RowAdapter
    private lateinit var search: EditText
    private lateinit var progress: ProgressBar
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy()
        setContentView(R.layout.activity_youtube)
        findViewById<View>(R.id.root).applySystemBarInsets()
        title = "YouTube"
        actionBar?.setDisplayHomeAsUpEnabled(true)

        search = findViewById(R.id.ytSearch)
        progress = findViewById(R.id.ytProgress)
        adapter = RowAdapter(this)
        val list = findViewById<ListView>(R.id.ytList)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            when (val r = rows[pos]) {
                is Row.Ch -> openChannel(r.channel)
                is Row.Suggestion -> openByName(r.name)
                else -> Unit
            }
        }
        findViewById<Button>(R.id.ytSearchButton).setOnClickListener { doSearch() }
        search.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) {
                doSearch(); true
            } else false
        }
    }

    override fun onResume() {
        super.onResume()
        if (Lock.guard(this)) return
        refresh() // les favoris ont pu changer depuis la page d'une chaîne
    }

    override fun onDestroy() {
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

    /** Retour (bouton ou geste) pendant l'affichage des résultats : revenir à la liste. */
    private fun closeResults() {
        results = null
        search.setText("")
        refresh()
    }

    // Android 13+ : rappel actif seulement quand des résultats sont affichés
    private val backCallback: Any? = if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { closeResults() } else null
    private var backRegistered = false

    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        val cb = backCallback as OnBackInvokedCallback
        if (results != null && !backRegistered) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backRegistered = true
        } else if (results == null && backRegistered) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backRegistered = false
        }
    }

    @Deprecated("Android 12 et moins ; à partir de 13 : OnBackInvokedDispatcher (updateBackCallback)")
    @Suppress("GestureBackNavigation")
    override fun onBackPressed() {
        if (results != null) {
            closeResults()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun refresh() {
        rows.clear()
        val r = results
        if (r != null) {
            rows += Row.Header(if (r.isEmpty()) "Aucune chaîne pour « $lastQuery »" else "Résultats pour « $lastQuery »")
            r.forEach { rows += Row.Ch(it) }
        } else {
            val favs = YoutubeApi.favorites(this)
            rows += Row.Header("Mes chaînes")
            if (favs.isEmpty()) rows += Row.Header("(touche ☆ sur une chaîne pour l'ajouter ici)")
            favs.forEach { rows += Row.Ch(it) }
            YoutubeApi.SUGGESTIONS.forEach { (section, names) ->
                rows += Row.Header(section)
                names.forEach { rows += Row.Suggestion(it) }
            }
        }
        adapter.notifyDataSetChanged()
        updateBackCallback()
    }

    private fun doSearch() {
        val q = search.text.toString().trim()
        if (q.isEmpty()) return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        progress.visibility = View.VISIBLE
        worker.execute {
            val res = runCatching { YoutubeApi.searchChannels(q) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                res.onSuccess {
                    lastQuery = q
                    results = it
                    refresh()
                }.onFailure { toast("Recherche impossible : " + Downloader.describe(it as? Exception ?: Exception(it))) }
            }
        }
    }

    /** Nom proposé : recherche, puis ouverture de la première chaîne trouvée. */
    private fun openByName(name: String) {
        progress.visibility = View.VISIBLE
        worker.execute {
            val res = runCatching { YoutubeApi.searchChannels(name).firstOrNull() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                res.onSuccess { ch -> if (ch != null) openChannel(ch) else toast("Chaîne « $name » introuvable") }
                    .onFailure { toast("Recherche impossible : " + Downloader.describe(it as? Exception ?: Exception(it))) }
            }
        }
    }

    private fun openChannel(ch: YoutubeApi.Channel) {
        startActivity(
            Intent(this, ChannelActivity::class.java)
                .putExtra(ChannelActivity.EXTRA_ID, ch.id)
                .putExtra(ChannelActivity.EXTRA_NAME, ch.name)
                .putExtra(ChannelActivity.EXTRA_AVATAR, ch.avatar)
        )
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private inner class RowAdapter(val context: Context) : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Ch) 1 else 0
        override fun isEnabled(position: Int) = rows[position] !is Row.Header

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            if (row is Row.Ch) {
                val v = convertView ?: View.inflate(context, R.layout.item_channel, null)
                val ch = row.channel
                RemoteThumbs.load(ch.avatar, v.findViewById<ImageView>(R.id.chAvatar))
                v.findViewById<TextView>(R.id.chName).text = ch.name
                v.findViewById<TextView>(R.id.chInfo).apply {
                    text = ch.info ?: ""
                    visibility = if (ch.info == null) View.GONE else View.VISIBLE
                }
                val star = v.findViewById<TextView>(R.id.chStar)
                star.text = if (YoutubeApi.isFavorite(context, ch.id)) "★" else "☆"
                star.setOnClickListener {
                    val now = YoutubeApi.toggleFavorite(context, ch)
                    toast(if (now) "${ch.name} ajouté à Mes chaînes" else "${ch.name} retiré de Mes chaînes")
                    refresh()
                }
                return v
            }
            val tv = (convertView as? TextView) ?: TextView(context)
            val d = resources.displayMetrics.density
            when (row) {
                is Row.Header -> {
                    tv.text = row.title
                    tv.setTypeface(null, Typeface.BOLD)
                    tv.textSize = 14f
                    tv.setPadding((16 * d).toInt(), (16 * d).toInt(), (16 * d).toInt(), (6 * d).toInt())
                }
                is Row.Suggestion -> {
                    tv.text = row.name
                    tv.setTypeface(null, Typeface.NORMAL)
                    tv.textSize = 16f
                    tv.setPadding((28 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
                }
                else -> Unit
            }
            return tv
        }
    }
}
