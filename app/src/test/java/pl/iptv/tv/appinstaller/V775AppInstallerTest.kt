package pl.iptv.tv.appinstaller

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.appinstaller.ui.QuickAppStoreActivity
import pl.iptv.tv.data.Prefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** (po 7.46) Szybki instalator aplikacji – etapy 1 i 2: katalog, źródła plików, pobieranie, instalacja, stan zainstalowanych, ekran. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V775AppInstallerTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val server = MockWebServer()

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        AppCatalogRepository.resetForTest(); ApkDownloadManager.resetForTest(); TvPackageInstaller.resetForTest(); InstalledAppsTracker.resetForTest()
        ApkDownloadManager.autoInstall = false; ApkDownloadManager.readArchive = false
        File(ctx.filesDir, AppCatalogRepository.CACHE_FILE).delete()
        ctx.getSharedPreferences("app_installer", 0).edit().clear().commit()
        server.start()
    }

    @After fun tearDown() { runCatching { server.shutdown() }; ApkDownloadManager.resetForTest(); ApkSourceResolver.abisForTest = null; ApkSourceResolver.githubApi = "https://api.github.com" }

    private fun zip(vararg entries: Pair<String, Int>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, size) in entries) { z.putNextEntry(ZipEntry(n)); z.write(ByteArray(size) { (it % 13).toByte() }); z.closeEntry() } }
        return bo.toByteArray()
    }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun idleUntil(ms: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
    }

    @Test fun embeddedCatalogIsConsistentAndRemoteMergeOverridesAddsRemoves() {
        val e = AppCatalogRepository.EMBEDDED
        assertTrue(e.size >= 25)
        assertEquals(e.size, e.map { it.id }.toSet().size)
        assertEquals(e.size, e.map { it.packageName }.toSet().size)
        assertTrue(e.all { it.category in CatalogAppItem.CATEGORIES })
        assertEquals("com.netflix.ninja", e.first { it.id == "netflix" }.packageName)
        assertEquals(InstallType.DIRECT_APK, e.first { it.id == "smarttube" }.installType)
        assertTrue(e.first { it.id == "kodi" }.hasDirect)             // zapas bez Sklepu Play
        val json = JSONObject("""{"apps":[{"id":"netflix","name":"Netflix","package":"com.netflix.ninja","type":"DIRECT_APK","url":"https://x/n.apk","versionCode":5},
            {"id":"nowa","name":"Nowa","package":"pl.nowa","category":"Muzyka"},{"id":"zla","name":""}],"remove":["tidal"]}""")
        val m = AppCatalogRepository.merge(e, json)
        assertEquals(InstallType.DIRECT_APK, m.first { it.id == "netflix" }.installType)
        assertEquals(5L, m.first { it.id == "netflix" }.latestVersionCode)
        assertTrue(m.any { it.id == "nowa" }); assertFalse(m.any { it.id == "tidal" }); assertFalse(m.any { it.id == "zla" })
        assertEquals(listOf("nowa"), AppCatalogRepository.merge(e, JSONObject("""{"replace":true,"apps":[{"id":"nowa","name":"N","package":"p"}]}""")).map { it.id })
    }

    @Test fun remoteSyncCachesAndRespectsInterval() = runBlocking {
        AppCatalogRepository.urlForTest = server.url("/apps.json").toString()
        server.enqueue(MockResponse().setBody("""{"apps":[{"id":"zdalna","name":"Zdalna","package":"pl.zdalna"}]}"""))
        assertTrue(AppCatalogRepository.sync(ctx))
        assertNotNull(AppCatalogRepository.byId("zdalna"))
        assertTrue(File(ctx.filesDir, AppCatalogRepository.CACHE_FILE).isFile)
        assertFalse(AppCatalogRepository.sync(ctx))                      // za wcześnie – bez zapytania
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(404))
        assertFalse(AppCatalogRepository.sync(ctx, force = true))        // błąd – katalog bez zmian
        assertNotNull(AppCatalogRepository.byId("zdalna"))
        // nowy proces: pamięć urządzenia bez sieci
        AppCatalogRepository.resetForTest()
        assertNull(AppCatalogRepository.byId("zdalna"))
        AppCatalogRepository.ensureLoaded(ctx)
        assertNotNull(AppCatalogRepository.byId("zdalna"))
    }

    @Test fun resolverPicksNewestFileForDeviceAbiWithChecksum() {
        ApkSourceResolver.abisForTest = listOf("armeabi-v7a")
        val http = okhttp3.OkHttpClient()
        server.enqueue(MockResponse().setBody("""<a href="../">..</a><a href="3.6.5/">3.6.5/</a><a href="3.7.2/">3.7.2/</a><a href="3.10.0/">3.10.0/</a>"""))
        server.enqueue(MockResponse().setBody("""<a href="VLC-Android-3.10.0-arm64-v8a.apk">x</a><a href="VLC-Android-3.10.0-armeabi-v7a.apk">y</a>
            <a href="VLC-Android-3.10.0-armeabi-v7a.apk.sha256">z</a>"""))
        server.enqueue(MockResponse().setBody("a".repeat(64) + "  VLC-Android-3.10.0-armeabi-v7a.apk\n"))
        val base = server.url("/vlc/").toString()
        val r = ApkSourceResolver.resolve("index:$base|[0-9][0-9.]*/|VLC-Android-[0-9.]+-{abi}\\.apk", http)
        assertEquals(base + "3.10.0/VLC-Android-3.10.0-armeabi-v7a.apk", r.url)
        assertEquals("a".repeat(64), r.sha256)
        // wariant z architekturą, której urządzenie nie ma, jest pomijany
        server.enqueue(MockResponse().setBody("""<a href="kodi-22-armeabi-v7a.apk">k</a>"""))
        val k = ApkSourceResolver.resolve("index:${server.url("/arm64/")}|kodi-.*-arm64-v8a\\.apk || index:${server.url("/arm/")}|kodi-.*-armeabi-v7a\\.apk", http)
        assertTrue(k.url.endsWith("/arm/kodi-22-armeabi-v7a.apk"))
        // GitHub: plik dla architektury, inaczej uniwersalny
        ApkSourceResolver.githubApi = server.url("").toString().trimEnd('/')
        server.enqueue(MockResponse().setBody("""{"assets":[{"name":"SmartTube_stable_32.80_arm64-v8a.apk","browser_download_url":"https://g/a64.apk"},
            {"name":"SmartTube_stable_32.80_universal.apk","browser_download_url":"https://g/uni.apk"}]}"""))
        server.enqueue(MockResponse().setBody("""{"assets":[{"name":"SmartTube_stable_32.80_arm64-v8a.apk","browser_download_url":"https://g/a64.apk"},
            {"name":"SmartTube_stable_32.80_universal.apk","browser_download_url":"https://g/uni.apk"}]}"""))
        val st = ApkSourceResolver.resolve(AppCatalogRepository.EMBEDDED.first { it.id == "smarttube" }.downloadUrl!!, http)
        assertEquals("https://g/uni.apk", st.url)
    }

    @Test fun downloadStreamsWithProgressVerifiesShaAndCleansAfterInstall() = runBlocking {
        val apk = zip("AndroidManifest.xml" to 2000, "classes.dex" to 400_000)
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        val item = CatalogAppItem("t1", "Test", "pl.test.app", CatalogAppItem.CAT_TOOLS, "", downloadUrl = server.url("/a.apk").toString(),
            installType = InstallType.DIRECT_APK, expectedSha256 = sha(apk))
        ApkDownloadManager.start(ctx, item)
        idleUntil { ApkDownloadManager.stateOf("t1")?.phase == ApkDownloadManager.Phase.INSTALLING }
        val st = ApkDownloadManager.stateOf("t1")!!
        assertEquals(ApkDownloadManager.Phase.INSTALLING, st.phase)
        assertEquals(apk.size.toLong(), st.total)
        val f = File(st.file!!)
        assertTrue(f.isFile && f.name == "t1.apk" && f.parentFile!!.name == ApkDownloadManager.DIR)
        assertFalse(File(f.parentFile, "t1.part").exists())
        ApkDownloadManager.onPackageAdded(ctx, "pl.test.app")             // instalacja wykryta → plik usunięty
        assertFalse(f.exists()); assertNull(ApkDownloadManager.stateOf("t1"))

        // zła suma kontrolna → błąd, brak pliku
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        ApkDownloadManager.start(ctx, item.copy(id = "t2", expectedSha256 = "0".repeat(64)))
        idleUntil { ApkDownloadManager.stateOf("t2")?.phase == ApkDownloadManager.Phase.FAILED }
        assertTrue(ApkDownloadManager.stateOf("t2")!!.error!!.contains("SHA-256"))
        assertTrue(ApkDownloadManager.dir(ctx).listFiles()!!.none { it.name.startsWith("t2") })

        // paczka podzielona rozpoznana po zawartości
        val apks = zip("base.apk" to 3000, "split_config.arm64_v8a.apk" to 500, "split_config.x86.apk" to 500, "split_config.pl.apk" to 100)
        server.enqueue(MockResponse().setBody(Buffer().write(apks)))
        ApkDownloadManager.start(ctx, item.copy(id = "t3", expectedSha256 = null, installType = InstallType.SPLIT_APK))
        idleUntil { ApkDownloadManager.stateOf("t3")?.phase == ApkDownloadManager.Phase.INSTALLING }
        assertTrue(ApkDownloadManager.stateOf("t3")!!.file!!.endsWith("t3.apks"))
        assertEquals(listOf("base.apk", "split_config.arm64_v8a.apk", "split_config.pl.apk"),
            TvPackageInstaller.splitEntries(listOf("base.apk", "split_config.arm64_v8a.apk", "split_config.x86.apk", "split_config.pl.apk"), listOf("arm64-v8a")))
    }

    @Test fun cancelRemovesPartialFileAndState() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(4_000_000))).throttleBody(64 * 1024, 100, java.util.concurrent.TimeUnit.MILLISECONDS))
        ApkDownloadManager.startUrl(ctx, "c1", "", server.url("/big.apk").toString(), label = "big.apk")
        idleUntil { (ApkDownloadManager.stateOf("c1")?.done ?: 0) > 0 }
        assertTrue(ApkDownloadManager.stateOf("c1")!!.active)
        ApkDownloadManager.cancel("c1")
        assertNull(ApkDownloadManager.stateOf("c1"))
        Thread.sleep(400)
        assertNull(ApkDownloadManager.stateOf("c1"))
        assertFalse(File(ApkDownloadManager.dir(ctx), "c1.part").exists())
    }

    @Test fun installerUsesPlayStoreFileProviderAndPermissionFlow() {
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val spm = shadowOf(ctx.packageManager)
        spm.installPackage(PackageInfo().apply { packageName = TvPackageInstaller.PLAY_PACKAGE; applicationInfo = ApplicationInfo().apply { packageName = TvPackageInstaller.PLAY_PACKAGE; enabled = true } })
        assertTrue(TvPackageInstaller.openPlayStore(a, "com.netflix.ninja"))
        val i = TvPackageInstaller.lastIntent!!
        assertEquals("market://details?id=com.netflix.ninja", i.dataString); assertEquals(TvPackageInstaller.PLAY_PACKAGE, i.`package`)

        val f = File(ApkDownloadManager.dir(ctx), "x.apk").apply { writeBytes(zip("AndroidManifest.xml" to 10)) }
        // Robolectric na Windows nie odwzorowuje ścieżek FileProvidera (znane) – tam tylko czytelny błąd zamiast awarii
        val res = TvPackageInstaller.installApk(a, "x", f)
        if (res == TvPackageInstaller.Result.STARTED) {
            val ii = TvPackageInstaller.lastIntent!!
            assertEquals(Intent.ACTION_VIEW, ii.action); assertEquals("content", ii.data!!.scheme)
            assertTrue(ii.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        } else assertEquals(TvPackageInstaller.Result.BAD_FILE, res)

        // APK z telefonu: tylko z PIN-em i przy otwartym ekranie sklepu, plik do katalogu pobierania i do instalacji
        assertFalse(AppsRemote.receiveFile(true, "a.apk", java.io.ByteArrayInputStream(ByteArray(1)), 1).first)   // ekran zamknięty
        AppsRemote.attach(a)
        assertFalse(AppsRemote.receiveFile(false, "a.apk", java.io.ByteArrayInputStream(ByteArray(1)), 1).first)  // zły PIN
        assertFalse(AppsRemote.receiveFile(true, "film.mkv", java.io.ByteArrayInputStream(ByteArray(1)), 1).first)
        val bytes = zip("AndroidManifest.xml" to 100)
        assertTrue(AppsRemote.receiveFile(true, "moja aplikacja.apk", java.io.ByteArrayInputStream(bytes), bytes.size.toLong()).first)
        shadowOf(Looper.getMainLooper()).idle()
        val got = ApkDownloadManager.states.value.values.single { it.label == "moja aplikacja.apk" }
        assertEquals(ApkDownloadManager.Phase.INSTALLING, got.phase); assertTrue(File(got.file!!).isFile)
        assertTrue(AppsRemote.receiveUrl(true, "https://example.com/x.apk").first)
        assertFalse(AppsRemote.receiveUrl(true, "ftp://x").first)
        AppsRemote.detach(a)

        var ran = false
        TvPackageInstaller.requestPermission(a) { ran = true }
        assertTrue(TvPackageInstaller.hasPending())
        assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, TvPackageInstaller.lastIntent!!.action)
        shadowOf(ctx.packageManager).setCanRequestPackageInstalls(true)
        assertTrue(TvPackageInstaller.resumePending(a)); assertTrue(ran)
    }

    @Test fun trackerSeesInstallsLiveAndUpdateStatus() {
        val item = AppCatalogRepository.EMBEDDED.first { it.id == "vlc" }
        assertEquals(InstalledAppsTracker.Status.NOT_INSTALLED, InstalledAppsTracker.statusOf(item))
        shadowOf(ctx.packageManager).installPackage(PackageInfo().apply {
            packageName = item.packageName; longVersionCode = 10; versionName = "3.7"; applicationInfo = ApplicationInfo().apply { packageName = item.packageName }
        })
        InstalledAppsTracker.register(ctx)
        assertTrue(InstalledAppsTracker.registered)
        InstalledAppsTracker.onPackageChanged(ctx, item.packageName, true)
        idleUntil { InstalledAppsTracker.installed.value.containsKey(item.packageName) }
        assertEquals(InstalledAppsTracker.Status.INSTALLED, InstalledAppsTracker.statusOf(item))
        assertEquals(InstalledAppsTracker.Status.UPDATE, InstalledAppsTracker.statusOf(item.copy(latestVersionCode = 20)))
        shadowOf(ctx.packageManager).deletePackage(item.packageName)
        InstalledAppsTracker.onPackageChanged(ctx, item.packageName, false)
        idleUntil { !InstalledAppsTracker.installed.value.containsKey(item.packageName) }
        assertEquals(InstalledAppsTracker.Status.NOT_INSTALLED, InstalledAppsTracker.statusOf(item))
        InstalledAppsTracker.unregister()
        assertFalse(InstalledAppsTracker.registered)
    }

    @Test fun storeScreenTabsSearchAndActions() {
        val items = AppCatalogRepository.EMBEDDED
        assertTrue(QuickAppStoreActivity.filter(items, 0, "", emptySet()).all { it.isRecommended })
        assertEquals(listOf("spotify", "tidal"), QuickAppStoreActivity.filter(items, 3, "", emptySet()).map { it.id })
        assertEquals(listOf("tvpvod", "tvpsport"), QuickAppStoreActivity.filter(items, 0, "tvp", emptySet()).map { it.id })
        assertTrue(QuickAppStoreActivity.filter(items, 0, "PIŁKA", emptySet()).isEmpty())
        assertEquals(listOf("kodi"), QuickAppStoreActivity.filter(items, QuickAppStoreActivity.TAB_INSTALLED, "", setOf("org.xbmc.kodi")).map { it.id })

        val c = Robolectric.buildActivity(QuickAppStoreActivity::class.java).setup()
        val a = c.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(AppsRemote.attached)
        a.menu(items.first { it.id == "netflix" }, InstalledAppsTracker.Status.INSTALLED, null)
        val keys = (a.overlay as pl.iptv.tv.filemanager.ui.FmOverlay.Actions).items.map { it.key }
        assertTrue("uninstall" in keys && "open" in keys)
        a.back(); assertNull(a.overlay)
        c.pause().stop().destroy()
        assertFalse(AppsRemote.attached)
        assertFalse(InstalledAppsTracker.registered)          // odbiornik zdjęty razem z ekranem
    }
}
