package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iptv.tv.data.DeviceTools
import pl.iptv.tv.data.LocalAdb
import java.io.File

/**
 * (Po 7.42) Okno „Narzędzia urządzenia (ADB)” ([DeviceTools]): jedno okno ustawień w stylu motywu (to samo co Ustawienia
 * STube / Stremio – [StremioSettingsUi.sheet]) z sekcjami Aplikacje, Ustawienia systemu, Optymalizacja, Urządzenie,
 * Zaawansowane. Otwarcie najpierw łączy się z debugowaniem i czyta bieżące wartości; bez debugowania – instrukcja.
 */
object DeviceToolsUi {
    const val CONNECTING = "Łączenie z debugowaniem urządzenia…"
    const val CONFIRM_PROMPT = "Potwierdź na ekranie okno „Zezwolić na debugowanie?” (zaznacz „Zawsze zezwalaj”)"
    const val OFF_HELP = "Narzędzia działają przez debugowanie tego urządzenia (bez komputera).\n\n" +
        "1.  Ustawienia systemu → System → Informacje → kliknij 7 razy „Kompilacja systemu Android TV” (odblokowanie opcji programisty).\n" +
        "2.  Ustawienia systemu → System → Opcje programisty → włącz „Debugowanie USB”.\n" +
        "3.  Wróć tutaj i potwierdź okno „Zezwolić na debugowanie?”."
    const val WORKING = "Wykonywanie…"
    const val DONE = "✔ Gotowe"
    const val CUSTOM = "Własna wartość…"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Bieżące wartości ustawień: klucz → surowy odczyt. */
    private val state = HashMap<String, String>()
    @Volatile var current: android.app.Dialog? = null; private set
    const val LEGEND_TAG = "adb_app_legend"
    const val RISK_NOTE = "czerwona kropka – możliwe błędy systemu"
    /** Ostatnio wykonane polecenia (testy, diagnostyka). */
    @Volatile var lastCommands: List<String> = emptyList(); private set

    private fun toast(a: Activity, t: String) = runCatching { I18n.makeToast(a, t, Toast.LENGTH_LONG).show() }

    private fun explain(e: Throwable): String = when ((e as? LocalAdb.AdbException)?.kind) {
        LocalAdb.Kind.OFF -> OFF_HELP
        LocalAdb.Kind.DENIED -> "Nie potwierdzono okna „Zezwolić na debugowanie?”. Spróbuj ponownie i wybierz „Zezwól”."
        LocalAdb.Kind.TLS -> "To urządzenie udostępnia tylko debugowanie bezprzewodowe z parowaniem – narzędzia wymagają zwykłego „Debugowania USB”."
        else -> "Błąd połączenia debugowania: " + (e.message ?: e.javaClass.simpleName)
    }

    /** [onClose] – po zamknięciu okna (powrót do miejsca, z którego wykonano czynność). */
    private fun message(a: Activity, title: String, text: String, extra: Pair<String, () -> Unit>? = null, onClose: () -> Unit = {}) {
        if (a.isFinishing) return
        val b = Ui.dialog(a).setTitle(title).setMessage(text.ifBlank { DONE }).setPositiveButton("OK", null)
        if (extra != null) b.setNeutralButton(extra.first) { _, _ -> extra.second() }
        b.setOnDismissListener { onClose() }
        runCatching { b.show() }.onFailure { onClose() }
    }

    private fun offDialog(a: Activity, e: Throwable) = message(a, DeviceTools.TITLE, explain(e),
        if ((e as? LocalAdb.AdbException)?.kind == LocalAdb.Kind.OFF) "Opcje programisty" to {
            runCatching { a.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                .onFailure { runCatching { a.startActivity(Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS)) } }; Unit
        } else null)

    /**
     * Wykonuje polecenia; [show] – wynik w oknie, inaczej krótki komunikat; [then] – po sukcesie (wyjścia poleceń); [after] – po
     * czynności i zamknięciu okna wyniku, także gdy polecenie zgłosiło błąd: powrót do okna, z którego ją wykonano.
     */
    private fun run(a: Activity, title: String, cmds: List<String>, show: Boolean = false, readMs: Int = LocalAdb.READ_MS, after: () -> Unit = {}, then: (List<String>) -> Unit = {}) {
        lastCommands = cmds
        if (readMs > LocalAdb.READ_MS) toast(a, WORKING)
        scope.launch {
            DeviceTools.sh(a, cmds, readMs) { a.runOnUiThread { toast(a, CONFIRM_PROMPT) } }.onSuccess { out ->
                val text = out.filter { it.isNotBlank() }.joinToString("\n").trim()
                val bad = out.any { DeviceTools.failed(it) }
                if (!bad) then(out)
                if (show || bad) message(a, (if (bad) "✖ " else "") + title, text, onClose = after) else { toast(a, "$DONE – $title"); after() }
            }.onFailure { offDialog(a, it) }
        }
    }

    private fun confirm(a: Activity, title: String, text: String, yes: () -> Unit) = Dialogs.confirm(a, title, text, yes)

    private fun stamp() = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())

    // ---------------- otwarcie ----------------

    private val READS: List<Pair<String, String>> get() = DeviceTools.SETTINGS.map { it.key to it.read } +
        listOf("dns" to DeviceTools.DNS_READ, "ntp" to DeviceTools.NTP_READ, "density" to DeviceTools.DENSITY_READ,
            "size" to DeviceTools.SIZE_READ, "tz" to DeviceTools.TZ_READ)

    /** Odczyt bez komunikatu „Gotowe” – wynik dla okna wyboru / tekstu. */
    private fun query(a: Activity, cmds: List<String>, readMs: Int = LocalAdb.READ_MS, then: (List<String>) -> Unit) {
        lastCommands = cmds
        scope.launch { DeviceTools.sh(a, cmds, readMs) { a.runOnUiThread { toast(a, CONFIRM_PROMPT) } }.onSuccess { if (!a.isFinishing) then(it) }.onFailure { offDialog(a, it) } }
    }

    fun show(a: Activity, focus: String = "apps") {
        toast(a, CONNECTING)
        scope.launch {
            val reads = READS
            DeviceTools.sh(a, reads.map { it.second }) { a.runOnUiThread { toast(a, CONFIRM_PROMPT) } }.onSuccess { out ->
                reads.forEachIndexed { i, (k, _) -> state[k] = out.getOrNull(i).orEmpty() }
                if (!a.isFinishing) current = StremioSettingsUi.sheet(a, DeviceTools.TITLE, { items() }, focus) { current = null }
            }.onFailure { offDialog(a, it) }
        }
    }

    private fun reread(a: Activity, key: String, cmd: String, refresh: () -> Unit) {
        scope.launch { DeviceTools.sh(a, listOf(cmd)).onSuccess { state[key] = it.firstOrNull().orEmpty(); refresh() } }
    }

    private fun items(): List<StremioSettingsUi.Item> = buildList {
        add(StremioSettingsUi.Item.Header("Aplikacje"))
        add(StremioSettingsUi.Item.Action("apps", "Menedżer aplikacji", { "wyłącz, odinstaluj, dane, uprawnienia, kopia APK" }) { a, _ -> pickFilter(a) })
        add(StremioSettingsUi.Item.Action("install", "Zainstaluj APK (adres, plik albo folder)") { a, _ -> askInstall(a) })
        add(StremioSettingsUi.Item.Action("backup", "Kopia APK wszystkich aplikacji użytkownika", { DeviceTools.BACKUP_DIR.removePrefix("/sdcard/") }) { a, _ ->
            run(a, "Kopia aplikacji", listOf(DeviceTools.backupAll), show = true, readMs = DeviceTools.LONG_READ_MS) })
        add(StremioSettingsUi.Item.Action("restore", "Przywróć aplikacje z kopii") { a, _ ->
            confirm(a, "Przywróć aplikacje z kopii", "Zainstalować wszystkie pliki APK z folderu ${DeviceTools.BACKUP_DIR.removePrefix("/sdcard/")}?") {
                run(a, "Przywracanie aplikacji", listOf(DeviceTools.installDir(DeviceTools.BACKUP_DIR)), show = true, readMs = DeviceTools.LONG_READ_MS) } })
        add(StremioSettingsUi.Item.Action("ops", "Aplikacje ze zgodą specjalną…") { a, _ ->
            Dialogs.menu(a, "Zgoda specjalna", DeviceTools.OPS.map { (op, label) -> label to { run(a, label, listOf(DeviceTools.withOp(op)), show = true) } }) })

        add(StremioSettingsUi.Item.Header("Ustawienia systemu"))
        for (s in DeviceTools.SETTINGS) {
            add(StremioSettingsUi.Item.Choice(s.key, s.title, s.options.map { it.first }, get = { DeviceTools.indexOf(s, state[s.key].orEmpty()) }, set = { i ->
                val v = s.options[i].second
                state[s.key] = v
                applySetting(s, v)
            }))
            if (s.note.isNotBlank()) add(StremioSettingsUi.Item.Note(s.note))
        }
        add(StremioSettingsUi.Item.Action("density", "Gęstość ekranu (rozmiar interfejsu)", { DeviceTools.parseDensity(state["density"].orEmpty()).let { (p, o) -> if (o == p || o == 0) "fabryczna ($p)" else "$o (fabryczna $p)" } }) { a, refresh -> askDensity(a, refresh) })
        add(StremioSettingsUi.Item.Action("dns", "Prywatny DNS (blokowanie reklam w całym systemie)", { DeviceTools.dnsLabel(state["dns"].orEmpty()) }) { a, refresh -> askDns(a, refresh) })
        add(StremioSettingsUi.Item.Note("Serwer DNS filtrujący (np. AdGuard DNS) blokuje reklamy i śledzenie we wszystkich aplikacjach bez instalowania czegokolwiek. Gdy jakaś aplikacja przestanie działać – ustaw „Automatyczny”."))
        add(StremioSettingsUi.Item.Action("ntp", "Serwer czasu (naprawa daty i godziny)", { state["ntp"].orEmpty().trim().takeIf { it.isNotBlank() && it != "null" } ?: "domyślny" }) { a, refresh -> askNtp(a, refresh) })

        add(StremioSettingsUi.Item.Action("tz", "Strefa czasowa", { state["tz"].orEmpty().trim().ifBlank { "–" } }) { a, refresh -> askTz(a, refresh) })
        add(StremioSettingsUi.Item.Action("size", "Rozdzielczość interfejsu", { DeviceTools.parseSize(state["size"].orEmpty()).let { (p, o) -> if (o == p || o.isBlank()) "fabryczna ($p)" else "$o (fabryczna $p)" } }) { a, refresh -> askSize(a, refresh) })
        add(StremioSettingsUi.Item.Action("mode", "Tryb wyjścia obrazu (rozdzielczość i odświeżanie HDMI)") { a, _ -> askMode(a) })
        add(StremioSettingsUi.Item.Action("ime", "Klawiatura ekranowa") { a, _ -> askIme(a) })
        add(StremioSettingsUi.Item.Action("home", "Domyślny ekran główny (launcher)") { a, _ -> askHome(a) })

        add(StremioSettingsUi.Item.Header("Diagnostyka"))
        add(StremioSettingsUi.Item.Action("ram", "Pamięć RAM i najcięższe aplikacje") { a, _ ->
            query(a, listOf(DeviceTools.MEM_READ, DeviceTools.MEM_TOP), 30_000) { message(a, "Pamięć RAM", DeviceTools.memLabel(it.getOrNull(0).orEmpty()) + "\n\n" + it.getOrNull(1).orEmpty().trim()) } })
        add(StremioSettingsUi.Item.Action("cpu", "Obciążenie procesora (najaktywniejsze procesy)") { a, _ -> run(a, "Obciążenie procesora", listOf(DeviceTools.CPU_TOP), show = true, readMs = 30_000) })
        add(StremioSettingsUi.Item.Action("temp", "Temperatury urządzenia") { a, _ ->
            query(a, listOf(DeviceTools.THERMAL_READ)) { message(a, "Temperatury urządzenia", DeviceTools.thermalText(it.firstOrNull().orEmpty()).ifBlank { "To urządzenie nie udostępnia odczytu temperatur." }) } })
        add(StremioSettingsUi.Item.Action("storage", "Pamięć i podłączone nośniki") { a, _ -> run(a, "Pamięć i nośniki", listOf(DeviceTools.STORAGE), show = true) })
        add(StremioSettingsUi.Item.Action("net", "Sieć i adres do połączenia z komputera") { a, _ ->
            query(a, DeviceTools.NET.map { it.second }) { out ->
                val hint = DeviceTools.adbHint(out.getOrNull(0).orEmpty(), out.getOrNull(4).orEmpty())
                message(a, "Sieć", DeviceTools.labeled(DeviceTools.NET, out, firstLine = false) + (if (hint != null) "\n\nPołączenie z komputera w tej samej sieci:\n$hint" else "")) } })
        add(StremioSettingsUi.Item.Action("ping", "Test połączenia (ping)") { a, _ ->
            fun go(h: String) { val c = DeviceTools.ping(h); if (c == null) toast(a, "Niepoprawna nazwa serwera") else run(a, "Ping: ${h.trim()}", listOf(c), show = true, readMs = 30_000) }
            Dialogs.menu(a, "Test połączenia (ping)", listOf("Internet (8.8.8.8)" to { go("8.8.8.8") }, "Nazwy domen (google.com)" to { go("google.com") },
                "Własny adres…" to { Dialogs.input(a, "Adres serwera albo IP", "", hint = "np. 192.168.1.1") { go(it) } })) })
        add(StremioSettingsUi.Item.Action("logcat", "Zapisz dziennik systemu do pliku", { "Download" }) { a, _ -> run(a, "Dziennik systemu zapisany", listOf(DeviceTools.logcat(stamp())), show = true, readMs = 60_000) })
        add(StremioSettingsUi.Item.Action("report", "Raport diagnostyczny D-iptv Player", { "Download" }) { a, _ ->
            DeviceTools.report(stamp(), a.packageName)?.let { run(a, "Raport zapisany", listOf(it), show = true, readMs = 90_000) } })
        add(StremioSettingsUi.Item.Note("Raport (urządzenie, pamięć, czasy klatek, dziennik aplikacji) zapisuje się w folderze Download – przydatny przy zgłaszaniu zacięć albo problemów z odtwarzaniem."))

        add(StremioSettingsUi.Item.Header("Optymalizacja"))
        add(StremioSettingsUi.Item.Action("compile", DeviceTools.COMPILE_TITLE) { a, _ -> run(a, "Aplikacja skompilowana – uruchom ją ponownie", listOf(DeviceTools.compile(a.packageName)), readMs = 300_000) })
        add(StremioSettingsUi.Item.Note(DeviceTools.COMPILE_NOTE))
        add(StremioSettingsUi.Item.Action("kill", "Zamknij aplikacje działające w tle") { a, _ -> run(a, "Zamknięto aplikacje w tle", listOf(DeviceTools.KILL_BACKGROUND)) })
        add(StremioSettingsUi.Item.Action("cache", "Wyczyść pamięć podręczną wszystkich aplikacji") { a, _ -> run(a, "Pamięć podręczna wyczyszczona", listOf(DeviceTools.TRIM_CACHES), readMs = 60_000) })

        add(StremioSettingsUi.Item.Header("Urządzenie"))
        add(StremioSettingsUi.Item.Action("info", "Informacje o urządzeniu") { a, _ ->
            lastCommands = DeviceTools.INFO.map { it.second }
            scope.launch { DeviceTools.sh(a, DeviceTools.INFO.map { it.second }).onSuccess { message(a, "Informacje o urządzeniu", DeviceTools.infoText(it)) }.onFailure { offDialog(a, it) } } })
        add(StremioSettingsUi.Item.Action("shot", "Zrzut ekranu (za 3 s)", { "Pictures" }) { a, _ ->
            current?.dismiss(); run(a, "Zrzut ekranu zapisany", listOf(DeviceTools.screenshot(stamp())), show = true, after = { show(a, "shot") }) })
        add(StremioSettingsUi.Item.Action("rec", "Nagraj ekran (30 s)", { "Movies" }) { a, _ ->
            current?.dismiss(); run(a, "Nagranie zapisane", listOf(DeviceTools.record(stamp(), 30)), show = true, readMs = 60_000, after = { show(a, "rec") }) })
        add(StremioSettingsUi.Item.Action("notif", "Pokaż powiadomienia systemu") { a, _ -> run(a, "Powiadomienia", listOf(DeviceTools.NOTIFICATIONS)) })
        add(StremioSettingsUi.Item.Action("update", "Sprawdź aktualizacje systemu") { a, _ -> run(a, "Aktualizacje systemu", listOf(DeviceTools.SYSTEM_UPDATE)) })
        add(StremioSettingsUi.Item.Action("keys", "Wyślij klawisz pilota…", { "gdy pilot nie ma danego przycisku" }) { a, _ ->
            Dialogs.menu(a, "Wyślij klawisz pilota", DeviceTools.KEYS.mapNotNull { (label, code) -> DeviceTools.key(code)?.let { cmd -> label to { current?.dismiss(); run(a, label, listOf(cmd)) } } }) })
        add(StremioSettingsUi.Item.Action("screens", "Ekrany ustawień systemu (także ukryte)…") { a, _ ->
            Dialogs.menu(a, "Ekrany ustawień systemu", DeviceTools.SCREENS.mapNotNull { (label, action) -> DeviceTools.screen(action)?.let { cmd -> label to { run(a, label, listOf(cmd)) } } }) })
        add(StremioSettingsUi.Item.Action("url", "Otwórz adres albo link w aplikacji") { a, _ ->
            Dialogs.input(a, "Adres albo link", "https://", hint = "np. https://… albo market://details?id=…") { t ->
                val c = DeviceTools.openUrl(t); if (c == null) toast(a, "Niepoprawny adres") else run(a, "Otwieranie adresu", listOf(c)) } })
        add(StremioSettingsUi.Item.Action("bt", "Bluetooth…") { a, _ ->
            Dialogs.menu(a, "Bluetooth", listOf("Włącz Bluetooth" to { run(a, "Bluetooth włączony", listOf(DeviceTools.bluetooth(true))) },
                "Wyłącz Bluetooth" to { confirm(a, "Wyłącz Bluetooth", "Pilot połączony przez Bluetooth przestanie działać do ponownego włączenia. Kontynuować?") { run(a, "Bluetooth wyłączony", listOf(DeviceTools.bluetooth(false))) } })) })
        add(StremioSettingsUi.Item.Action("sleep", "Uśpij urządzenie") { a, _ -> run(a, "Uśpienie", listOf(DeviceTools.SLEEP)) })
        add(StremioSettingsUi.Item.Action("reboot", "Uruchom ponownie…") { a, _ ->
            Dialogs.menu(a, "Uruchom ponownie", listOf(
                "Zwykły restart" to { confirm(a, "Restart", "Uruchomić urządzenie ponownie?") { run(a, "Restart", listOf(DeviceTools.REBOOT)) } },
                "Tryb Recovery" to { confirm(a, "Tryb Recovery", "Urządzenie uruchomi się w trybie serwisowym (Recovery). Wyjście: „Reboot system now” pilotem. Kontynuować?") { run(a, "Recovery", listOf(DeviceTools.REBOOT_RECOVERY)) } },
                "Tryb Bootloader" to { confirm(a, "Tryb Bootloader", "Tryb dla serwisu – na części urządzeń wyjście wymaga odłączenia zasilania. Kontynuować?") { run(a, "Bootloader", listOf(DeviceTools.REBOOT_BOOTLOADER)) } })) })

        add(StremioSettingsUi.Item.Header("Zaawansowane"))
        add(StremioSettingsUi.Item.Action("console", "Konsola poleceń (adb shell)") { a, _ -> console(a, "") })
        add(StremioSettingsUi.Item.Action("launcher", LauncherSetup.TITLE) { a, _ -> LauncherSetup.show(a) })
        add(StremioSettingsUi.Item.Note("Zmiany dotyczą systemu urządzenia i działają od razu. Polecenia wykonuje to urządzenie na sobie – nic nie jest wysyłane na zewnątrz."))
    }

    @Volatile private var host: Activity? = null
    private fun applySetting(s: DeviceTools.Setting, v: String) {
        val a = host ?: return
        run(a, s.title, s.write(v))
    }

    // ---------------- ustawienia z własną wartością ----------------

    private fun askDensity(a: Activity, refresh: () -> Unit) {
        val (phys, cur) = DeviceTools.parseDensity(state["density"].orEmpty())
        fun done() = reread(a, "density", DeviceTools.DENSITY_READ, refresh)
        val presets = if (phys > 0) listOf(0.8f, 0.9f, 1.1f, 1.2f).map { (phys * it).toInt() } else emptyList()
        Dialogs.menu(a, "Gęstość ekranu (teraz $cur)", buildList {
            add("Fabryczna ($phys)" to { run(a, "Gęstość fabryczna", listOf(DeviceTools.DENSITY_RESET)) { done() } })
            presets.forEach { v -> DeviceTools.density(v)?.let { cmd -> add((if (v < phys) "Mniejsza gęstość – więcej treści ($v)" else "Większa gęstość – większe elementy ($v)") to { run(a, "Gęstość $v", listOf(cmd)) { done() } }) } }
            add(CUSTOM to { Dialogs.input(a, "Gęstość ekranu (120–640)", cur.toString(), number = true) { t ->
                val cmd = t.trim().toIntOrNull()?.let { DeviceTools.density(it) }
                if (cmd == null) toast(a, "Podaj liczbę od 120 do 640") else run(a, "Gęstość ${t.trim()}", listOf(cmd)) { done() } } })
        })
    }

    private fun askDns(a: Activity, refresh: () -> Unit) {
        fun done() = reread(a, "dns", DeviceTools.DNS_READ, refresh)
        fun host(h: String) { val c = DeviceTools.dnsHost(h); if (c == null) toast(a, "Niepoprawna nazwa serwera") else run(a, "Prywatny DNS: ${h.trim()}", c) { done() } }
        Dialogs.menu(a, "Prywatny DNS", listOf(
            "Automatyczny (domyślny)" to { run(a, "Prywatny DNS: automatyczny", DeviceTools.dnsAuto) { done() } },
            "Wyłączony" to { run(a, "Prywatny DNS: wyłączony", DeviceTools.dnsOff) { done() } },
            "AdGuard DNS – blokowanie reklam (${DeviceTools.ADGUARD_DNS})" to { host(DeviceTools.ADGUARD_DNS) },
            "Własny serwer…" to { Dialogs.input(a, "Nazwa serwera DNS-over-TLS", "", hint = "np. ${DeviceTools.ADGUARD_DNS}") { host(it) } }))
    }

    private fun askNtp(a: Activity, refresh: () -> Unit) {
        fun done() = reread(a, "ntp", DeviceTools.NTP_READ, refresh)
        fun set(h: String) { val c = DeviceTools.ntp(h); if (c == null) toast(a, "Niepoprawna nazwa serwera") else run(a, "Serwer czasu: ${h.trim()}", listOf(c)) { done() } }
        Dialogs.menu(a, "Serwer czasu", DeviceTools.NTP_SERVERS.map { h -> h to { set(h) } } + listOf(
            "Własny serwer…" to { Dialogs.input(a, "Adres serwera czasu (NTP)", "", hint = "np. pool.ntp.org") { set(it) } },
            "Domyślny (ustawienie producenta)" to { run(a, "Serwer czasu: domyślny", listOf(DeviceTools.NTP_RESET)) { done() } }))
    }

    private fun askTz(a: Activity, refresh: () -> Unit) {
        fun set(tz: String) { val c = DeviceTools.timezone(tz); if (c == null) toast(a, "Niepoprawna nazwa strefy") else run(a, "Strefa czasowa: ${tz.trim()}", listOf(c)) { reread(a, "tz", DeviceTools.TZ_READ, refresh) } }
        Dialogs.menu(a, "Strefa czasowa", DeviceTools.TIMEZONES.map { tz -> tz to { set(tz) } } +
            listOf("Własna strefa…" to { Dialogs.input(a, "Nazwa strefy czasowej", state["tz"].orEmpty().trim(), hint = "np. Europe/Warsaw") { set(it) } }))
    }

    private fun askSize(a: Activity, refresh: () -> Unit) {
        val (phys, cur) = DeviceTools.parseSize(state["size"].orEmpty())
        fun done() = reread(a, "size", DeviceTools.SIZE_READ, refresh)
        Dialogs.menu(a, "Rozdzielczość interfejsu (teraz $cur)", buildList {
            add("Fabryczna ($phys)" to { run(a, "Rozdzielczość fabryczna", listOf(DeviceTools.SIZE_RESET)) { done() } })
            DeviceTools.SIZES.forEach { (w, h) -> DeviceTools.size(w, h)?.let { cmd -> add("$w × $h" to {
                confirm(a, "Rozdzielczość interfejsu", "Ustawić $w × $h? Niższa rozdzielczość odciąża słabsze urządzenia. Gdy obraz będzie nieczytelny – wróć tutaj i wybierz „Fabryczna”.") { run(a, "Rozdzielczość $w × $h", listOf(cmd)) { done() } } }) } }
        })
    }

    private fun askMode(a: Activity) = query(a, listOf(DeviceTools.MODES_READ)) { out ->
        val modes = DeviceTools.parseModes(out.firstOrNull().orEmpty())
        if (modes.isEmpty()) { message(a, "Tryb wyjścia obrazu", "Nie udało się odczytać trybów ekranu z tego urządzenia."); return@query }
        Dialogs.menu(a, "Tryb wyjścia obrazu (Android 13+)", listOf("Automatyczny (wybór systemu)" to { run(a, "Tryb automatyczny", listOf(DeviceTools.MODE_CLEAR)) }) +
            modes.map { m -> m.label to { confirm(a, "Tryb wyjścia obrazu", "Ustawić ${m.label}? Ekran może na chwilę zgasnąć. Powrót: ta sama pozycja → „Automatyczny”.") { run(a, m.label, listOf(DeviceTools.setMode(m))) } } })
    }

    private fun askIme(a: Activity) = query(a, listOf(DeviceTools.IME_LIST, DeviceTools.IME_CURRENT)) { out ->
        val list = DeviceTools.parseComponents(out.getOrNull(0).orEmpty()); val cur = out.getOrNull(1).orEmpty().trim()
        if (list.isEmpty()) { message(a, "Klawiatura ekranowa", "Nie znaleziono klawiatur."); return@query }
        Dialogs.menu(a, "Klawiatura ekranowa", list.mapNotNull { id -> DeviceTools.imeSet(id)?.let { cmd ->
            val name = label(a, id.substringBefore('/')).ifBlank { id.substringBefore('/') }
            ((if (id == cur) "✔ " else "") + name) to { run(a, "Klawiatura: $name", listOf(cmd)) } } })
    }

    private fun askHome(a: Activity) = query(a, listOf(DeviceTools.HOME_LIST, DeviceTools.HOME_CURRENT)) { out ->
        val list = DeviceTools.parseComponents(out.getOrNull(0).orEmpty()); val cur = DeviceTools.parseComponents(out.getOrNull(1).orEmpty()).firstOrNull().orEmpty()
        if (list.isEmpty()) { message(a, "Domyślny ekran główny", "Nie znaleziono aplikacji ekranu głównego."); return@query }
        Dialogs.menu(a, "Domyślny ekran główny", list.mapNotNull { comp -> DeviceTools.setHome(comp)?.let { cmd ->
            val pkg = comp.substringBefore('/'); val name = label(a, pkg).ifBlank { pkg }
            ((if (comp == cur) "✔ " else "") + "$name  •  $pkg") to { run(a, "Ekran główny: $name", listOf(cmd), show = true) } } })
    }

    // ---------------- aplikacje ----------------

    private fun label(a: Activity, pkg: String): String = runCatching {
        val pm = a.packageManager; pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() && it != pkg }.orEmpty()

    private fun pickFilter(a: Activity) {
        Dialogs.menu(a, "Menedżer aplikacji", DeviceTools.Filter.values().map { f -> f.label to { listApps(a, f) } })
    }

    /** Otwarta lista aplikacji: zostaje pod menu aplikacji i po każdej czynności odświeża się w miejscu. */
    private class AppList(val filter: DeviceTools.Filter, val dialog: androidx.appcompat.app.AlertDialog, val adapter: android.widget.ArrayAdapter<CharSequence>,
                          val list: android.widget.ListView, var pkgs: List<DeviceTools.Pkg>)
    private var appList: AppList? = null
    /** Lista aplikacji na ekranie i jej wiersze (testy). */
    val appListDialog: android.app.Dialog? get() = appList?.dialog?.takeIf { it.isShowing }
    val appRows: List<CharSequence> get() = appList?.let { l -> (0 until l.adapter.count).map { l.adapter.getItem(it)!! } }.orEmpty()
    val appPackages: List<String> get() = appList?.pkgs?.map { it.name }.orEmpty()

    /** Czy grupa pokazuje ocenę bezpieczeństwa (aplikacje systemowe – także wyłączone i odinstalowane). */
    fun rated(f: DeviceTools.Filter) = f == DeviceTools.Filter.SYSTEM || f == DeviceTools.Filter.DISABLED || f == DeviceTools.Filter.REMOVED

    private fun colored(text: String, color: Int): CharSequence = android.text.SpannableString(text).apply {
        setSpan(android.text.style.ForegroundColorSpan(color), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }

    /** Wiersz listy: „Nazwa ● pakiet” – kropka zielona (odinstalowanie bezpieczne) / czerwona (zabronione) / zwykła (brak pewności). */
    fun appRow(label: String, pkg: String, rated: Boolean): CharSequence {
        val head = if (label.isBlank()) "" else "$label  "
        val color = when (if (rated) DeviceTools.safety(pkg) else DeviceTools.Safety.UNKNOWN) {
            DeviceTools.Safety.SAFE -> DeviceTools.SAFE_COLOR; DeviceTools.Safety.FORBIDDEN -> DeviceTools.FORBIDDEN_COLOR; else -> null }
        if (color == null) return if (label.isBlank()) pkg else "$head•  $pkg"
        return android.text.SpannableStringBuilder(head).append(colored("●", color)).append("  $pkg")
    }

    private fun legend(a: Activity): android.view.View = android.widget.TextView(a).apply {
        textSize = 13f; setTextColor(Ui.text2); setPadding(Ui.dp(24), Ui.dp(6), Ui.dp(24), Ui.dp(6)); tag = LEGEND_TAG
        text = android.text.SpannableStringBuilder().append(colored("●", DeviceTools.SAFE_COLOR)).append(" " + DeviceTools.SAFE_NOTE + "     ")
            .append(colored("●", DeviceTools.FORBIDDEN_COLOR)).append(" " + DeviceTools.FORBIDDEN_NOTE)
    }

    /**
     * Lista aplikacji grupy [f]. Okno zostaje otwarte: wybór aplikacji otwiera jej menu nad listą, a po czynności (odinstalowanie,
     * wyłączenie, przywrócenie…) lista jest czytana ponownie i odświeżana w miejscu – kursor zostaje przy tej samej pozycji.
     */
    internal fun listApps(a: Activity, f: DeviceTools.Filter) {
        val cmds = if (f == DeviceTools.Filter.REMOVED) listOf(DeviceTools.listCommand(f), "pm list packages -s") else listOf(DeviceTools.listCommand(f))
        lastCommands = cmds
        scope.launch {
            DeviceTools.sh(a, cmds).onSuccess { out ->
                if (a.isFinishing) return@onSuccess
                val present = if (f == DeviceTools.Filter.REMOVED) DeviceTools.parsePackages(out.getOrNull(1).orEmpty()).mapTo(HashSet()) { it.name } else emptySet()
                val list = DeviceTools.filter(DeviceTools.parsePackages(out.firstOrNull().orEmpty()), f, present)
                val open = appList?.takeIf { it.filter == f && it.dialog.isShowing }
                if (list.isEmpty()) { open?.dialog?.dismiss(); toast(a, "Brak aplikacji w tej grupie"); return@onSuccess }
                val rate = rated(f)
                val rows = withContext(Dispatchers.Default) { list.map { p -> val l = label(a, p.name); Triple((l.ifBlank { p.name }).lowercase(), appRow(l, p.name, rate), p) }.sortedBy { it.first } }
                val title = "${f.label} (${rows.size})"
                if (open != null) {
                    val keep = open.list.selectedItemPosition.takeIf { it >= 0 } ?: open.list.firstVisiblePosition
                    open.pkgs = rows.map { it.third }
                    open.adapter.setNotifyOnChange(false); open.adapter.clear(); open.adapter.addAll(rows.map { it.second }); open.adapter.notifyDataSetChanged()
                    open.dialog.setTitle(title)
                    val pos = keep.coerceIn(0, rows.size - 1)
                    open.list.post { open.list.requestFocus(); open.list.setSelection(pos) }
                    return@onSuccess
                }
                appList?.dialog?.takeIf { it.isShowing }?.dismiss()
                val adapter = android.widget.ArrayAdapter<CharSequence>(a, android.R.layout.simple_list_item_1, rows.map { it.second }.toMutableList())
                val lv = android.widget.ListView(a).apply { this.adapter = adapter; isFocusable = true }
                val box = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.VERTICAL
                    if (rate) addView(legend(a)); addView(lv, android.widget.LinearLayout.LayoutParams(-1, 0, 1f)) }
                val d = Ui.dialog(a).setTitle(title).setView(box).setNegativeButton("Zamknij", null).create()
                val holder = AppList(f, d, adapter, lv, rows.map { it.third })
                lv.setOnItemClickListener { _, _, pos, _ -> holder.pkgs.getOrNull(pos)?.let { appMenu(a, it, f) } }
                d.setOnDismissListener { if (appList === holder) appList = null }
                appList = holder
                runCatching { d.show(); lv.requestFocus() }
            }.onFailure { offDialog(a, it) }
        }
    }

    /** Pozycje menu aplikacji (klucze kart – testy). */
    @Volatile var lastAppActions: List<CardSheet.Action> = emptyList(); private set

    /**
     * Menu aplikacji nad listą. Po czynności, która nie zmienia listy (zatrzymanie, kopia, uprawnienia, informacje…), menu wraca;
     * po zmieniającej (odinstalowanie, wyłączenie, włączenie, przywrócenie) – odświeżona lista tej samej grupy.
     */
    internal fun appMenu(a: Activity, p: DeviceTools.Pkg, f: DeviceTools.Filter) {
        val pkg = p.name; val name = label(a, pkg).ifBlank { pkg }
        val self = pkg == DeviceTools.SELF
        val system = f == DeviceTools.Filter.SYSTEM || f == DeviceTools.Filter.REMOVED
        val safety = if (rated(f)) DeviceTools.safety(pkg) else DeviceTools.Safety.UNKNOWN
        val forbidden = safety == DeviceTools.Safety.FORBIDDEN
        val back = "Da się ją przywrócić w grupie „Wyłączone” / „Odinstalowane systemowe”."
        val warn = when {
            forbidden -> "\n\n" + DeviceTools.FORBIDDEN_TEXT + "\n\nCzy na pewno chcesz to zrobić?"
            !system -> ""
            safety == DeviceTools.Safety.SAFE -> "\n\nTo aplikacja dodatkowa – system działa bez niej. $back"
            else -> "\n\nTo aplikacja systemowa – wyłączenie albo usunięcie niewłaściwej może zaburzyć działanie urządzenia. $back"
        }
        val again = { appMenu(a, p, f) }
        val changed = { listApps(a, f) }
        val acts = ArrayList<CardSheet.Action>()
        if (f == DeviceTools.Filter.REMOVED) acts += CardSheet.Action("Przywróć aplikację", PlayerIcon.REFRESH, key = "restore") { run(a, "Przywrócono: $name", listOf(DeviceTools.restore(pkg)), after = changed) }
        else {
            acts += CardSheet.Action("Uruchom", PlayerIcon.PLAY, key = "launch") { run(a, name, listOf(DeviceTools.launch(pkg))) }
            acts += CardSheet.Action("Wymuś zatrzymanie", PlayerIcon.STOP, key = "stop") { run(a, "Zatrzymano: $name", listOf(DeviceTools.forceStop(pkg)), after = again) }
            acts += CardSheet.Action(if (system) "Kopia pliku APK aplikacji systemowej" else "Kopia pliku APK", PlayerIcon.SHARE, DeviceTools.BACKUP_DIR.removePrefix("/sdcard/") + "/$pkg.apk", key = "backup") {
                run(a, "Kopia: $name", listOf(DeviceTools.backup(pkg)), show = true, readMs = 60_000, after = again) }
            if (f == DeviceTools.Filter.DISABLED) acts += CardSheet.Action("Włącz aplikację", PlayerIcon.CHECK, key = "enable") { run(a, "Włączono: $name", listOf(DeviceTools.enable(pkg)), after = changed) }
            else if (!self) acts += CardSheet.Action("Wyłącz aplikację", PlayerIcon.CLOSE, if (forbidden) RISK_NOTE else "Znika z systemu, dane zostają – można włączyć ponownie", key = "disable") {
                confirm(a, (if (forbidden) "⚠ " else "") + "Wyłącz: $name", "Wyłączyć aplikację $pkg?$warn") { run(a, "Wyłączono: $name", listOf(DeviceTools.disable(pkg)), after = changed) } }
            // (czerwona kropka) odinstalowanie zostaje – ocena może być zbyt ostrożna dla danego urządzenia; przed nim okno ze skutkami
            if (!self) acts += CardSheet.Action("Odinstaluj", PlayerIcon.TRASH, if (forbidden) RISK_NOTE else "", key = "uninstall") {
                confirm(a, (if (forbidden) "⚠ " else "") + "Odinstaluj: $name", "Odinstalować $pkg?$warn") { run(a, "Odinstalowano: $name", listOf(DeviceTools.uninstall(pkg)), after = changed) } }
            if (!self) acts += CardSheet.Action("Wyczyść dane i pamięć podręczną", PlayerIcon.TRASH, "Aplikacja wraca do stanu po instalacji", key = "clear") {
                confirm(a, "Wyczyść dane: $name", "Usunąć wszystkie dane aplikacji $pkg (loginy, ustawienia)? Tego nie da się cofnąć.") { run(a, "Dane usunięte: $name", listOf(DeviceTools.clearData(pkg)), after = again) } }
            acts += CardSheet.Action("Uprawnienia", PlayerIcon.SETTINGS, key = "perms") { permissions(a, pkg, name, again) }
            acts += CardSheet.Action("Działanie w tle", PlayerIcon.SETTINGS, "bez ograniczeń albo ograniczone", key = "bg") {
                Dialogs.menu(a, "Działanie w tle: $name", listOf(
                    "Bez ograniczeń (nie usypiaj, nie zamykaj)" to { run(a, "Bez ograniczeń: $name", DeviceTools.background(pkg, true), after = again) },
                    "Ograniczone (oszczędzanie pamięci i energii)" to { run(a, "Ograniczone: $name", DeviceTools.background(pkg, false), after = again) })) }
            acts += CardSheet.Action("Zgody specjalne", PlayerIcon.SETTINGS, key = "ops") { specialOps(a, pkg, name, again) }
            acts += CardSheet.Action("Ekran aplikacji w ustawieniach systemu", PlayerIcon.EYE, key = "screen") { run(a, name, listOf(DeviceTools.appSettings(pkg))) }
        }
        acts += CardSheet.Action("Informacje", PlayerIcon.EYE, "$pkg • wersja ${p.versionCode}" + (if (p.installer.isNotBlank()) " • z: ${p.installer}" else ""), key = "info") {
            run(a, name, listOf(DeviceTools.info(pkg)), show = true, after = again) }
        lastAppActions = acts
        val note = when (safety) { DeviceTools.Safety.SAFE -> " • " + DeviceTools.SAFE_NOTE; DeviceTools.Safety.FORBIDDEN -> " • " + DeviceTools.FORBIDDEN_NOTE; else -> "" }
        CardSheet.actions(a, name, acts, pkg + note)
    }

    private fun specialOps(a: Activity, pkg: String, name: String, after: () -> Unit = {}) {
        Dialogs.menu(a, "Zgody specjalne: $name", listOf("Pokaż bieżące zgody" to { run(a, "Zgody: $name", listOf(DeviceTools.ops(pkg)), show = true, after = after) }) +
            DeviceTools.OPS.map { (op, label) -> label to {
                Dialogs.menu(a, label, listOf("Zezwól" to { run(a, "$name: $label", listOf(DeviceTools.setOp(pkg, op, true)), after = after) },
                    "Odmów" to { run(a, "$name: $label", listOf(DeviceTools.setOp(pkg, op, false)), after = after) })) } })
    }

    private fun permissions(a: Activity, pkg: String, name: String, after: () -> Unit = {}) {
        fun ask(title: String, cmd: (String) -> String) = Dialogs.input(a, title, "android.permission.", hint = "np. android.permission.WRITE_EXTERNAL_STORAGE") { t ->
            val perm = DeviceTools.safe(t); if (perm == null) toast(a, "Niepoprawna nazwa uprawnienia") else run(a, "$name: $perm", listOf(cmd(perm)), after = after) }
        Dialogs.menu(a, "Uprawnienia: $name", listOf(
            "Pokaż nadane uprawnienia" to { run(a, "Nadane: $name", listOf(DeviceTools.granted(pkg)), show = true, after = after) },
            "Nadaj dostęp do pamięci (odczyt i zapis, także USB)" to { run(a, "Dostęp do pamięci: $name", listOf(
                DeviceTools.grant(pkg, "android.permission.READ_EXTERNAL_STORAGE") + "; " + DeviceTools.grant(pkg, "android.permission.WRITE_EXTERNAL_STORAGE") + "; appops set $pkg MANAGE_EXTERNAL_STORAGE allow; echo ok"), after = after) },
            "Nadaj uprawnienie…" to { ask("Nadaj uprawnienie") { DeviceTools.grant(pkg, it) } },
            "Cofnij uprawnienie…" to { ask("Cofnij uprawnienie") { DeviceTools.revoke(pkg, it) } }))
    }

    /** Plik APK pobrany do pamięci aplikacji (widocznej dla powłoki debugowania); null – błąd pobierania. */
    private suspend fun download(a: Activity, url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = a.getExternalFilesDir(null) ?: return@runCatching null
            val f = File(dir, "install.apk")
            val http = pl.iptv.tv.data.Repository.http.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build()
            http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                f.outputStream().use { o -> r.body!!.byteStream().copyTo(o, 64 * 1024) }
            }
            if (f.length() < 10_000) null else f.absolutePath
        }.getOrNull()
    }

    private fun askInstall(a: Activity) {
        Dialogs.input(a, "Zainstaluj APK", "", hint = "https://…/aplikacja.apk, ścieżka pliku albo folderu (np. /sdcard/Download)") { t ->
            val src = t.trim()
            when {
                src.isEmpty() -> {}
                src.startsWith("http://") || src.startsWith("https://") -> confirm(a, "Zainstaluj APK", "Pobrać i zainstalować aplikację z adresu:\n$src\n\nInstaluj tylko pliki ze źródeł, którym ufasz.") {
                    toast(a, "Pobieranie…")
                    scope.launch {
                        val path = download(a, src)
                        if (path == null) message(a, "✖ Zainstaluj APK", "Nie udało się pobrać pliku APK z podanego adresu.")
                        else run(a, "Instalacja aplikacji", listOf(DeviceTools.install(path)), show = true, readMs = DeviceTools.LONG_READ_MS) { runCatching { File(path).delete() } }
                    }
                }
                src.endsWith(".apk", ignoreCase = true) -> run(a, "Instalacja aplikacji", listOf(DeviceTools.install(src)), show = true, readMs = DeviceTools.LONG_READ_MS)
                else -> confirm(a, "Zainstaluj APK", "Zainstalować wszystkie pliki .apk z folderu:\n$src ?") {
                    run(a, "Instalacja aplikacji z folderu", listOf(DeviceTools.installDir(src)), show = true, readMs = DeviceTools.LONG_READ_MS) }
            }
        }
    }

    // ---------------- konsola ----------------

    private fun console(a: Activity, last: String) {
        Dialogs.input(a, "Polecenie powłoki (adb shell)", last, hint = "np. pm list packages -3") { t ->
            val cmd = t.trim(); if (cmd.isEmpty()) return@input
            lastCommands = listOf(cmd)
            toast(a, WORKING)
            scope.launch {
                DeviceTools.sh(a, listOf(cmd), 60_000).onSuccess { out ->
                    message(a, "$ $cmd", out.firstOrNull().orEmpty().take(12_000).ifBlank { "(brak wyjścia)" }, "Kolejne polecenie" to { console(a, cmd) })
                }.onFailure { offDialog(a, it) }
            }
        }
    }

    /** Otwarcie z zapamiętaniem ekranu (zapis ustawień z listy wyboru potrzebuje ekranu do komunikatów). */
    fun open(a: Activity) { host = a; show(a) }
}
