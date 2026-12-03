package pl.iptv.tv.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.StubeLinks

/**
 * (7.39) STube → „Dla Ciebie” → „Moje linki”: okno „+ Dodaj link YouTube” (pole tekstowe + „Wklej” ze schowka) oraz propozycja
 * zapisu adresu przesłanego z telefonu ([offer]). Adres jest rozpoznawany ([StubeLinks.classify]), a tytuł i miniatura źródła
 * pobierane w tle ([StubeLinks.add]); błąd / nieobsługiwany adres – komunikat, bez zapisu.
 */
object StubeLinksUi {
    const val TITLE = "Dodaj link YouTube"
    const val HINT = "youtube.com/@kanał, playlist?list=PL… (także prywatna) albo watch?v=…&list=RD…"
    const val BAD_LINK = "To nie jest adres kanału, playlisty ani składanki YouTube"
    const val PRIVATE_TITLE = "Prywatna playlista"
    const val PRIVATE_TEXT = "Ta lista jest prywatna albo dostępna tylko po zalogowaniu. Połącz konto YouTube, które ma do niej dostęp (właściciel listy albo osoba, której ją udostępniono) – STube wczyta ją przez połączoną sesję."
    const val PRIVATE_CONNECT = "Połącz konto"

    /** Okno dodawania / propozycji na ekranie (jedno naraz). */
    @Volatile var shown = false; private set

    private fun toast(a: Activity, s: String) = I18n.makeToast(a, s, Toast.LENGTH_LONG).show()

    private fun clipboard(c: Context): String? =
        runCatching { (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(c)?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Okno z polem adresu; „Wklej” – adres ze schowka od razu do zapisu. [onAdded] – po zapisaniu źródła. */
    fun add(a: Activity, initial: String = "", onAdded: () -> Unit = {}) {
        shown = true
        Dialogs.input(a, TITLE, initial, HINT, neutral = "Wklej" to {
            shown = false
            val t = clipboard(a)
            if (t == null) toast(a, "Schowek jest pusty") else save(a, t, onAdded)
        }, onCancel = { shown = false }) { v -> shown = false; if (v.isNotBlank()) save(a, v, onAdded) }
    }

    /** Rozpoznanie i zapis adresu [text] (tytuł i miniatura pobierane w tle). */
    fun save(a: Activity, text: String, onAdded: () -> Unit = {}) {
        val p = StubeLinks.classify(text)
        if (p == null) { toast(a, BAD_LINK); return }
        store(a, p, onAdded)
    }

    private fun store(a: Activity, p: StubeLinks.Parsed, onAdded: () -> Unit) {
        I18n.makeToast(a, "Sprawdzanie linku…", Toast.LENGTH_SHORT).show()
        (a as? LifecycleOwner)?.lifecycleScope?.launch {
            runCatching { StubeLinks.add(p) }
                .onSuccess { l -> toast(a, "✔ Zapisano w „Moje linki”: ${l.title} (${l.kindLabel})"); if (!a.isFinishing) onAdded() }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // (Po 7.40) prywatna playlista bez połączonej sesji (albo sesja wygasła): propozycja połączenia konta i ponowienie
                    val needSession = p.kind != StubeLinks.KIND_CHANNEL && (e as? pl.iptv.tv.data.YtException)?.http == 401
                    if (needSession && !a.isFinishing) askSession(a, p, onAdded)
                    else toast(a, "Nie udało się dodać linku: ${e.message ?: "błąd sieci"}")
                }
        }
    }

    private fun askSession(a: Activity, p: StubeLinks.Parsed, onAdded: () -> Unit) {
        shown = true
        Ui.dialog(a).setTitle(PRIVATE_TITLE).setMessage(PRIVATE_TEXT)
            .setPositiveButton(PRIVATE_CONNECT) { _, _ -> shown = false; YtSessionUi.connect(a) { ok -> if (ok && !a.isFinishing) store(a, p, onAdded) } }
            .setNegativeButton("Anuluj") { _, _ -> shown = false }
            .setOnCancelListener { shown = false }.show()
    }

    /** Adres przesłany z telefonu: pytanie o zapis w „Moje linki” (bez okna, gdy to źródło już jest zapisane – tylko informacja). */
    fun offer(a: Activity, p: StubeLinks.Parsed, onAdded: () -> Unit = {}) {
        StubeLinks.find(p)?.let { toast(a, "Link z telefonu jest już w „Moje linki”: ${it.title}"); return }
        shown = true
        val kind = when (p.kind) { StubeLinks.KIND_CHANNEL -> "kanału"; StubeLinks.KIND_MIX -> "składanki Mix"; else -> "playlisty" }
        Ui.dialog(a).setTitle("Link z telefonu").setMessage("Otrzymano adres $kind YouTube. Zapisać go w STube → „Dla Ciebie” → „Moje linki”?")
            .setPositiveButton("Zapisz") { _, _ -> shown = false; store(a, p, onAdded) }
            .setNegativeButton("Pomiń") { _, _ -> shown = false }
            .setOnCancelListener { shown = false }.show()
    }
}
