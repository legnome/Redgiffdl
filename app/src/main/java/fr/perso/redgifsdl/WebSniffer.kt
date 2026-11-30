package fr.perso.redgifsdl

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONTokener
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Navigateur invisible pour les pages dont la vidéo n'est pas dans le HTML d'origine (lecteur chargé par
 * JavaScript) : la page est chargée comme dans un vrai navigateur, la lecture est lancée en sourdine, puis
 * on récupère (1) le HTML APRÈS exécution du JavaScript et (2) toutes les adresses que la page a demandées
 * (.mp4, .m3u8…). À appeler depuis un thread d'arrière-plan.
 */
object WebSniffer {

    @Volatile
    var app: Application? = null

    /** [url] : adresse où le navigateur a fini (après redirections JavaScript), null si inconnue. */
    class Page(val html: String, val urls: List<String>, val url: String? = null)

    private const val PLAY_JS = """(function(){
        try{document.querySelectorAll('video').forEach(function(v){v.muted=true;if(v.play){var p=v.play();if(p&&p.catch)p.catch(function(){});}});
        var b=document.querySelector('.vjs-big-play-button,.jw-icon-display,.plyr__control--overlaid,.fp-play,.mejs__overlay-button,[class*=big-play],[class*=play-button],[aria-label=Play]');
        if(b)b.click();}catch(e){}
    })()"""

    /** @return la page après JavaScript, ou null si le navigateur est indisponible. */
    fun load(url: String, waitMs: Long = 8000): Page? {
        val application = app ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null // ne jamais bloquer l'écran
        val main = Handler(Looper.getMainLooper())
        val done = CountDownLatch(1)
        val urls = Collections.synchronizedList(ArrayList<String>())
        val html = arrayOfNulls<String>(1)
        val finalUrl = arrayOfNulls<String>(1)
        val scheduled = AtomicBoolean(false)
        var web: WebView? = null
        main.post {
            try {
                val w = WebView(application)
                web = w
                w.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = Http.DESKTOP_UA
                    blockNetworkImage = true // inutile ici : économise du débit
                }
                CookieManager.getInstance().setAcceptCookie(true)
                w.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        urls += request.url.toString()
                        return null
                    }

                    override fun onPageFinished(view: WebView, finished: String) {
                        if (!scheduled.compareAndSet(false, true)) return
                        // Laisse le lecteur s'initialiser, tente la lecture, puis lit la page rendue
                        main.postDelayed({ view.evaluateJavascript(PLAY_JS, null) }, 1500)
                        main.postDelayed({
                            finalUrl[0] = view.url
                            view.evaluateJavascript("(function(){return document.documentElement.outerHTML})()") { r ->
                                html[0] = runCatching { JSONTokener(r).nextValue() as? String }.getOrNull()
                                done.countDown()
                            }
                        }, waitMs)
                    }
                }
                w.loadUrl(url)
            } catch (e: Exception) {
                done.countDown()
            }
        }
        done.await(waitMs + 12_000, TimeUnit.MILLISECONDS)
        main.post {
            runCatching { web?.stopLoading() }
            runCatching { web?.destroy() }
        }
        val seen = synchronized(urls) { urls.toList() }
        return if (html[0] == null && seen.isEmpty()) null else Page(html[0] ?: "", seen, finalUrl[0]?.takeIf { it.startsWith("http") })
    }
}
