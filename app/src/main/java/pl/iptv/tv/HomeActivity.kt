package pl.iptv.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.ui.MainActivity

/**
 * Ekran główny systemu (tryb launchera). Niewidoczny – przekazuje do [MainActivity].
 * Pierwsze wywołanie po włączeniu urządzenia wykonuje akcję startową (także gdy system zabił proces i HOME
 * uruchamia go od nowa – rozpoznawane po numerze rozruchu, nie po stanie procesu), kolejne HOME tylko przywracają listę kanałów.
 */
class HomeActivity : Activity() {
    companion object {
        /** (v2) Ochrona przed pętlą HOME: powtórzenie w tym czasie – bez nowego startu; seria wywołań – zwykła lista kanałów. */
        const val REPEAT_MS = 600L
        const val STORM_MS = 10_000L
        const val STORM_COUNT = 6
        const val RETRY_MS = 1_500L
        /**
         * (7.40) Tuż po włączeniu urządzenia system potrafi wywołać ekran główny drugi raz (koniec animacji startu, odblokowanie
         * użytkownika, ustawienia producenta). Drugie HOME w tym czasie bez żadnego naciśnięcia pilota w aplikacji to nie
         * użytkownik – nie zamyka ekranu otwartego przez akcję startową (dawniej kanał / STube znikał, zostawał pulpit).
         */
        const val BOOT_GRACE_MS = 8_000L
        @Volatile var firstForwardAt = -BOOT_GRACE_MS * 10
        /** Wywołania HOME uznane za powtórzenie systemu po starcie (testy). */
        var bootRepeats = 0
        /** (po 7.46) Ostatni kanał otwarty dwoma szybkimi HOME (testy). */
        var doubleOpens = 0
        @Volatile var lastForwardAt = -REPEAT_MS * 10
        /** Ochrona włączona (Robolectric – wył., testy wywołują HOME seriami; [guardForTest] włącza). */
        var guardForTest: Boolean? = null
        val guard: Boolean get() = guardForTest ?: (android.os.Build.FINGERPRINT != "robolectric")
        val recentForwards = ArrayDeque<Long>()
        fun resetForTest() { lastForwardAt = -REPEAT_MS * 10; recentForwards.clear(); guardForTest = null; firstForwardAt = -BOOT_GRACE_MS * 10; bootRepeats = 0; doubleOpens = 0 }
        /** Identyfikator bieżącego rozruchu: licznik rozruchów systemu albo (starsze systemy) minuta włączenia urządzenia. */
        fun bootId(c: Context): String {
            val n = runCatching { android.provider.Settings.Global.getInt(c.contentResolver, android.provider.Settings.Global.BOOT_COUNT) }.getOrNull()
            return if (n != null) "c$n" else "t" + (System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) / 60_000
        }

        /** Czy to pierwsze wejście na ekran główny od włączenia urządzenia (i zapamiętanie go). */
        fun firstSinceBoot(c: Context): Boolean {
            val id = bootId(c)
            if (Prefs.homeBootId == id) return false
            Prefs.homeBootId = id
            return true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); forward() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); forward() }

    /**
     * (po 7.46) Ten ekran jest niewidoczny i zawsze kończy się od razu. Gdyby jednak został na wierzchu (szybkie podwójne HOME –
     * system potrafi wznowić kończony ekran), przechwytywałby klawisze pilota: pulpit pod nim był widoczny (zegar chodził), ale
     * kursor nie reagował, a po uśpieniu urządzenia wracał ten sam stan. Teraz każde wznowienie i każdy klawisz go zamyka.
     */
    override fun onResume() { super.onResume(); if (!isFinishing) { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) } }
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean { if (!isFinishing) finish(); return false }

    private fun forward() {
        // (v2) seria HOME / ponownych startów (szybkie naciśnięcia, launcher systemu wołający ekran główny w pętli): powtórzenie
        // w [REPEAT_MS] – sam powrót (ekran już się otwiera), od [STORM_COUNT] wywołań w [STORM_MS] – zawsze zwykła lista kanałów
        // bez pulpitu i akcji startowej (żadnej pętli przeładowań)
        val now = android.os.SystemClock.elapsedRealtime()
        // (po 7.46) dwa szybkie HOME (≤ 1,5 s) – ostatni kanał Live TV (niżej, po obsłudze powrotu po aktualizacji); takie
        // drugie naciśnięcie nie jest „powtórzeniem” do pominięcia
        val dbl = runCatching { Prefs.init(this); pl.iptv.tv.ui.HomeAgain.peekDouble(now) && pl.iptv.tv.ui.HomeAgain.lastChannelIntent(this) != null }.getOrDefault(false)
        if (!dbl && guard && now - lastForwardAt < REPEAT_MS) { lastForwardAt = now; finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0); return }
        recentForwards.addLast(now); while (recentForwards.isNotEmpty() && now - recentForwards.first() > STORM_MS) recentForwards.removeFirst()
        lastForwardAt = now
        val storm = guard && recentForwards.size >= STORM_COUNT
        val booted = !storm && runCatching { Prefs.init(this); firstSinceBoot(this) }.getOrDefault(false)
        // (po 7.45) pierwsze HOME po wybudzeniu z uśpienia = jak po rozruchu (akcja startowa zamiast pulpitu)
        val woke = !storm && !booted && runCatching { WakeStart.take(this) }.getOrDefault(false)
        if (woke) MainActivity.rearmStart()
        val first = booted || woke
        if (storm) runCatching { Prefs.init(this) }
        runCatching { pl.iptv.tv.ui.X25Theme.refreshLauncher(this) }
        fun leave() { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
        // (7.40) po aktualizacji z ekranu postępu: system sam otwiera ekran główny (tryb launchera) – zamiast pulpitu powrót na
        // ekran sprzed aktualizacji; gdy aplikację otwiera już odbiornik aktualizacji – nic więcej (bez zamykania tego ekranu)
        val U = pl.iptv.tv.update.UpdateResume
        if (runCatching { U.pending(this) }.getOrNull() != null) {
            if (U.claimLaunch()) runCatching { startActivity(pl.iptv.tv.update.UpdatedReceiver.launchIntent(this)) }
            leave(); return
        }
        if (U.launchingNow && now - U.launchedAt < BOOT_GRACE_MS && pl.iptv.tv.ui.MainActivity.alive && IptvApp.lastUserInputAt < U.launchedAt) { leave(); return }
        val bootRepeat = guard && now - firstForwardAt < BOOT_GRACE_MS && IptvApp.lastUserInputAt < firstForwardAt
        if (dbl && !first && !storm && !bootRepeat && runCatching { pl.iptv.tv.ui.HomeAgain.openLastChannel(this) }.getOrDefault(false)) { doubleOpens++; pl.iptv.tv.ui.HomeAgain.clearPress(); leave(); return }
        if (first) firstForwardAt = now
        else if (guard && !storm && now - firstForwardAt < BOOT_GRACE_MS && IptvApp.lastUserInputAt < firstForwardAt && pl.iptv.tv.ui.MainActivity.alive) {
            bootRepeats++; leave(); return
        }
        // HOME z rozruchu / wybudzenia (system) nie jest pierwszym z dwóch szybkich naciśnięć użytkownika
        if (first) pl.iptv.tv.ui.HomeAgain.clearPress() else pl.iptv.tv.ui.HomeAgain.notePress(now)
        // (po 7.45) Ustawienia → Pilot: HOME, gdy Start jest już na ekranie – ekran akcji startowej (wprost z pulpitu)
        if (!first && !storm && runCatching { pl.iptv.tv.ui.HomeAgain.handle() }.getOrDefault(false)) { leave(); return }
        // kolejne HOME: od razu pulpit (X25 / ekran główny PS5) – bez przechodzenia przez listę kanałów (bez mignięcia)
        if (!first && !storm && runCatching { pl.iptv.tv.ui.X25Theme.dashboardOn }.getOrDefault(false) && runCatching {
                startActivity(pl.iptv.tv.ui.X25Theme.dashboardIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess) {
            finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0); return
        }
        val started = runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_SKIP_START, !first)
                .putExtra(MainActivity.EXTRA_FROM_BOOT, first))
        }.isSuccess
        // (v2) nie udało się otworzyć listy (np. błąd przy starcie systemu) – ponowna próba raz, po chwili, z tego samego kontekstu aplikacji
        if (!started) applicationContext.let { app -> android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_SKIP_START, true)) }
        }, RETRY_MS) }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
