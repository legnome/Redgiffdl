package fr.perso.redgifsdl

import android.app.Application

/** Application : verrouillage par code (voir Lock) et navigateur invisible (voir WebSniffer). */
class AnyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Lock.install(this)
        WebSniffer.app = this
    }
}
