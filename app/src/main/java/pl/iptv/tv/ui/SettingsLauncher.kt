package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/**
 * (po 7.46) Otwieranie ekranów ustawień systemu ze sprawdzeniem, czy ekran naprawdę się pokazał.
 *
 * Na części telewizorów (Google TV) akcja ustawień – np. „Dźwięk” (`ACTION_SOUND_SETTINGS`) – jest zgłaszana przez system
 * jako dostępna, ale wskazany ekran nic nie pokazuje albo od razu się zamyka. Aplikacja zostawała wtedy w stanie
 * „przejścia donikąd” (pulpit bez kursora). Teraz: jeśli po [CHECK_MS] ekran aplikacji nadal jest na wierzchu z fokusem
 * okna, otwierana jest następna akcja z listy, a na końcu ogólne ustawienia systemu.
 */
object SettingsLauncher {
    const val CHECK_MS = 1_500L
    const val NO_SCREEN = "Brak ustawień systemu"

    /** Sprawdzanie po starcie (Robolectric – wył.: uruchomione ekrany nie zmieniają tam stanu). */
    var checkForTest: Boolean? = null
    private val check: Boolean get() = checkForTest ?: (android.os.Build.FINGERPRINT != "robolectric")
    /** Akcje, które nie otworzyły ekranu i zostały pominięte (testy). */
    val skipped = ArrayList<String>()
    @Volatile var lastAction: String? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Dla „Dźwięku”: panel głośności (Android 10+) zanim ogólne ustawienia. */
    const val ACTION_VOLUME_PANEL = "android.settings.panel.action.VOLUME"

    fun candidates(a: Activity, actions: List<String>): List<String> =
        (actions + Settings.ACTION_SETTINGS).distinct().filter { act ->
            runCatching { Intent(act).resolveActivity(a.packageManager) != null }.getOrDefault(false)
        }

    /** Otwiera pierwszą działającą akcję; [onOpened] – akcja, która się otworzyła (od razu, potem ewentualnie kolejna). */
    fun open(a: Activity, actions: List<String>, onOpened: (String) -> Unit = {}): Boolean {
        val list = candidates(a, actions)
        if (list.isEmpty()) { I18n.makeToast(a, NO_SCREEN, android.widget.Toast.LENGTH_SHORT).show(); return false }
        return tryAt(a, list, 0, onOpened)
    }

    private fun tryAt(a: Activity, list: List<String>, i: Int, onOpened: (String) -> Unit): Boolean {
        for (k in i until list.size) {
            val act = list[k]
            if (!runCatching { a.startActivity(Intent(act)) }.isSuccess) { skipped += act; continue }
            lastAction = act; onOpened(act)
            if (check && k < list.size - 1) main.postDelayed({
                val owner = a as? LifecycleOwner
                val stillHere = !a.isFinishing && !a.isDestroyed && a.hasWindowFocus() &&
                    owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
                if (stillHere) { skipped += act; tryAt(a, list, k + 1, onOpened) }
            }, CHECK_MS)
            return true
        }
        I18n.makeToast(a, NO_SCREEN, android.widget.Toast.LENGTH_SHORT).show()
        return false
    }
}
