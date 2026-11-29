package pl.iptv.tv.ui

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.PlaylistErrors
import pl.iptv.tv.data.PlaylistScope
import pl.iptv.tv.data.Repository
import kotlin.coroutines.resume

/**
 * Wspólne elementy wczytywania list w kreatorze, Ustawieniach i module VOD: okno wyboru zakresu (tylko dla źródeł z Live TV i VOD
 * jednocześnie), opis wyniku, okno błędu z „Spróbuj ponownie” i dociąganie VOD. Okna z palety bieżącego motywu
 * ([Dialogs.choiceCards] / [Ui.dialog]) – pilot i dotyk.
 */
object PlaylistLoadUi {
    const val CHOICE_TITLE = "Lista zawiera Live TV i VOD – co wczytać?"
    const val LIVE_FIRST = "Najpierw Live TV (VOD później)"
    const val LIVE_ONLY = "Tylko Live TV"
    const val VOD_ONLY = "Tylko VOD (Filmy i Seriale)"
    const val EVERYTHING = "Wszystko naraz (Live TV + VOD)"
    const val FETCH_VOD = "Dociągnij VOD dla tej listy"
    const val RETRY = "Spróbuj ponownie"
    const val VOD_PENDING_NOTE = "VOD tej listy nie jest jeszcze wczytane."
    val SCOPES = listOf(PlaylistScope.LIVE, PlaylistScope.LIVE, PlaylistScope.VOD, PlaylistScope.ALL)

    /** Ostatnio pokazane okno wyboru (testy). */
    @Volatile var lastChoice: android.app.Dialog? = null

    /** Pytanie o zakres (wywoływane z wątku wczytywania): wybór albo null, gdy okno zamknięto bez wyboru. */
    suspend fun chooseScope(a: Activity, live: Int, vod: Int): PlaylistScope? = withContext(Dispatchers.Main) {
        if (a.isFinishing || a.isDestroyed) return@withContext null
        suspendCancellableCoroutine { cont ->
            var picked: PlaylistScope? = null
            var d: android.app.Dialog? = null
            d = Dialogs.choiceCards(a, CHOICE_TITLE, listOf(LIVE_FIRST, LIVE_ONLY, VOD_ONLY, EVERYTHING), -1,
                listOf("Zalecane dla ogromnych list – telewizja działa po kilku sekundach, VOD dociągniesz jednym przyciskiem.",
                    "Same kanały telewizyjne ($live), bez filmów i seriali.",
                    "Sama biblioteka filmów i seriali ($vod), bez kanałów na żywo.",
                    "Obie sekcje w jednym przebiegu – najdłużej i najwięcej pamięci."),
                onDismiss = { if (cont.isActive) cont.resume(picked) }) { i -> picked = SCOPES[i]; d?.dismiss() }
            lastChoice = d
            cont.invokeOnCancellation { runCatching { d?.dismiss() } }
        }
    }

    /** Opis wyniku po wczytaniu (liczby z bieżącej listy). */
    fun summary(): String {
        val live = Repository.channels.size
        val vod = (Repository.allChannels.count { !it.hidden } - live).coerceAtLeast(0)
        return "✔ Wczytano $live kanałów TV" + (if (vod > 0) ", $vod pozycji VOD" else "") + "." +
            (if (Repository.vodPending()) " VOD można dociągnąć później." else "")
    }

    /** Okno błędu z konkretną przyczyną i ponowieniem. */
    fun error(a: Activity, t: Throwable, retry: () -> Unit) {
        if (a.isFinishing || a.isDestroyed || t is pl.iptv.tv.data.PlaylistCancelledException) return
        runCatching {
            Ui.dialog(a).setTitle("Nie udało się wczytać listy").setMessage("Przyczyna: " + PlaylistErrors.describe(t))
                .setPositiveButton(RETRY) { _, _ -> retry() }.setNegativeButton("Anuluj", null).show()
        }
    }

    /**
     * „Dociągnij VOD dla tej listy”: postęp w [status], zawsze kończy się [done] (true – dodano pozycje) – błąd, brak pamięci i
     * anulowanie też zamykają stan ładowania.
     */
    fun fetchVod(a: ComponentActivity, status: (String) -> Unit, done: (Boolean) -> Unit) {
        if (busy) return
        busy = true
        status("Dociąganie VOD…")
        a.lifecycleScope.launch {
            var ok = false
            try {
                val n = Repository.loadVodPart(status)
                ok = true
                status(if (n > 0) "✔ Dodano $n pozycji VOD." else "Ta lista nie zawiera dodatkowych pozycji VOD.")
            } catch (e: CancellationException) { throw e }
            catch (t: Throwable) {
                status("✖ Błąd: " + PlaylistErrors.describe(t))
                error(a, t) { fetchVod(a, status, done) }
            } finally { busy = false }
            done(ok)
        }
    }

    /** Trwa dociąganie VOD (blokada podwójnego kliknięcia). */
    @Volatile var busy = false; private set
}
