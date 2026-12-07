package pl.iptv.tv.data

import org.junit.Assert.*
import org.junit.Test

/** (Po 7.45) „Narzędzia urządzenia (ADB)” – rozbudowa: ekran, strefa, klawiatura, launcher, diagnostyka, pilot (czyste funkcje). */
class V751DeviceToolsTest {
    private val D = DeviceTools

    @Test fun displaySizeAndOutputModes() {
        assertEquals("1920x1080" to "1280x720", D.parseSize("Physical size: 1920x1080\nOverride size: 1280x720"))
        assertEquals("1920x1080" to "1920x1080", D.parseSize("Physical size: 1920x1080"))
        assertEquals("wm size 1280x720", D.size(1280, 720)); assertNull(D.size(100, 100)); assertNull(D.size(9000, 2160))
        assertTrue(D.SIZES.all { D.size(it.first, it.second) != null })
        val out = "mSupportedModes=[{id=1, width=3840, height=2160, fps=60.000004, vsync=60.0}, {id=2, width=3840, height=2160, fps=50.0}, " +
            "{id=3, width=1920, height=1080, fps=59.94006}, {id=4, width=1920, height=1080, fps=60.000004}, {id=5, width=3840, height=2160, fps=60.0}]"
        val m = D.parseModes(out)
        assertEquals(listOf("3840 × 2160 • 60 Hz", "3840 × 2160 • 50 Hz", "1920 × 1080 • 60 Hz", "1920 × 1080 • 59.94 Hz"), m.map { it.label })
        assertTrue(D.setMode(m[1]).startsWith("cmd display set-user-preferred-display-mode 3840 2160 50"))
        assertTrue(D.parseModes("brak").isEmpty())
    }

    @Test fun timezoneKeyboardAndHomeAreValidated() {
        assertEquals("cmd alarm set-timezone Europe/Warsaw", D.timezone(" Europe/Warsaw ")); assertEquals("cmd alarm set-timezone UTC", D.timezone("UTC"))
        for (bad in listOf("Europe/Warsaw; reboot", "a b", "", "\$(id)", "../x")) assertNull(bad, D.timezone(bad))
        assertTrue(D.TIMEZONES.all { D.timezone(it) != null })
        val homes = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\ncom.google.android.tvlauncher/.MainActivity\n" +
            "priority=0\npl.iptv.tv/.HomeActivity\ncom.google.android.tvlauncher/.MainActivity\nbad;rm/x"
        assertEquals(listOf("com.google.android.tvlauncher/.MainActivity", "pl.iptv.tv/.HomeActivity"), D.parseComponents(homes))
        assertEquals("cmd package set-home-activity 'pl.iptv.tv/.HomeActivity'", D.setHome("pl.iptv.tv/.HomeActivity"))
        assertNull(D.setHome("pl.iptv.tv")); assertNull(D.imeSet("a/b c"))
        assertEquals("ime enable 'com.x/.Ime\$Service'; ime set 'com.x/.Ime\$Service'", D.imeSet("com.x/.Ime\$Service"))
    }

    @Test fun diagnosticsAreParsed() {
        val mem = "MemTotal:        1982464 kB\nMemFree:          102400 kB\nMemAvailable:     819200 kB\nBuffers: 1 kB"
        assertEquals(1936L to 800L, D.parseMem(mem)); assertEquals("Wolne: 800 MB z 1936 MB (41 %)", D.memLabel(mem)); assertEquals("–", D.memLabel(""))
        val th = "Temperature{mValue=47.5, mType=0, mName=CPU, mStatus=0}\nTemperature{mValue=-1.0, mType=3, mName=SKIN, mStatus=0}\n" +
            "cpu-thermal 52000\ngpu 49\nCPU 61000\nbroken 999999\nsome text here"
        assertEquals(listOf("cpu-thermal" to 52f, "gpu" to 49f, "CPU" to 47.5f), D.parseThermal(th))
        assertEquals("cpu-thermal: 52.0 °C\ngpu: 49.0 °C\nCPU: 47.5 °C", D.thermalText(th)); assertEquals("", D.thermalText("nic"))
        assertEquals("adb connect 192.168.1.50:5555", D.adbHint("wlan0 192.168.1.50/24", "")); assertEquals("adb connect 10.0.0.2:5556", D.adbHint("eth0 10.0.0.2/8\nwlan0 192.168.1.5/24", "5556\n"))
        assertNull(D.adbHint("", "5555"))
        val text = D.labeled(D.NET, listOf("wlan0 192.168.1.50/24\neth0 10.0.0.2/8", ""), firstLine = false)
        assertTrue(text.startsWith("Adresy IP: wlan0 192.168.1.50/24; eth0 10.0.0.2/8\nBrama: –")); assertEquals(D.NET.size, text.lines().size)
        assertEquals("ping -c 4 -W 2 8.8.8.8 2>&1 | tail -4", D.ping("8.8.8.8")); assertNull(D.ping("8.8.8.8; reboot"))
        assertTrue(D.logcat("20261204-101010").contains("/sdcard/Download/diptv-logcat-20261204-101010.txt"))
        val rep = D.report("s", "pl.iptv.tv")!!
        assertTrue(rep.contains("dumpsys gfxinfo pl.iptv.tv")); assertTrue(rep.contains("diptv-raport-s.txt")); assertNull(D.report("s", "a;b"))
    }

    @Test fun remoteKeysScreensLinksAndAppCommands() {
        assertEquals("sleep 1; input keyevent 3", D.key(3)); assertNull(D.key(0)); assertNull(D.key(5000))
        assertTrue(D.KEYS.all { D.key(it.second) != null }); assertEquals(D.KEYS.size, D.KEYS.map { it.second }.toSet().size)
        assertTrue(D.SCREENS.all { D.screen(it.second) != null }); assertEquals("am start -a android.settings.HOME_SETTINGS", D.screen("android.settings.HOME_SETTINGS"))
        assertNull(D.screen("x; reboot"))
        assertEquals("am start -a android.intent.action.VIEW -d 'https://example.com/a?b=1&c=2'", D.openUrl(" https://example.com/a?b=1&c=2 "))
        assertEquals("am start -a android.intent.action.VIEW -d 'market://details?id=org.videolan.vlc'", D.openUrl("market://details?id=org.videolan.vlc"))
        assertNull(D.openUrl("example.com")); assertNull(D.openUrl("https://a b")); assertTrue(D.openUrl("x:it's")!!.endsWith("'x:it'\\''s'"))
        assertEquals(3, D.background("com.x", true).size); assertTrue(D.background("com.x", true).first().endsWith("+com.x")); assertTrue(D.background("com.x", false).first().endsWith("-com.x"))
        assertEquals("cmd appops set com.x SYSTEM_ALERT_WINDOW allow", D.setOp("com.x", "SYSTEM_ALERT_WINDOW", true)); assertTrue(D.setOp("com.x", "WRITE_SETTINGS", false).endsWith(" deny"))
        assertEquals("svc bluetooth disable", D.bluetooth(false))
        assertEquals(D.SETTINGS.size, D.SETTINGS.map { it.key }.toSet().size)
        for (k in listOf("cec", "stayon", "matchfps", "surround", "h24", "pointer")) assertNotNull(k, D.setting(k))
        assertEquals(listOf("settings put global hdmi_control_enabled 0"), D.setting("cec")!!.write("0")); assertEquals(1, D.indexOf(D.setting("stayon")!!, "7"))
        assertEquals(1, D.indexOf(D.setting("autotime")!!, "null"))
    }
}
