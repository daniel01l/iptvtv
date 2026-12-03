package pl.iptv.tv.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * (Po 7.42) „Narzędzia urządzenia (ADB)” – zarządzanie tym samym urządzeniem z poziomu aplikacji przez lokalne debugowanie
 * ([LocalAdb]; wymaga włączonego „Debugowania USB” i jednorazowej zgody w oknie systemu): aplikacje (lista, wyłączanie,
 * odinstalowanie, dane, uprawnienia, kopia APK, instalacja z pliku / adresu), ustawienia systemu niedostępne w menu boxa
 * (animacje, wygaszanie, czcionka, gęstość, prywatny DNS, serwer czasu…), optymalizacja, zrzut / nagranie ekranu, restart,
 * konsola poleceń. Tu wyłącznie budowa poleceń i odczyt wyników (czyste funkcje – testy); okna w `ui/DeviceToolsUi`.
 */
object DeviceTools {
    const val TITLE = "Narzędzia urządzenia (ADB)"
    const val SELF = "pl.iptv.tv"
    const val BACKUP_DIR = "/sdcard/Download/D-iptv-kopia"
    const val TMP_APK = "/data/local/tmp/diptv_install.apk"
    const val LONG_READ_MS = 180_000
    const val ADGUARD_DNS = "dns.adguard-dns.com"

    private val SAFE = Regex("[A-Za-z0-9._]+")
    /** Nazwa pakietu / uprawnienia bezpieczna do wstawienia w polecenie; null – odrzucona. */
    fun safe(s: String): String? = s.trim().takeIf { SAFE.matches(it) && it.length <= 200 }
    private val HOST = Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")
    /** Nazwa serwera (litery, cyfry, kropki, myślniki); null – odrzucona. */
    fun host(s: String): String? = s.trim().lowercase().takeIf { HOST.matches(it) && it.length <= 253 }
    /** Dowolny tekst jako jeden argument powłoki. */
    fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    // ---------------- aplikacje ----------------

    data class Pkg(val name: String, val versionCode: Long = 0, val installer: String = "")

    enum class Filter(val label: String, val flags: String) {
        USER("Aplikacje użytkownika", "-3"), PLAY("Tylko ze Sklepu Play", "-3"), SIDE("Tylko spoza Sklepu Play", "-3"),
        SYSTEM("Aplikacje systemowe", "-s"), DISABLED("Wyłączone aplikacje", "-d"), REMOVED("Odinstalowane systemowe (do przywrócenia)", "-s -u")
    }

    const val PLAY_STORE = "com.android.vending"

    fun listCommand(f: Filter) = "pm list packages ${f.flags} -i --show-versioncode"

    /** Wiersze `package:<nazwa> versionCode:<n>  installer=<pakiet>` (pola opcjonalne, kolejność dowolna). */
    fun parsePackages(out: String): List<Pkg> = out.lineSequence().mapNotNull { line ->
        val l = line.trim()
        if (!l.startsWith("package:")) return@mapNotNull null
        val name = safe(l.removePrefix("package:").substringBefore(' ').substringAfterLast('=')) ?: return@mapNotNull null
        val vc = Regex("versionCode:(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val inst = Regex("installer=(\\S+)").find(l)?.groupValues?.get(1)?.takeIf { it != "null" }.orEmpty()
        Pkg(name, vc, inst)
    }.distinctBy { it.name }.sortedBy { it.name }.toList()

    /** Filtr po źródle instalacji; [present] – pakiety obecne (dla [Filter.REMOVED]: zostają tylko nieobecne). */
    fun filter(list: List<Pkg>, f: Filter, present: Set<String> = emptySet()): List<Pkg> = when (f) {
        Filter.PLAY -> list.filter { it.installer == PLAY_STORE }
        Filter.SIDE -> list.filter { it.installer != PLAY_STORE }
        Filter.REMOVED -> list.filter { it.name !in present }
        else -> list
    }

    fun launch(p: String) = "monkey -p $p -c android.intent.category.LEANBACK_LAUNCHER 1 >/dev/null 2>&1 || monkey -p $p -c android.intent.category.LAUNCHER 1"
    fun forceStop(p: String) = "am force-stop $p"
    fun disable(p: String) = "pm disable-user --user 0 $p"
    fun enable(p: String) = "pm enable $p"
    fun uninstall(p: String) = "pm uninstall --user 0 $p"
    fun restore(p: String) = "cmd package install-existing $p"
    fun clearData(p: String) = "pm clear $p"
    fun info(p: String) = "dumpsys package $p | grep -E 'versionName|versionCode|firstInstallTime|lastUpdateTime|installerPackageName|enabled=|dataDir' | head -12"
    fun granted(p: String) = "dumpsys package $p | grep 'granted=true' | sed 's/: granted=true.*//' | sort -u | head -80"
    fun grant(p: String, perm: String) = "pm grant $p $perm"
    fun revoke(p: String, perm: String) = "pm revoke $p $perm"
    fun backup(p: String) = "mkdir -p $BACKUP_DIR && f=\$(pm path $p | head -1 | cut -d: -f2) && cp \"\$f\" $BACKUP_DIR/$p.apk && ls -l $BACKUP_DIR/$p.apk"
    val backupAll = "mkdir -p $BACKUP_DIR; n=0; for p in \$(pm list packages -3 | cut -d: -f2); do f=\$(pm path \$p | head -1 | cut -d: -f2); cp \"\$f\" $BACKUP_DIR/\$p.apk && n=\$((n+1)); done; echo \"Skopiowano: \$n\"; ls $BACKUP_DIR | wc -l"
    /** Instalacja pliku APK (przez katalog tymczasowy powłoki – instalator nie czyta wprost z pamięci wspólnej). */
    fun install(path: String) = "cp ${q(path)} $TMP_APK && pm install -r $TMP_APK; rm -f $TMP_APK"
    /** Wszystkie pliki .apk z katalogu (przywracanie kopii, instalacja hurtowa). */
    fun installDir(dir: String) = "ok=0; bad=0; for f in ${q(dir.trimEnd('/'))}/*.apk; do [ -f \"\$f\" ] || continue; cp \"\$f\" $TMP_APK && pm install -r $TMP_APK >/dev/null 2>&1 && ok=\$((ok+1)) || bad=\$((bad+1)); done; rm -f $TMP_APK; echo \"Zainstalowano: \$ok, nieudane: \$bad\""
    /** Aplikacje z nadaną zgodą specjalną (appops), np. SYSTEM_ALERT_WINDOW. */
    fun withOp(op: String) = "cmd appops query-op $op allow"
    val OPS = listOf("SYSTEM_ALERT_WINDOW" to "Wyświetlanie nad innymi aplikacjami", "REQUEST_INSTALL_PACKAGES" to "Instalowanie nieznanych aplikacji",
        "MANAGE_EXTERNAL_STORAGE" to "Dostęp do wszystkich plików", "WRITE_SETTINGS" to "Modyfikowanie ustawień systemu",
        "GET_USAGE_STATS" to "Dostęp do danych o użyciu", "RUN_ANY_IN_BACKGROUND" to "Działanie w tle bez ograniczeń")

    // ---------------- ustawienia systemu ----------------

    /** Ustawienie z gotowymi wartościami: [read] – polecenie odczytu, [options] – etykieta → wartość, [write] – polecenia zapisu. */
    class Setting(val key: String, val title: String, val read: String, val options: List<Pair<String, String>>, val note: String = "", val default: String = "", val write: (String) -> List<String>)

    private fun put(ns: String, k: String) = { v: String -> listOf("settings put $ns $k $v") }

    val SETTINGS: List<Setting> = listOf(
        Setting("anim", "Szybkość animacji systemu", "settings get global animator_duration_scale",
            listOf("Wyłączone" to "0", "Szybkie (0,5×)" to "0.5", "Standardowe (1×)" to "1.0"), default = "1.0") { v ->
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale").map { "settings put global $it $v" } },
        Setting("timeout", "Wygaszacz po bezczynności", "settings get system screen_off_timeout",
            listOf("5 min" to "300000", "15 min" to "900000", "30 min" to "1800000", "1 godz." to "3600000", "2 godz." to "7200000", "Nigdy" to "2147483647"), write = put("system", "screen_off_timeout")),
        Setting("sleep", "Wyłączenie ekranu przy bezczynności", "settings get secure sleep_timeout",
            listOf("30 min" to "1800000", "1 godz." to "3600000", "4 godz." to "14400000", "8 godz." to "28800000", "24 godz." to "86400000", "Nigdy" to "-1"), write = put("secure", "sleep_timeout")),
        Setting("saver", "Wygaszacz ekranu (Ambient)", "settings get secure screensaver_enabled", listOf("Wyłączony" to "0", "Włączony" to "1"), default = "1", write = put("secure", "screensaver_enabled")),
        Setting("font", "Rozmiar czcionki systemu", "settings get system font_scale",
            listOf("Mała" to "0.85", "Standardowa" to "1.0", "Duża" to "1.15", "Bardzo duża" to "1.3"), default = "1.0", write = put("system", "font_scale")),
        Setting("rotation", "Obrót ekranu", "settings get system user_rotation", listOf("0°" to "0", "90°" to "1", "180°" to "2", "270°" to "3"), default = "0") { v ->
            listOf("settings put system accelerometer_rotation 0", "settings put system user_rotation $v") },
        Setting("location", "Lokalizacja (GPS)", "settings get secure location_mode", listOf("Wyłączona" to "0", "Włączona" to "3")) { v ->
            listOf("settings put secure location_mode $v", "cmd location set-location-enabled ${v != "0"}") },
        Setting("protect", "Google Play Protect (sprawdzanie aplikacji)", "settings get global package_verifier_user_consent", listOf("Wyłączone" to "-1", "Włączone" to "1"),
            note = "Wyłączenie zmniejsza ochronę urządzenia – tylko gdy blokuje instalację zaufanych aplikacji.") { v ->
            listOf("settings put global package_verifier_user_consent $v", "settings put global verifier_verify_adb_installs ${if (v == "1") 1 else 0}") },
        Setting("devmenu", "Menu „Opcje programisty” w ustawieniach", "settings get global development_settings_enabled", listOf("Ukryte" to "0", "Widoczne" to "1"), default = "0",
            write = put("global", "development_settings_enabled")),
    )

    fun setting(key: String) = SETTINGS.firstOrNull { it.key == key }

    /** Pozycja wartości [raw] wśród opcji (porównanie liczbowe: „1” = „1.0”; brak zapisu = [Setting.default]); -1 – wartość spoza listy. */
    fun indexOf(s: Setting, raw: String): Int {
        val r = raw.trim().let { if ((it.isEmpty() || it == "null") && s.default.isNotEmpty()) s.default else it }; val n = r.toDoubleOrNull()
        return s.options.indexOfFirst { (_, v) -> v == r || (n != null && v.toDoubleOrNull() == n) }
    }

    // prywatny DNS (blokowanie reklam na poziomie DNS), serwer czasu, gęstość
    const val DNS_READ = "echo \$(settings get global private_dns_mode) \$(settings get global private_dns_specifier)"
    fun dnsLabel(raw: String): String {
        val p = raw.trim().split(Regex("\\s+")); val mode = p.getOrNull(0).orEmpty(); val host = p.getOrNull(1).orEmpty().takeIf { it != "null" }.orEmpty()
        return when { mode == "hostname" && host.isNotBlank() -> host; mode == "off" -> "Wyłączony"; else -> "Automatyczny" }
    }
    fun dnsHost(host: String): List<String>? = host(host)?.let { listOf("settings put global private_dns_specifier $it", "settings put global private_dns_mode hostname") }
    val dnsOff = listOf("settings put global private_dns_mode off")
    val dnsAuto = listOf("settings put global private_dns_mode opportunistic")

    const val NTP_READ = "settings get global ntp_server"
    val NTP_SERVERS = listOf("pool.ntp.org", "europe.pool.ntp.org", "time.google.com", "time.android.com")
    fun ntp(host: String): String? = host(host)?.let { "settings put global ntp_server $it" }
    const val NTP_RESET = "settings delete global ntp_server"

    const val DENSITY_READ = "wm density"
    /** „Physical density: 320 / Override density: 280” → (fabryczna, bieżąca). */
    fun parseDensity(out: String): Pair<Int, Int> {
        val phys = Regex("Physical density: (\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val over = Regex("Override density: (\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: phys
        return phys to over
    }
    /** Gęstość w bezpiecznym zakresie (zbyt mała / duża potrafi uczynić interfejs nieużywalnym). */
    fun density(v: Int): String? = if (v in 120..640) "wm density $v" else null
    const val DENSITY_RESET = "wm density reset"

    // ---------------- urządzenie ----------------

    val INFO = listOf(
        "Model" to "getprop ro.product.model", "Producent" to "getprop ro.product.manufacturer", "Urządzenie" to "getprop ro.product.device",
        "Android" to "getprop ro.build.version.release", "API" to "getprop ro.build.version.sdk", "Wersja systemu" to "getprop ro.build.display.id",
        "Poprawki zabezpieczeń" to "getprop ro.build.version.security_patch", "Procesor (ABI)" to "getprop ro.product.cpu.abi",
        "Platforma" to "getprop ro.board.platform", "Numer seryjny" to "getprop ro.serialno", "Rozdzielczość" to "wm size | tail -1",
        "Gęstość" to "wm density | tail -1", "Czas pracy" to "uptime -p 2>/dev/null || uptime", "Pamięć danych" to "df -h /data | tail -1")

    fun infoText(values: List<String>): String = INFO.mapIndexed { i, (label, _) -> "$label: ${values.getOrNull(i)?.lineSequence()?.firstOrNull()?.trim().orEmpty().ifBlank { "–" }}" }.joinToString("\n")

    fun screenshot(stamp: String) = "mkdir -p /sdcard/Pictures; sleep 3; screencap -p /sdcard/Pictures/diptv-$stamp.png && echo /sdcard/Pictures/diptv-$stamp.png"
    fun record(stamp: String, seconds: Int) = "mkdir -p /sdcard/Movies; screenrecord --time-limit ${seconds.coerceIn(5, 170)} /sdcard/Movies/diptv-$stamp.mp4; echo /sdcard/Movies/diptv-$stamp.mp4"
    const val KILL_BACKGROUND = "am kill-all"
    /** (7.45) Kompilacja całej aplikacji [pkg] do kodu maszynowego (bez czekania na nocną optymalizację systemu) – płynniejszy interfejs od razu. */
    fun compile(pkg: String) = "cmd package compile -m speed -f " + safe(pkg)
    const val COMPILE_TITLE = "Przyspiesz interfejs D-iptv Player (kompilacja aplikacji)"
    const val COMPILE_NOTE = "System kompiluje aplikację dopiero po dłuższej bezczynności – do tego czasu pulpit i listy działają wolniej. Kompilacja teraz trwa 1–3 minuty; warto powtórzyć po każdej aktualizacji."
    const val TRIM_CACHES = "pm trim-caches 999G; echo ok"
    const val SLEEP = "input keyevent 223"
    const val NOTIFICATIONS = "cmd statusbar expand-notifications"
    const val SYSTEM_UPDATE = "am start -a android.settings.SYSTEM_UPDATE_SETTINGS"
    const val REBOOT = "reboot"; const val REBOOT_RECOVERY = "reboot recovery"; const val REBOOT_BOOTLOADER = "reboot bootloader"

    /** Czy wyjście polecenia wygląda na błąd (do oznaczenia ✔ / ✖). */
    fun failed(out: String) = Regex("(?im)exception|^error|unknown (command|permission|package|option)|not (found|allowed)|failure|bad argument|inaccessible|permission denial").containsMatchIn(out)

    /** Polecenia w jednym połączeniu, poza głównym wątkiem; błąd debugowania jako [Result.failure] ([LocalAdb.AdbException]). */
    suspend fun sh(c: Context, commands: List<String>, readMs: Int = LocalAdb.READ_MS, onAuthPrompt: () -> Unit = {}): Result<List<String>> =
        withContext(Dispatchers.IO) { runCatching { LocalAdb.shell(c.applicationContext, commands, readMs, onAuthPrompt) } }
}
