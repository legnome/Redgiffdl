package fr.perso.redgifsdl

import android.app.Application

/** Application : installe le verrouillage par code (voir Lock). */
class AnyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Lock.install(this)
    }
}
