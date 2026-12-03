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
    /** Ostatnio wykonane polecenia (testy, diagnostyka). */
    @Volatile var lastCommands: List<String> = emptyList(); private set

    private fun toast(a: Activity, t: String) = runCatching { I18n.makeToast(a, t, Toast.LENGTH_LONG).show() }

    private fun explain(e: Throwable): String = when ((e as? LocalAdb.AdbException)?.kind) {
        LocalAdb.Kind.OFF -> OFF_HELP
        LocalAdb.Kind.DENIED -> "Nie potwierdzono okna „Zezwolić na debugowanie?”. Spróbuj ponownie i wybierz „Zezwól”."
        LocalAdb.Kind.TLS -> "To urządzenie udostępnia tylko debugowanie bezprzewodowe z parowaniem – narzędzia wymagają zwykłego „Debugowania USB”."
        else -> "Błąd połączenia debugowania: " + (e.message ?: e.javaClass.simpleName)
    }

    private fun message(a: Activity, title: String, text: String, extra: Pair<String, () -> Unit>? = null) {
        if (a.isFinishing) return
        val b = Ui.dialog(a).setTitle(title).setMessage(text.ifBlank { DONE }).setPositiveButton("OK", null)
        if (extra != null) b.setNeutralButton(extra.first) { _, _ -> extra.second() }
        runCatching { b.show() }
    }

    private fun offDialog(a: Activity, e: Throwable) = message(a, DeviceTools.TITLE, explain(e),
        if ((e as? LocalAdb.AdbException)?.kind == LocalAdb.Kind.OFF) "Opcje programisty" to {
            runCatching { a.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                .onFailure { runCatching { a.startActivity(Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS)) } }; Unit
        } else null)

    /** Wykonuje polecenia; [show] – wynik w oknie, inaczej krótki komunikat; [then] – po sukcesie (wyjścia poleceń). */
    private fun run(a: Activity, title: String, cmds: List<String>, show: Boolean = false, readMs: Int = LocalAdb.READ_MS, then: (List<String>) -> Unit = {}) {
        lastCommands = cmds
        if (readMs > LocalAdb.READ_MS) toast(a, WORKING)
        scope.launch {
            DeviceTools.sh(a, cmds, readMs) { a.runOnUiThread { toast(a, CONFIRM_PROMPT) } }.onSuccess { out ->
                val text = out.filter { it.isNotBlank() }.joinToString("\n").trim()
                val bad = out.any { DeviceTools.failed(it) }
                if (show || bad) message(a, (if (bad) "✖ " else "") + title, text) else toast(a, "$DONE – $title")
                if (!bad) then(out)
            }.onFailure { offDialog(a, it) }
        }
    }

    private fun confirm(a: Activity, title: String, text: String, yes: () -> Unit) = Dialogs.confirm(a, title, text, yes)

    private fun stamp() = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())

    // ---------------- otwarcie ----------------

    private val READS: List<Pair<String, String>> get() = DeviceTools.SETTINGS.map { it.key to it.read } +
        listOf("dns" to DeviceTools.DNS_READ, "ntp" to DeviceTools.NTP_READ, "density" to DeviceTools.DENSITY_READ)

    fun show(a: Activity) {
        toast(a, CONNECTING)
        scope.launch {
            val reads = READS
            DeviceTools.sh(a, reads.map { it.second }) { a.runOnUiThread { toast(a, CONFIRM_PROMPT) } }.onSuccess { out ->
                reads.forEachIndexed { i, (k, _) -> state[k] = out.getOrNull(i).orEmpty() }
                if (!a.isFinishing) current = StremioSettingsUi.sheet(a, DeviceTools.TITLE, { items() }, "apps") { current = null }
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
            current?.dismiss(); run(a, "Zrzut ekranu zapisany", listOf(DeviceTools.screenshot(stamp())), show = true) })
        add(StremioSettingsUi.Item.Action("rec", "Nagraj ekran (30 s)", { "Movies" }) { a, _ ->
            current?.dismiss(); run(a, "Nagranie zapisane", listOf(DeviceTools.record(stamp(), 30)), show = true, readMs = 60_000) })
        add(StremioSettingsUi.Item.Action("notif", "Pokaż powiadomienia systemu") { a, _ -> run(a, "Powiadomienia", listOf(DeviceTools.NOTIFICATIONS)) })
        add(StremioSettingsUi.Item.Action("update", "Sprawdź aktualizacje systemu") { a, _ -> run(a, "Aktualizacje systemu", listOf(DeviceTools.SYSTEM_UPDATE)) })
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

    // ---------------- aplikacje ----------------

    private fun label(a: Activity, pkg: String): String = runCatching {
        val pm = a.packageManager; pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() && it != pkg }.orEmpty()

    private fun pickFilter(a: Activity) {
        Dialogs.menu(a, "Menedżer aplikacji", DeviceTools.Filter.values().map { f -> f.label to { listApps(a, f) } })
    }

    private fun listApps(a: Activity, f: DeviceTools.Filter) {
        val cmds = if (f == DeviceTools.Filter.REMOVED) listOf(DeviceTools.listCommand(f), "pm list packages -s") else listOf(DeviceTools.listCommand(f))
        lastCommands = cmds
        scope.launch {
            DeviceTools.sh(a, cmds).onSuccess { out ->
                val present = if (f == DeviceTools.Filter.REMOVED) DeviceTools.parsePackages(out.getOrNull(1).orEmpty()).mapTo(HashSet()) { it.name } else emptySet()
                val list = DeviceTools.filter(DeviceTools.parsePackages(out.firstOrNull().orEmpty()), f, present)
                if (list.isEmpty()) { toast(a, "Brak aplikacji w tej grupie"); return@onSuccess }
                val rows = withContext(Dispatchers.Default) { list.map { p -> val l = label(a, p.name); (if (l.isBlank()) p.name else "$l  •  ${p.name}") to p }.sortedBy { it.first.lowercase() } }
                Dialogs.menu(a, "${f.label} (${rows.size})", rows.map { (text, p) -> text to { appMenu(a, p, f) } })
            }.onFailure { offDialog(a, it) }
        }
    }

    private fun appMenu(a: Activity, p: DeviceTools.Pkg, f: DeviceTools.Filter) {
        val pkg = p.name; val name = label(a, pkg).ifBlank { pkg }
        val self = pkg == DeviceTools.SELF
        val system = f == DeviceTools.Filter.SYSTEM || f == DeviceTools.Filter.REMOVED
        val warn = if (system) "\n\nTo aplikacja systemowa – wyłączenie albo usunięcie niewłaściwej może zaburzyć działanie urządzenia. Da się ją przywrócić w grupie „Wyłączone” / „Odinstalowane systemowe”." else ""
        val acts = ArrayList<CardSheet.Action>()
        if (f == DeviceTools.Filter.REMOVED) acts += CardSheet.Action("Przywróć aplikację", PlayerIcon.REFRESH) { run(a, "Przywrócono: $name", listOf(DeviceTools.restore(pkg))) }
        else {
            acts += CardSheet.Action("Uruchom", PlayerIcon.PLAY) { run(a, name, listOf(DeviceTools.launch(pkg))) }
            acts += CardSheet.Action("Wymuś zatrzymanie", PlayerIcon.STOP) { run(a, "Zatrzymano: $name", listOf(DeviceTools.forceStop(pkg))) }
            if (f == DeviceTools.Filter.DISABLED) acts += CardSheet.Action("Włącz aplikację", PlayerIcon.CHECK) { run(a, "Włączono: $name", listOf(DeviceTools.enable(pkg))) }
            else if (!self) acts += CardSheet.Action("Wyłącz aplikację", PlayerIcon.CLOSE, "Znika z systemu, dane zostają – można włączyć ponownie") {
                confirm(a, "Wyłącz: $name", "Wyłączyć aplikację $pkg?$warn") { run(a, "Wyłączono: $name", listOf(DeviceTools.disable(pkg))) } }
            if (!self) acts += CardSheet.Action("Odinstaluj", PlayerIcon.TRASH) {
                confirm(a, "Odinstaluj: $name", "Odinstalować $pkg?$warn") { run(a, "Odinstalowano: $name", listOf(DeviceTools.uninstall(pkg))) } }
            if (!self) acts += CardSheet.Action("Wyczyść dane i pamięć podręczną", PlayerIcon.TRASH, "Aplikacja wraca do stanu po instalacji") {
                confirm(a, "Wyczyść dane: $name", "Usunąć wszystkie dane aplikacji $pkg (loginy, ustawienia)? Tego nie da się cofnąć.") { run(a, "Dane usunięte: $name", listOf(DeviceTools.clearData(pkg))) } }
            acts += CardSheet.Action("Uprawnienia", PlayerIcon.SETTINGS) { permissions(a, pkg, name) }
            acts += CardSheet.Action("Kopia pliku APK", PlayerIcon.SHARE, DeviceTools.BACKUP_DIR.removePrefix("/sdcard/")) { run(a, "Kopia: $name", listOf(DeviceTools.backup(pkg)), show = true, readMs = 60_000) }
        }
        acts += CardSheet.Action("Informacje", PlayerIcon.EYE, "$pkg • wersja ${p.versionCode}" + (if (p.installer.isNotBlank()) " • z: ${p.installer}" else "")) { run(a, name, listOf(DeviceTools.info(pkg)), show = true) }
        CardSheet.actions(a, name, acts, pkg)
    }

    private fun permissions(a: Activity, pkg: String, name: String) {
        fun ask(title: String, cmd: (String) -> String) = Dialogs.input(a, title, "android.permission.", hint = "np. android.permission.WRITE_EXTERNAL_STORAGE") { t ->
            val perm = DeviceTools.safe(t); if (perm == null) toast(a, "Niepoprawna nazwa uprawnienia") else run(a, "$name: $perm", listOf(cmd(perm))) }
        Dialogs.menu(a, "Uprawnienia: $name", listOf(
            "Pokaż nadane uprawnienia" to { run(a, "Nadane: $name", listOf(DeviceTools.granted(pkg)), show = true) },
            "Nadaj dostęp do pamięci (odczyt i zapis, także USB)" to { run(a, "Dostęp do pamięci: $name", listOf(
                DeviceTools.grant(pkg, "android.permission.READ_EXTERNAL_STORAGE") + "; " + DeviceTools.grant(pkg, "android.permission.WRITE_EXTERNAL_STORAGE") + "; appops set $pkg MANAGE_EXTERNAL_STORAGE allow; echo ok")) },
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
