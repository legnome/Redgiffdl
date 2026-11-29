package fr.perso.redgifsdl

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** Dernières vidéos d'une chaîne YouTube, avec un bouton "DL" à droite de chaque vidéo. */
class ChannelActivity : Activity() {

    private var videos: List<YoutubeApi.Video> = emptyList()
    private val started = HashSet<String>() // vidéos lancées depuis cet écran
    private var existing: Set<String> = emptySet()
    private lateinit var adapter: VideoAdapter
    private lateinit var channel: YoutubeApi.Channel
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy()
        setContentView(R.layout.activity_channel)
        findViewById<View>(R.id.root).applySystemBarInsets()
        actionBar?.setDisplayHomeAsUpEnabled(true)

        channel = YoutubeApi.Channel(
            intent.getStringExtra(EXTRA_ID) ?: run { finish(); return },
            intent.getStringExtra(EXTRA_NAME) ?: "",
            intent.getStringExtra(EXTRA_AVATAR),
            null,
        )
        title = channel.name

        // En-tête : avatar, nom, ★
        val header = findViewById<View>(R.id.channelHeader)
        RemoteThumbs.load(channel.avatar, header.findViewById<ImageView>(R.id.chAvatar))
        header.findViewById<TextView>(R.id.chName).text = channel.name
        header.findViewById<TextView>(R.id.chInfo).text = getString(R.string.yt_latest)
        val star = header.findViewById<TextView>(R.id.chStar)
        fun showStar() {
            star.text = if (YoutubeApi.isFavorite(this, channel.id)) "★" else "☆"
        }
        showStar()
        star.setOnClickListener {
            YoutubeApi.toggleFavorite(this, channel)
            showStar()
        }

        adapter = VideoAdapter(this)
        findViewById<ListView>(R.id.channelList).adapter = adapter
        load()
    }

    override fun onResume() {
        super.onResume()
        if (Lock.guard(this)) return
        existing = Library.existingKeys(this, Site.YOUTUBE, "")
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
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

    private fun load() {
        val progress = findViewById<ProgressBar>(R.id.channelProgress)
        val status = findViewById<TextView>(R.id.channelStatus)
        worker.execute {
            val res = runCatching { YoutubeApi.latestVideos(channel.id) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                res.onSuccess {
                    videos = it
                    if (it.isEmpty()) {
                        status.visibility = View.VISIBLE
                        status.text = getString(R.string.yt_no_video)
                    }
                    adapter.notifyDataSetChanged()
                }.onFailure {
                    status.visibility = View.VISIBLE
                    status.text = "✖ " + Downloader.describe(it as? Exception ?: Exception(it))
                }
            }
        }
    }

    private fun download(v: YoutubeApi.Video) {
        val quality = Quality.fromName(getSharedPreferences("app", MODE_PRIVATE).getString("quality", null))
        DownloadService.start(this, v.url, quality)
        started += v.id
        adapter.notifyDataSetChanged()
        Toast.makeText(this, "Téléchargement lancé : ${v.title}", Toast.LENGTH_SHORT).show()
    }

    /** "2026-11-20T15:00:03+00:00" -> "20/11/2026" */
    private fun shortDate(iso: String?): String {
        val d = iso?.take(10)?.split('-') ?: return ""
        return if (d.size == 3) "${d[2]}/${d[1]}/${d[0]}" else ""
    }

    private inner class VideoAdapter(val context: Context) : BaseAdapter() {
        override fun getCount() = videos.size
        override fun getItem(position: Int) = videos[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: View.inflate(context, R.layout.item_video, null)
            val video = videos[position]
            RemoteThumbs.load(video.thumbnail, v.findViewById<ImageView>(R.id.vidThumb))
            v.findViewById<TextView>(R.id.vidTitle).text = video.title
            v.findViewById<TextView>(R.id.vidDate).text = shortDate(video.published)
            val dl = v.findViewById<Button>(R.id.vidDl)
            val done = video.id.lowercase() in existing
            val queued = video.id in started
            dl.text = when {
                done -> "✔"
                queued -> "…"
                else -> getString(R.string.yt_dl)
            }
            dl.isEnabled = !done && !queued
            dl.setOnClickListener { download(video) }
            return v
        }
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_NAME = "name"
        const val EXTRA_AVATAR = "avatar"
    }
}
