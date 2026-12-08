package pl.iptv.tv.ottbridge

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pl.iptv.tv.data.PlaylistScope
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.ottbridge.core.OttPluginRegistry
import pl.iptv.tv.ottbridge.core.OttProviderPlugin
import pl.iptv.tv.ottbridge.export.OttM3uExporter
import pl.iptv.tv.ottbridge.login.OttWebLoginScreen
import pl.iptv.tv.ui.I18n
import pl.iptv.tv.ui.MainActivity

/**
 * „Inteligentna” akcja portalu OTT (kafelek na Start, panel w Ustawieniach):
 *  - gdy lista `.m3u` portalu jest gotowa → ustaw ją jako aktywną i otwórz Live TV od razu na jego kategorii;
 *  - gdy nie ma listy, a portal nie wymaga logowania (np. wtyczka Demo / dostępne [OttProviderPlugin.guestChannels]) →
 *    zbuduj listę bez ekranu logowania i otwórz Live TV;
 *  - w pozostałych przypadkach → otwórz ekran logowania ([OttWebLoginScreen]); po zalogowaniu i utworzeniu listy ekran
 *    sam przejdzie do Live TV (EXTRA_OPEN_LIVE).
 *
 * ZERO REGRESJI: korzysta wyłącznie z istniejących dróg (przełączenie aktywnej listy, otwarcie [MainActivity] na kategorii).
 */
object OttLauncher {

    fun open(a: Activity, providerId: String) {
        val plugin = OttPluginRegistry.get(providerId)
        if (plugin == null) { I18n.makeToast(a, "Nieznany operator: $providerId", Toast.LENGTH_SHORT).show(); return }
        if (OttM3uExporter.file(a, providerId).exists()) { openLiveTv(a, plugin); return }
        if (plugin.isLoggedIn()) { buildThenLive(a, plugin); return }
        a.startActivity(OttWebLoginScreen.intent(a, providerId).putExtra(OttWebLoginScreen.EXTRA_OPEN_LIVE, true))
    }

    /** Buduje listę bez ekranu logowania (Demo / tryb gościa), potem otwiera Live TV. */
    private fun buildThenLive(a: Activity, plugin: OttProviderPlugin) {
        val owner = a as? androidx.lifecycle.LifecycleOwner ?: return
        owner.lifecycleScope.launch {
            val ok = runCatching { OttM3uExporter.export(a, plugin) }
                .onFailure { I18n.makeToast(a, I18n.ts("Nie udało się pobrać kanałów: ") + (it.message ?: ""), Toast.LENGTH_LONG).show() }.isSuccess
            if (ok) switchAndOpen(a, plugin)
        }
    }

    /** Ustawia listę portalu jako aktywną i otwiera Live TV na jego kategorii (własna korutyna). */
    fun openLiveTv(a: Activity, plugin: OttProviderPlugin) {
        val owner = a as? androidx.lifecycle.LifecycleOwner ?: return
        owner.lifecycleScope.launch { switchAndOpen(a, plugin) }
    }

    /** Jak [openLiveTv], ale wołane z już trwającej korutyny (np. ekran logowania tuż przed `finish()`). */
    suspend fun switchAndOpen(a: Activity, plugin: OttProviderPlugin) {
        val app = a.applicationContext
        val playlist = OttM3uExporter.setEnabled(app, plugin, true) ?: OttM3uExporter.playlistFor(app, plugin.providerId)
        if (playlist == null) { I18n.makeToast(a, "Lista portalu nie jest gotowa", Toast.LENGTH_SHORT).show(); return }
        if (Prefs.activePlaylist != playlist.id)
            runCatching { Repository.switchPlaylist(playlist.id, choose = { _, _ -> PlaylistScope.LIVE }) }
                .onFailure { I18n.makeToast(a, I18n.ts("Nie udało się wczytać listy: ") + (it.message ?: ""), Toast.LENGTH_LONG).show(); return }
        if (a.isFinishing) return
        a.startActivity(Intent(a, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_GROUP, plugin.displayName)
            .putExtra(MainActivity.EXTRA_FROM_DASHBOARD, true)
            .putExtra(MainActivity.EXTRA_SKIP_START, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}
