package fr.perso.redgifsdl

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher

/**
 * Écran du code d'accès.
 * - Pas encore de code : choix du code (saisi deux fois).
 * - Sinon : saisie du code ; au 3e échec, l'appli efface toutes ses données (Lock.wipe).
 * Retour arrière = fermer l'appli (impossible de contourner l'écran).
 */
class LockActivity : Activity() {

    private lateinit var title: TextView
    private lateinit var message: TextView
    private lateinit var input: EditText
    /** Création du code : première saisie, en attente de confirmation. */
    private var firstEntry: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy()
        setContentView(R.layout.activity_lock)
        findViewById<View>(R.id.root).applySystemBarInsets()
        title = findViewById(R.id.lockTitle)
        message = findViewById(R.id.lockMessage)
        input = findViewById(R.id.lockInput)
        findViewById<Button>(R.id.lockButton).setOnClickListener { submit() }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) {
                submit(); true
            } else false
        }
        // Retour (bouton ou geste) : on ferme l'appli plutôt que de contourner le code
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { finishAffinity() }
        }
        render()
    }

    private fun render() {
        if (!Lock.isSet(this)) {
            title.setText(if (firstEntry == null) R.string.lock_create else R.string.lock_confirm)
            message.text = getString(R.string.lock_create_help, Lock.MIN_LENGTH, Lock.MAX_ATTEMPTS)
        } else {
            title.setText(R.string.lock_enter)
            val left = Lock.attemptsLeft(this)
            message.text = if (left < Lock.MAX_ATTEMPTS) {
                getString(R.string.lock_attempts_left, left)
            } else {
                ""
            }
        }
    }

    private fun submit() {
        val code = input.text.toString()
        input.setText("")
        if (!Lock.isSet(this)) {
            when {
                code.length < Lock.MIN_LENGTH -> toast(getString(R.string.lock_too_short, Lock.MIN_LENGTH))
                firstEntry == null -> firstEntry = code
                firstEntry != code -> {
                    firstEntry = null
                    toast(getString(R.string.lock_mismatch))
                }
                else -> {
                    Lock.setCode(this, code)
                    toast(getString(R.string.lock_created))
                    finish()
                    return
                }
            }
            render()
            return
        }
        if (code.isEmpty()) return
        if (Lock.verify(this, code)) {
            finish()
            if (Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
            return
        }
        if (Lock.attemptsLeft(this) <= 0) {
            toast(getString(R.string.lock_wiped))
            Lock.wipe(applicationContext) // ferme l'appli
            finishAffinity()
            return
        }
        render()
        toast(getString(R.string.lock_wrong))
    }

    @Deprecated("Android 12 et moins ; à partir de 13 : OnBackInvokedDispatcher (voir onCreate)")
    @Suppress("GestureBackNavigation")
    override fun onBackPressed() {
        finishAffinity()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
