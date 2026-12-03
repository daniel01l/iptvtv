package pl.iptv.tv.data

import org.junit.Assert.*
import org.junit.Test

/** (Po 7.42) „Narzędzia urządzenia (ADB)”: budowa poleceń, odczyt list pakietów i ustawień (czyste funkcje). */
class V748DeviceToolsTest {
    private val D = DeviceTools

    @Test fun packageListIsParsedAndFilteredBySource() {
        val out = """
            package:com.netflix.ninja versionCode:1234  installer=com.android.vending
            package:org.videolan.vlc versionCode:13050  installer=null
            package:com.teamsmart.videomanager.tv versionCode:2100
            WARNING: linker something
            package:bad;rm -rf / versionCode:1
        """.trimIndent()
        val l = D.parsePackages(out)
        assertEquals(listOf("com.netflix.ninja", "com.teamsmart.videomanager.tv", "org.videolan.vlc"), l.map { it.name })
        assertEquals(1234L, l.first().versionCode); assertEquals("com.android.vending", l.first().installer); assertEquals("", l.last().installer)
        assertEquals(listOf("com.netflix.ninja"), D.filter(l, DeviceTools.Filter.PLAY).map { it.name })
        assertEquals(2, D.filter(l, DeviceTools.Filter.SIDE).size)
        assertEquals(listOf("org.videolan.vlc"), D.filter(l, DeviceTools.Filter.REMOVED, setOf("com.netflix.ninja", "com.teamsmart.videomanager.tv")).map { it.name })
        assertEquals("pm list packages -3 -i --show-versioncode", D.listCommand(DeviceTools.Filter.USER))
        assertTrue(D.listCommand(DeviceTools.Filter.REMOVED).contains("-u"))
    }

    @Test fun unsafeNamesNeverReachTheShell() {
        assertEquals("com.example.app", D.safe(" com.example.app ")); assertEquals("android.permission.CAMERA", D.safe("android.permission.CAMERA"))
        for (bad in listOf("a b", "a;reboot", "a\$(id)", "a`id`", "a|b", "a&b", "", "a/b", "a'b")) assertNull(bad, D.safe(bad))
        assertEquals("'/sdcard/My Files/it'\\''s.apk'", D.q("/sdcard/My Files/it's.apk"))
        assertTrue(D.install("/sdcard/a b.apk").startsWith("cp '/sdcard/a b.apk' ${D.TMP_APK} && pm install -r"))
        assertTrue(D.installDir("/sdcard/Download/").contains("'/sdcard/Download'/*.apk"))
        assertNull(D.dnsHost("dns.example.com; reboot")); assertNull(D.ntp("x y"))
        assertEquals(listOf("settings put global private_dns_specifier dns.adguard-dns.com", "settings put global private_dns_mode hostname"), D.dnsHost(" DNS.adguard-dns.com "))
        assertNull(D.density(50)); assertNull(D.density(900)); assertEquals("wm density 280", D.density(280))
    }

    @Test fun settingsReadWriteAndCurrentValue() {
        val anim = D.setting("anim")!!
        assertEquals(3, anim.write("0.5").size); assertTrue(anim.write("0.5").all { it.endsWith(" 0.5") && it.startsWith("settings put global ") })
        assertEquals(2, D.indexOf(anim, "1")); assertEquals(2, D.indexOf(anim, "1.0\n")); assertEquals(1, D.indexOf(anim, "0.5")); assertEquals(2, D.indexOf(anim, "null")); assertEquals(-1, D.indexOf(anim, "7"))
        val rot = D.setting("rotation")!!
        assertEquals(listOf("settings put system accelerometer_rotation 0", "settings put system user_rotation 2"), rot.write("2"))
        val prot = D.setting("protect")!!
        assertTrue(prot.write("-1").contains("settings put global verifier_verify_adb_installs 0")); assertTrue(prot.note.isNotBlank())
        assertEquals(D.SETTINGS.size, D.SETTINGS.map { it.key }.toSet().size)
        assertEquals("dns.adguard-dns.com", D.dnsLabel("hostname dns.adguard-dns.com")); assertEquals("Wyłączony", D.dnsLabel("off null")); assertEquals("Automatyczny", D.dnsLabel("null null"))
        assertEquals(320 to 280, D.parseDensity("Physical density: 320\nOverride density: 280")); assertEquals(320 to 320, D.parseDensity("Physical density: 320"))
    }

    @Test fun appCommandsInfoAndFailureDetection() {
        assertEquals("pm disable-user --user 0 com.x", D.disable("com.x")); assertEquals("pm uninstall --user 0 com.x", D.uninstall("com.x"))
        assertEquals("cmd package install-existing com.x", D.restore("com.x")); assertEquals("pm grant com.x android.permission.CAMERA", D.grant("com.x", "android.permission.CAMERA"))
        assertTrue(D.backup("com.x").contains("${D.BACKUP_DIR}/com.x.apk")); assertTrue(D.backupAll.contains("pm list packages -3"))
        assertTrue(D.record("s", 999).contains("--time-limit 170")); assertTrue(D.screenshot("s").contains("/sdcard/Pictures/diptv-s.png"))
        val info = D.infoText(listOf("Chromecast", "Google"))
        assertTrue(info.startsWith("Model: Chromecast\nProducent: Google\n")); assertTrue(info.contains("Android: –")); assertEquals(D.INFO.size, info.lines().size)
        assertTrue(D.failed("Failure [DELETE_FAILED_INTERNAL_ERROR]")); assertTrue(D.failed("java.lang.SecurityException: Permission Denial"))
        assertTrue(D.failed("Error: unknown command")); assertFalse(D.failed("Success")); assertFalse(D.failed("Package com.x new state: disabled-user"))
        assertTrue(D.OPS.all { D.safe(it.first) != null })
    }
}
