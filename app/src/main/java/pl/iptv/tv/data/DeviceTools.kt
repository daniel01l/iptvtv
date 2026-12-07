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

    /**
     * (Po 7.45) Ocena odinstalowania / wyłączenia aplikacji systemowej: [SAFE] – znana aplikacja dodatkowa, system działa bez niej;
     * [FORBIDDEN] – składnik, bez którego system zgłasza błędy albo nie startuje (czerwona kropka; operacja możliwa po oknie ze skutkami); [UNKNOWN] – brak pewności
     * (zależy od producenta) – bez koloru, z ostrzeżeniem jak dotąd.
     */
    enum class Safety { SAFE, UNKNOWN, FORBIDDEN }

    /** Składniki systemu – dokładne nazwy pakietów. */
    val CRITICAL: Set<String> = setOf(
        "android", "com.android.systemui", "com.android.settings", "com.android.tv.settings", "com.google.android.tv.settings",
        "com.android.shell", "com.android.phone", "com.android.server.telecom", "com.android.bluetooth", "com.google.android.bluetooth",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.inputdevices", "com.android.keychain", "com.android.certinstaller", "com.android.location.fused", "com.android.externalstorage",
        "com.google.android.gms", "com.google.android.gsf", "com.google.android.webview", "com.android.webview", "com.google.android.trichromelibrary",
        "com.android.se", "com.android.tethering", "com.google.android.tethering", "com.android.captiveportallogin", "com.google.android.captiveportallogin",
        "com.android.vpndialogs", "com.android.proxyhandler", "com.android.localtransport", "com.android.sharedstoragebackup", "com.android.dynsystem",
        "com.android.ons", "com.android.mtp", "com.android.companiondevicemanager", "com.android.statementservice", "com.android.intentresolver",
        "com.google.android.ext.services", "com.android.ext.services", "com.google.android.ext.shared", "com.android.ext.shared",
        "com.android.modulemetadata", "com.google.android.modulemetadata", "com.android.tv.frameworkpackagestubs", "com.google.android.tv.frameworkpackagestubs",
        "com.android.cts.priv.ctsshim", "com.android.cts.ctsshim", "com.android.backupconfirm", "com.android.carrierconfig", "com.android.pacprocessor",
        "com.android.nfc", "com.android.rkpdapp", "com.google.android.rkpdapp", "com.android.devicelockcontroller", "com.android.credentialmanager",
        "com.android.uwb.resources", "com.android.connectivity.resources", "com.google.android.connectivity.resources", "com.android.safetycenter.resources",
        "com.google.android.safetycenter.resources", "com.android.healthconnect.controller", "com.google.android.healthconnect.controller",
        "com.android.sdksandbox", "com.google.android.sdksandbox", "com.android.adservices.api", "com.google.android.adservices.api",
        "com.android.hotspot2.osulogin", "com.android.managedprovisioning", "com.android.storagemanager", "com.android.virtualmachine.res")
    /** Składniki systemu – początki nazw (dostawcy danych, sieć, Wi-Fi, moduły systemu). */
    val CRITICAL_PREFIXES: List<String> = listOf("com.android.providers.", "com.google.android.providers.", "com.android.networkstack", "com.google.android.networkstack",
        "com.android.wifi.", "com.google.android.wifi.", "com.android.internal.", "com.android.systemui.", "com.android.cellbroadcast", "com.google.android.cellbroadcast",
        "com.google.mainline.", "com.android.apex.", "com.android.ondevicepersonalization", "com.google.android.ondevicepersonalization", "com.android.federatedcompute", "com.google.android.federatedcompute")
    /** Aplikacje dodatkowe znane z tego, że system działa bez nich (serwisy wideo i muzyczne, przykładowe aplikacje AOSP, dodatki Google). */
    val REMOVABLE: Set<String> = setOf(
        "com.google.android.youtube.tv", "com.google.android.youtube.tvmusic", "com.google.android.youtube.tvkids", "com.google.android.youtube",
        "com.google.android.apps.youtube.music", "com.google.android.apps.youtube.kids", "com.google.android.videos", "com.google.android.play.games",
        "com.google.android.music", "com.google.android.apps.maps", "com.google.android.apps.photos", "com.google.android.apps.docs", "com.google.android.gm",
        "com.google.android.apps.tachyon", "com.google.android.talk", "com.google.android.feedback", "com.google.android.marvin.talkback",
        "com.google.android.syncadapters.calendar", "com.google.android.syncadapters.contacts", "com.google.android.tv.bugreportsender",
        "com.google.android.apps.books", "com.google.android.apps.magazines", "com.google.android.apps.podcasts", "com.google.android.keep",
        "com.google.android.calendar", "com.google.android.apps.wellbeing", "com.google.ar.core", "com.google.android.projection.gearhead",
        "com.netflix.ninja", "com.netflix.mediaclient", "com.netflix.partner.activation", "com.amazon.amazonvideo.livingroom", "com.amazon.avod.thirdpartyclient",
        "com.disney.disneyplus", "com.spotify.tv.android", "com.spotify.music", "com.plexapp.android", "tv.twitch.android.app", "com.wbd.stream", "com.hbo.hbonow",
        "com.apple.atve.androidtv.appletv", "com.rakuten.tv", "tv.pluto.android", "com.tubitv", "com.dazn", "com.viaplay.android", "com.skyshowtime.skyshowtime.google",
        "pl.tvn.player.tv", "pl.cyfrowypolsat.cpgo", "pl.redefine.ipla", "com.canal.android.canal", "com.facebook.katana", "com.facebook.system",
        "com.facebook.appmanager", "com.facebook.services", "com.instagram.android", "com.tiktok.tv", "com.zhiliaoapp.musically",
        "com.android.printspooler", "com.android.bips", "com.android.dreams.basic", "com.android.dreams.phototable", "com.android.egg",
        "com.android.wallpaper.livepicker", "com.android.bookmarkprovider", "com.android.htmlviewer", "com.android.traceur", "com.android.calendar",
        "com.android.email", "com.android.music", "com.android.gallery3d", "com.android.browser", "com.android.chrome", "com.android.stk",
        "com.android.calculator2", "com.android.deskclock", "com.android.soundrecorder", "com.android.camera2", "com.android.quicksearchbox",
        "com.android.wallpaper.livepicker", "com.android.musicfx", "com.android.galaxy4", "com.android.noisefield", "com.android.phasebeam", "com.android.magicsmoke")

    fun safety(pkg: String): Safety = when {
        pkg == SELF || pkg in CRITICAL || CRITICAL_PREFIXES.any { pkg.startsWith(it) } -> Safety.FORBIDDEN
        pkg in REMOVABLE -> Safety.SAFE
        else -> Safety.UNKNOWN
    }
    const val SAFE_COLOR = 0xFF2ECC71.toInt()
    const val FORBIDDEN_COLOR = 0xFFE53935.toInt()
    const val SAFE_NOTE = "odinstalowanie bezpieczne dla systemu"
    const val FORBIDDEN_NOTE = "nie odinstalowywać – składnik systemu"
    const val FORBIDDEN_TEXT = "UWAGA: ta aplikacja jest oznaczona czerwoną kropką jako składnik systemu. Możliwe skutki: komunikaty o błędach i zamykanie się aplikacji, " +
        "niedziałające ustawienia, sieć, Bluetooth, instalowanie aplikacji albo ekran główny, a w najgorszym razie urządzenie nie uruchomi się poprawnie " +
        "i potrzebne będzie przywrócenie ustawień fabrycznych. Jeśli urządzenie nadal działa, aplikację przywrócisz w grupie „Odinstalowane systemowe” albo „Wyłączone”. " +
        "Najpierw zrób kopię pliku APK."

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
    private val ON_OFF = listOf("Wyłączone" to "0", "Włączone" to "1")
    private val ON_OFF7 = listOf("Wyłączone" to "0", "Włączone" to "7")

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
        // (po 7.45) ustawienia przydatne na różnych boxach / telewizorach – często ukryte w menu producenta
        Setting("stayon", "Nie wygaszaj ekranu podczas zasilania", "settings get global stay_on_while_plugged_in", ON_OFF7, default = "0", write = put("global", "stay_on_while_plugged_in")),
        Setting("cec", "Sterowanie przez HDMI (CEC)", "settings get global hdmi_control_enabled", ON_OFF, write = put("global", "hdmi_control_enabled")),
        Setting("cecoff", "Wyłączaj telewizor razem z urządzeniem (CEC)", "settings get global hdmi_control_auto_device_off_enabled", ON_OFF, write = put("global", "hdmi_control_auto_device_off_enabled")),
        Setting("cecwake", "Włączaj telewizor razem z urządzeniem (CEC)", "settings get global hdmi_control_auto_wakeup_enabled", ON_OFF, write = put("global", "hdmi_control_auto_wakeup_enabled")),
        Setting("matchfps", "Dopasowanie odświeżania ekranu do treści", "settings get secure match_content_frame_rate",
            listOf("Nigdy" to "0", "Tylko bez mrugnięcia ekranu" to "1", "Zawsze" to "2"), note = "Android 12 i nowsze; działa tylko w aplikacjach, które o to proszą.", write = put("secure", "match_content_frame_rate")),
        Setting("surround", "Dźwięk przestrzenny (Dolby / DTS)", "settings get global encoded_surround_output",
            listOf("Automatycznie" to "0", "Nigdy" to "1", "Zawsze" to "2"), default = "0", write = put("global", "encoded_surround_output")),
        Setting("h24", "Format godziny", "settings get system time_12_24", listOf("12-godzinny" to "12", "24-godzinny" to "24"), write = put("system", "time_12_24")),
        Setting("autotime", "Automatyczna data i godzina (z sieci)", "settings get global auto_time", ON_OFF, default = "1", write = put("global", "auto_time")),
        Setting("captions", "Napisy systemowe (ułatwienia dostępu)", "settings get secure accessibility_captioning_enabled", ON_OFF, default = "0", write = put("secure", "accessibility_captioning_enabled")),
        Setting("wifiscan", "Skanowanie Wi-Fi w tle", "settings get global wifi_scan_always_enabled", ON_OFF, write = put("global", "wifi_scan_always_enabled")),
        Setting("pointer", "Szybkość wskaźnika (mysz, pilot z kursorem)", "settings get system pointer_speed",
            listOf("Wolny" to "-4", "Standardowy" to "0", "Szybki" to "4", "Bardzo szybki" to "7"), default = "0", write = put("system", "pointer_speed")),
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

    // ---------------- (po 7.45) ekran: rozdzielczość interfejsu, tryb HDMI ----------------

    const val SIZE_READ = "wm size"
    /** „Physical size: 1920x1080 / Override size: 1280x720” → (fabryczna, bieżąca). */
    fun parseSize(out: String): Pair<String, String> {
        val phys = Regex("Physical size: (\\d+x\\d+)").find(out)?.groupValues?.get(1).orEmpty()
        val over = Regex("Override size: (\\d+x\\d+)").find(out)?.groupValues?.get(1) ?: phys
        return phys to over
    }
    val SIZES = listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160)
    /** Rozdzielczość rysowania interfejsu w bezpiecznym zakresie; null – odrzucona. */
    fun size(w: Int, h: Int): String? = if (w in 640..7680 && h in 360..4320) "wm size ${w}x$h" else null
    const val SIZE_RESET = "wm size reset"

    data class Mode(val w: Int, val h: Int, val fps: Float) {
        val label: String get() = "$w × $h • " + (if (kotlin.math.abs(fps - Math.round(fps)) < 0.01f) Math.round(fps).toString() else String.format(java.util.Locale.US, "%.2f", fps)) + " Hz"
    }
    const val MODES_READ = "dumpsys display | grep -m3 -i 'supportedModes'"
    /** Tryby wyjścia obrazu z `dumpsys display` (bez powtórzeń, od największego). */
    fun parseModes(out: String): List<Mode> = Regex("width=(\\d+), height=(\\d+), fps=([0-9.]+)").findAll(out).mapNotNull { m ->
        val w = m.groupValues[1].toIntOrNull(); val h = m.groupValues[2].toIntOrNull(); val f = m.groupValues[3].toFloatOrNull()
        if (w == null || h == null || f == null || w < 320 || f < 10f) null else Mode(w, h, f)
    }.distinctBy { it.label }.sortedWith(compareByDescending<Mode> { it.w * it.h }.thenByDescending { it.fps }).toList()
    /** Wymuszony tryb wyjścia obrazu (Android 13+). */
    fun setMode(m: Mode) = "cmd display set-user-preferred-display-mode ${m.w} ${m.h} ${m.fps}"
    const val MODE_CLEAR = "cmd display clear-user-preferred-display-mode"

    // ---------------- strefa czasowa, klawiatura, ekran główny ----------------

    const val TZ_READ = "getprop persist.sys.timezone"
    val TIMEZONES = listOf("Europe/Warsaw", "Europe/London", "Europe/Berlin", "Europe/Kyiv", "America/New_York", "UTC")
    private val TZ = Regex("[A-Za-z_]+(/[A-Za-z0-9_+-]+){0,2}")
    fun timezone(tz: String): String? = tz.trim().takeIf { TZ.matches(it) && it.length <= 60 }?.let { "cmd alarm set-timezone $it" }

    private val COMPONENT = Regex("[A-Za-z0-9._]+/[A-Za-z0-9._$]+")
    /** Nazwa składnika „pakiet/klasa”; null – odrzucona. */
    fun component(s: String): String? = s.trim().takeIf { COMPONENT.matches(it) && it.length <= 300 }
    /** Wiersze będące nazwami składników (reszta wyjścia pomijana), bez powtórzeń. */
    fun parseComponents(out: String): List<String> = out.lineSequence().mapNotNull { component(it) }.distinct().toList()

    const val IME_LIST = "ime list -s -a"
    const val IME_CURRENT = "settings get secure default_input_method"
    fun imeSet(id: String): String? = component(id)?.let { "ime enable ${q(it)}; ime set ${q(it)}" }

    const val HOME_LIST = "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
    const val HOME_CURRENT = "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1"
    fun setHome(comp: String): String? = component(comp)?.let { "cmd package set-home-activity ${q(it)}" }

    // ---------------- aplikacja: działanie w tle, zgody specjalne, ekran systemu ----------------

    fun appSettings(p: String) = "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:$p"
    /** Działanie w tle: bez ograniczeń (wyjątek od oszczędzania energii) albo ograniczone. */
    fun background(p: String, free: Boolean): List<String> = if (free)
        listOf("dumpsys deviceidle whitelist +$p", "cmd appops set $p RUN_ANY_IN_BACKGROUND allow", "am set-standby-bucket $p active")
    else listOf("dumpsys deviceidle whitelist -$p", "cmd appops set $p RUN_ANY_IN_BACKGROUND ignore", "am set-standby-bucket $p rare")
    fun setOp(p: String, op: String, allow: Boolean) = "cmd appops set $p $op " + (if (allow) "allow" else "deny")
    fun ops(p: String) = "cmd appops get $p | head -40"

    // ---------------- pilot, ekrany systemu, łączność ----------------

    val KEYS = listOf("Ekran główny (HOME)" to 3, "Wstecz" to 4, "Menu" to 82, "Ustawienia systemu" to 176, "Źródła / wejścia TV" to 178,
        "Ostatnie aplikacje" to 187, "Wycisz" to 164, "Głośniej" to 24, "Ciszej" to 25, "Zasilanie" to 26, "Asystent głosowy" to 231,
        "Informacje" to 165, "Przewodnik po programach" to 172, "Odtwórz / pauza" to 85)
    /** Klawisz z opóźnieniem (okno narzędzi zdąży się zamknąć). */
    fun key(code: Int): String? = if (code in 1..320) "sleep 1; input keyevent $code" else null

    /** Ekrany ustawień systemu – także te, których producent nie pokazuje w swoim menu. */
    val SCREENS = listOf("Ustawienia Androida" to "android.settings.SETTINGS", "Wi-Fi" to "android.settings.WIFI_SETTINGS", "Bluetooth" to "android.settings.BLUETOOTH_SETTINGS",
        "Data i godzina" to "android.settings.DATE_SETTINGS", "Język" to "android.settings.LOCALE_SETTINGS", "Klawiatury" to "android.settings.INPUT_METHOD_SETTINGS",
        "Ekran" to "android.settings.DISPLAY_SETTINGS", "Dźwięk" to "android.settings.SOUND_SETTINGS", "Pamięć" to "android.settings.INTERNAL_STORAGE_SETTINGS",
        "Wszystkie aplikacje" to "android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS", "Aplikacje domyślne" to "android.settings.MANAGE_DEFAULT_APPS_SETTINGS",
        "Ekran główny (wybór launchera)" to "android.settings.HOME_SETTINGS", "Instalowanie nieznanych aplikacji" to "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
        "Wyświetlanie nad innymi aplikacjami" to "android.settings.action.MANAGE_OVERLAY_PERMISSION", "Ułatwienia dostępu" to "android.settings.ACCESSIBILITY_SETTINGS",
        "Napisy" to "android.settings.CAPTIONING_SETTINGS", "Wygaszacz ekranu" to "android.settings.DREAM_SETTINGS", "Przesyłanie ekranu (Cast)" to "android.settings.CAST_SETTINGS",
        "VPN" to "android.settings.VPN_SETTINGS", "Prywatność" to "android.settings.PRIVACY_SETTINGS", "Opcje programisty" to "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
        "Informacje o urządzeniu" to "android.settings.DEVICE_INFO_SETTINGS")
    fun screen(action: String): String? = safe(action)?.let { "am start -a $it" }
    private val URL = Regex("[a-zA-Z][a-zA-Z0-9+.-]*:\\S+")
    /** Otwarcie adresu / linku w aplikacji, która go obsługuje. */
    fun openUrl(url: String): String? = url.trim().takeIf { URL.matches(it) && it.length <= 2000 }?.let { "am start -a android.intent.action.VIEW -d ${q(it)}" }
    fun bluetooth(on: Boolean) = "svc bluetooth " + (if (on) "enable" else "disable")

    // ---------------- diagnostyka ----------------

    /** Etykieta → wartość; [firstLine] – tylko pierwszy wiersz wyjścia, inaczej wiersze połączone. */
    fun labeled(pairs: List<Pair<String, String>>, values: List<String>, firstLine: Boolean = true): String = pairs.mapIndexed { i, (label, _) ->
        val lines = values.getOrNull(i).orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        "$label: " + (if (firstLine) lines.firstOrNull().orEmpty() else lines.joinToString("; ")).ifBlank { "–" }
    }.joinToString("\n")

    const val MEM_READ = "cat /proc/meminfo | head -8"
    const val MEM_TOP = "dumpsys meminfo | sed -n '/Total PSS by process/,/Total PSS by OOM/p' | head -14"
    const val CPU_TOP = "top -b -n 1 -m 10 2>/dev/null | tail -n 12"
    /** `/proc/meminfo` → (całość, dostępne) w MB. */
    fun parseMem(out: String): Pair<Long, Long> {
        fun kb(k: String) = Regex("(?m)^$k:\\s+(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        return kb("MemTotal") / 1024 to (kb("MemAvailable").takeIf { it > 0 } ?: kb("MemFree")) / 1024
    }
    fun memLabel(out: String): String = parseMem(out).let { (t, a) -> if (t <= 0) "–" else "Wolne: $a MB z $t MB (${a * 100 / t} %)" }

    const val THERMAL_READ = "dumpsys thermalservice 2>/dev/null | grep 'Temperature{' | head -30; for z in /sys/class/thermal/thermal_zone*; do echo \"\$(cat \$z/type 2>/dev/null) \$(cat \$z/temp 2>/dev/null)\"; done 2>/dev/null"
    /** Czujniki temperatury (usługa systemu albo strefy jądra) → nazwa, °C; od najcieplejszego, bez powtórzeń i bzdurnych odczytów. */
    fun parseThermal(out: String): List<Pair<String, Float>> {
        val svc = Regex("mValue=(-?[0-9.]+).*?mName=([^,}]+)"); val zone = Regex("^(\\S+)\\s+(-?\\d+)$")
        return out.lineSequence().mapNotNull { raw ->
            val l = raw.trim()
            svc.find(l)?.let { m -> m.groupValues[1].toFloatOrNull()?.let { m.groupValues[2].trim() to it } }
                ?: zone.find(l)?.let { m -> m.groupValues[2].toFloatOrNull()?.let { v -> m.groupValues[1] to (if (kotlin.math.abs(v) > 200f) v / 1000f else v) } }
        }.filter { it.second > 0f && it.second < 150f }.distinctBy { it.first }.sortedByDescending { it.second }.toList()
    }
    fun thermalText(out: String): String = parseThermal(out).take(12).joinToString("\n") { (n, v) -> "$n: ${String.format(java.util.Locale.US, "%.1f", v)} °C" }

    val NET = listOf("Adresy IP" to "ip -o -4 addr show scope global | awk '{print \$2\" \"\$4}'", "Brama" to "ip route | grep -m1 default | awk '{print \$3\" (\"\$5\")\"}'",
        "DNS" to "dumpsys connectivity | grep -m1 -o 'DnsAddresses: \\[[^]]*\\]'", "Wi-Fi" to "cmd wifi status 2>/dev/null | head -4",
        "Port debugowania" to "getprop service.adb.tcp.port")
    /** Polecenie do wpisania na komputerze w tej samej sieci; null – brak adresu. */
    fun adbHint(ips: String, port: String): String? {
        val ip = Regex("(\\d{1,3}(\\.\\d{1,3}){3})/").find(ips)?.groupValues?.get(1) ?: return null
        return "adb connect $ip:" + (port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555)
    }
    fun ping(target: String): String? = host(target)?.let { "ping -c 4 -W 2 $it 2>&1 | tail -4" }
    const val STORAGE = "df -h /data /sdcard /storage/* /mnt/media_rw/* 2>/dev/null | sort -u"

    /** Ostatnie wpisy dziennika systemu do pliku w Download (do wysłania przy zgłoszeniu błędu). */
    fun logcat(stamp: String) = "mkdir -p /sdcard/Download; f=/sdcard/Download/diptv-logcat-$stamp.txt; logcat -d -t 4000 > \$f 2>&1; ls -l \$f"
    /** Raport aplikacji [pkg]: urządzenie, pamięć, czasy klatek, dziennik procesu – jeden plik w Download. */
    fun report(stamp: String, pkg: String): String? = safe(pkg)?.let { p ->
        "mkdir -p /sdcard/Download; f=/sdcard/Download/diptv-raport-$stamp.txt; { echo '== device'; getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release; getprop ro.board.platform; " +
            "echo '== package'; dumpsys package $p | grep -m2 -E 'versionName|versionCode'; echo '== display'; wm size; wm density; echo '== meminfo'; dumpsys meminfo $p | head -40; " +
            "echo '== gfxinfo'; dumpsys gfxinfo $p | head -70; echo '== logcat'; logcat -d -t 3000 --pid=\$(pidof $p | cut -d' ' -f1); } > \$f 2>&1; ls -l \$f" }

    /** Czy wyjście polecenia wygląda na błąd (do oznaczenia ✔ / ✖). */
    fun failed(out: String) = Regex("(?im)exception|^error|unknown (command|permission|package|option)|not (found|allowed)|failure|bad argument|inaccessible|permission denial").containsMatchIn(out)

    /** Polecenia w jednym połączeniu, poza głównym wątkiem; błąd debugowania jako [Result.failure] ([LocalAdb.AdbException]). */
    suspend fun sh(c: Context, commands: List<String>, readMs: Int = LocalAdb.READ_MS, onAuthPrompt: () -> Unit = {}): Result<List<String>> =
        withContext(Dispatchers.IO) { runCatching { LocalAdb.shell(c.applicationContext, commands, readMs, onAuthPrompt) } }
}
