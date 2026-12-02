package pl.iptv.tv.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONObject
import pl.iptv.tv.data.Prefs

/**
 * (7.40) Powrót po aktualizacji: ekran, z którego ruszyła aktualizacja, zapisywany tuż przed instalacją (proces ginie przy
 * podmianie pakietu) i otwierany ponownie po starcie nowej wersji. Zapis jest ważny tylko dla nowszej wersji niż ta, która go
 * zrobiła, i tylko przez [MAX_AGE_MS] – nieudana albo anulowana instalacja nie przenosi użytkownika nigdzie przy następnym starcie.
 */
object UpdateResume {
    const val MAX_AGE_MS = 15 * 60_000L
    /** Po aktualizacji aplikację otwiera jeden z kilku mechanizmów (odbiornik, HOME w trybie launchera, alarm) – tylko pierwszy w tym czasie. */
    const val GUARD_MS = 30_000L

    /** Ekran (nazwa klasy) i jego intencja (dodatki proste: napisy, liczby, flagi). */
    data class Point(val cls: String, val intentUri: String) {
        val screen: String get() = cls.substringAfterLast('.')
        /** Dodatki zapisanej intencji (puste, gdy nie da się ich odczytać). */
        fun extras(): Bundle = runCatching { Intent.parseUri(intentUri, Intent.URI_INTENT_SCHEME).extras }.getOrNull() ?: Bundle()
    }

    /** Ekrany menu odtwarzane wprost z zapisanej intencji (odtwarzacze i pulpit mają własną obsługę w MainActivity). */
    val PLAIN_SCREENS = setOf(
        "SettingsActivity", "STubeActivity", "StremioActivity", "StremioDetailActivity", "GuideActivity", "GuideListActivity",
        "EpgSearchActivity", "SearchActivity", "EditorActivity", "AppLibraryActivity", "VodSearchActivity", "StremioSearchActivity",
        "StremioAddonsActivity", "StremioTasteActivity", "STubeSearchActivity", "StubePlaylistCreatorActivity",
    )

    @Volatile private var captured: Point? = null
    @Volatile private var launchingAt = -GUARD_MS

    /** Zapamiętuje ekran na wierzchu w chwili rozpoczęcia aktualizacji (jeszcze bez zapisu na dysk). */
    fun capture(a: Activity?) {
        captured = a?.let { Point(it.javaClass.name, runCatching { Intent(it.intent).toUri(Intent.URI_INTENT_SCHEME) }.getOrDefault("")) }
    }

    val capturedPoint: Point? get() = captured

    /** Tuż przed instalacją: zapis na dysk (wersja, czas, ekran). Bez zapamiętanego ekranu – nic. */
    fun arm(c: Context) {
        val p = captured ?: return
        Prefs.updateResume = JSONObject().put("cls", p.cls).put("intent", p.intentUri)
            .put("from", runCatching { Updater.currentCode(c) }.getOrDefault(0L)).put("at", System.currentTimeMillis()).toString()
    }

    fun disarm() { if (Prefs.updateResume.isNotEmpty()) Prefs.updateResume = "" }

    /** Zapis czekający na nową wersję; nieważny (ta sama wersja, za stary, uszkodzony) jest usuwany. */
    fun pending(c: Context): Point? {
        val raw = Prefs.updateResume
        if (raw.isEmpty()) return null
        val p = runCatching {
            val o = JSONObject(raw)
            val age = System.currentTimeMillis() - o.getLong("at")
            if (Updater.currentCode(c) > o.getLong("from") && age in 0..MAX_AGE_MS) Point(o.getString("cls"), o.optString("intent")) else null
        }.getOrNull()
        if (p == null) disarm()
        return p
    }

    /** Odczyt z usunięciem – powrót wykonuje się raz. */
    fun take(c: Context): Point? = pending(c).also { disarm() }

    /** Czy ten mechanizm ma otworzyć aplikację po aktualizacji (pierwszy w [GUARD_MS]); kolejne tylko ustępują. */
    fun claimLaunch(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - launchingAt < GUARD_MS) return false
        launchingAt = now
        return true
    }

    /** Aplikacja właśnie wraca po aktualizacji (inny mechanizm już ją otworzył). */
    val launchingNow: Boolean get() = SystemClock.elapsedRealtime() - launchingAt < GUARD_MS
    /** Chwila (czas od rozruchu), w której aplikację otwarto po aktualizacji. */
    val launchedAt: Long get() = launchingAt

    /** Intencja ekranu menu z zapisu: tylko klasy tej aplikacji z listy [PLAIN_SCREENS], same dodatki (bez flag i danych). */
    fun intentFor(c: Context, p: Point): Intent? {
        if (p.screen !in PLAIN_SCREENS) return null
        val cls = runCatching { Class.forName(p.cls) }.getOrNull()?.takeIf { Activity::class.java.isAssignableFrom(it) && it.name.startsWith("pl.iptv.tv.") } ?: return null
        return Intent(c, cls).putExtras(p.extras())
    }

    fun resetForTest() { captured = null; launchingAt = -GUARD_MS }
}
