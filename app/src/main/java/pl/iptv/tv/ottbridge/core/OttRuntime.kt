package pl.iptv.tv.ottbridge.core

import android.content.Context

/**
 * Kontekst aplikacji dla modułu OTT (magazyn sesji z poziomu wtyczki, która nie dostaje [Context]). Ustawiany raz przy
 * starcie ([pl.iptv.tv.data.Repository.init]); wtyczki i [pl.iptv.tv.ottbridge.resolver.OttPlaybackInterceptor] używają go,
 * gdy nie mają pod ręką [Context]. Nie trzyma niczego poza kontekstem aplikacji.
 */
object OttRuntime {
    @Volatile private var app: Context? = null

    fun init(c: Context) { app = c.applicationContext }

    fun appContext(): Context? = app

    /** Magazyn sesji (null, gdy kontekstu jeszcze nie ustawiono – np. w testach bez [init]). */
    fun vaultOrNull(): OttSessionVault? = app?.let { OttSessionVault.get(it) }

    fun resetForTest() { app = null }
}
