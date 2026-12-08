package pl.iptv.tv.ui

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.remote.RemoteServer

/**
 * (7.40) Wspólne elementy okien, które każą wejść na stronę urządzenia (`http://IP:port` – kod QR): stan serwera strony
 * sprawdzony od środka ([statusNote] – działa / przyczyna, dla której nie działa) oraz informacja o braku zgody na odbieranie
 * list i playlist z odnośnikiem prosto do tego ustawienia ([consentNote] → Ustawienia → Listy → „Odbieraj listy z innych urządzeń”).
 */
object RemoteAccessUi {
    const val NO_CONSENT = "Odbieranie list i playlist z innych urządzeń jest wyłączone – strona się otworzy, ale nie przyjmie listy ani playlisty."
    const val OPEN_SETTING = "Otwórz ustawienie: Odbieraj listy z innych urządzeń  ›"
    const val CHECKING = "Sprawdzam, czy strona urządzenia działa…"
    const val PAGE_OK = "✔ Strona urządzenia działa"
    const val PAGE_DOWN = "✖ Strona urządzenia nie działa"
    const val NET_HINT = "Telefon musi być w tej samej sieci Wi-Fi co to urządzenie (nie w sieci gościnnej; router nie może izolować urządzeń)."
    const val NO_NETWORK = "✖ Brak adresu w sieci lokalnej – połącz urządzenie z Wi-Fi albo kablem."
    const val TAG_CONSENT = "remote_consent"; const val TAG_LINK = "remote_consent_link"; const val TAG_STATUS = "remote_status"

    /** Zgoda na odbieranie list / playlist z innych urządzeń (Ustawienia → Listy). */
    val consent: Boolean get() = runCatching { Prefs.remoteOn }.getOrDefault(false)

    /**
     * Informacja o braku zgody + odnośnik do ustawienia; null – zgoda jest (nic do pokazania). [beforeOpen] – np. zamknięcie okna,
     * z którego odnośnik prowadzi do Ustawień.
     */
    fun consentNote(a: Activity, beforeOpen: () -> Unit = {}): View? {
        if (consent) return null
        val p = CardSheet.palette()
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; tag = TAG_CONSENT; setPadding(0, Ui.dp(10), 0, Ui.dp(4))
            addView(TextView(a).apply { text = "⚠ $NO_CONSENT"; textSize = 14f; setTextColor(p.text2); tag = "keepcolor" })
            addView(CardSheet.pill(a, OPEN_SETTING, p) { beforeOpen(); a.startActivity(SettingsActivity.receiveIntent(a)) }.apply { tag = TAG_LINK },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(8) })
        }
    }

    /**
     * Wiersz stanu strony: serwer uruchamiany, jeśli nie działa, i sprawdzany własnym połączeniem (w tle); wynik – adres, pod
     * którym odpowiada, albo przyczyna (zajęty port, brak sieci) i wskazówka o sieci Wi-Fi.
     */
    fun statusNote(a: Activity, path: String = ""): TextView {
        val p = CardSheet.palette()
        val tv = TextView(a).apply { text = CHECKING; textSize = 13f; setTextColor(p.text2); tag = "keepcolor $TAG_STATUS"; setPadding(0, Ui.dp(6), 0, 0) }
        val scope = (a as? LifecycleOwner)?.lifecycleScope
        if (scope == null) { tv.text = statusText(RemoteServer.start(a) && RemoteServer.running, path); return tv }
        scope.launch {
            val ok = withContext(Dispatchers.IO) { RemoteServer.start(a) && RemoteServer.selfCheck() }
            tv.text = statusText(ok, path)
        }
        return tv
    }

    /** Tekst stanu strony ([ok] – serwer odpowiada). */
    fun statusText(ok: Boolean, path: String = ""): String {
        val url = RemoteServer.pageUrl(path)
        return when {
            !ok -> PAGE_DOWN + RemoteServer.lastError.let { if (it.isBlank()) "" else " – $it" } + ". Zamknij i otwórz to okno ponownie albo uruchom aplikację od nowa."
            url == null -> NO_NETWORK
            else -> "$PAGE_OK: $url\n" + (RemoteServer.natHint() ?: NET_HINT)
        }
    }
}
