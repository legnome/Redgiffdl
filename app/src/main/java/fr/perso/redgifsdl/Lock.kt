package fr.perso.redgifsdl

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Code d'accès de l'appli.
 * - 1er lancement : choix du code ; ensuite, code demandé à chaque ouverture / retour dans l'appli.
 * - Code jamais stocké en clair : empreinte PBKDF2-HMAC-SHA256 salée.
 * - 3 échecs d'affilée (compteur conservé même si l'appli est fermée) : effacement de toutes les
 *   données de l'appli (bibliothèque, collections, réglages, cache, code compris).
 */
object Lock {

    const val MAX_ATTEMPTS = 3
    const val MIN_LENGTH = 4
    private const val PREFS = "lock"
    private const val ITERATIONS = 20_000

    /** Déverrouillé pour cette session (remis à false quand l'appli passe en arrière-plan). */
    @Volatile
    var unlocked = false
        private set

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isSet(c: Context) = prefs(c).contains("hash")

    fun failures(c: Context) = prefs(c).getInt("fails", 0)

    fun attemptsLeft(c: Context) = MAX_ATTEMPTS - failures(c)

    fun setCode(c: Context, code: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs(c).edit()
            .putString("salt", hex(salt))
            .putString("hash", hex(hash(code, salt)))
            .putInt("fails", 0)
            .commit()
        unlocked = true
    }

    /** @return true si le code est bon (et remet le compteur à zéro), false sinon (et compte l'échec). */
    fun verify(c: Context, code: String): Boolean {
        val p = prefs(c)
        val salt = unhex(p.getString("salt", null) ?: return false)
        val ok = hex(hash(code, salt)) == p.getString("hash", null)
        if (ok) {
            p.edit().putInt("fails", 0).commit()
            unlocked = true
        } else {
            p.edit().putInt("fails", failures(c) + 1).commit()
        }
        return ok
    }

    fun lock() {
        unlocked = false
    }

    /**
     * Efface toutes les données de l'appli. Utilise la fonction d'Android prévue pour ça
     * (équivalent de "Effacer les données" dans les paramètres ; l'appli est fermée au passage).
     * Les copies faites dans la Galerie (Films/anyDL) ne sont pas dans l'appli : elles restent.
     */
    fun wipe(c: Context) {
        runCatching { c.stopService(Intent(c, DownloadService::class.java)) }
        val ok = runCatching { c.getSystemService(ActivityManager::class.java).clearApplicationUserData() }.getOrDefault(false)
        if (!ok) {
            // Secours : effacement manuel
            c.filesDir.deleteRecursively()
            c.cacheDir.deleteRecursively()
            c.getExternalFilesDir(null)?.deleteRecursively()
            listOf(PREFS, "app").forEach { c.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            unlocked = false
        }
    }

    /**
     * À appeler dans onResume des écrans de l'appli : si verrouillé, masque l'écran et ouvre la saisie du code.
     * @return true si l'écran est verrouillé (l'appelant ne doit rien démarrer, ex. la lecture).
     */
    fun guard(activity: Activity): Boolean {
        val decor = activity.window.decorView
        if (unlocked) {
            decor.alpha = 1f
            return false
        }
        decor.alpha = 0f // rien de visible derrière l'écran de code
        activity.startActivity(
            Intent(activity, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        )
        return true
    }

    /** Suit les écrans ouverts : quand plus aucun n'est visible (appli quittée), l'appli se reverrouille. */
    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(a: Activity) {
                started++
            }

            override fun onActivityStopped(a: Activity) {
                started--
                if (started <= 0 && !a.isChangingConfigurations) lock()
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    private fun hash(code: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(code.toCharArray(), salt, ITERATIONS, 256)).encoded

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
