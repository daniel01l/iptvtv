package pl.iptv.tv.filemanager

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.filemanager.ui.FileManagerActivity
import pl.iptv.tv.filemanager.ui.FmOverlay
import pl.iptv.tv.filemanager.ui.FmPreview
import pl.iptv.tv.filemanager.ui.LocalPlayerActivity
import pl.iptv.tv.filemanager.ui.PreviewImages
import pl.iptv.tv.filemanager.ui.TextDoc
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** (po 7.46) Eksplorator plików – etap 3: router typów, podglądy, ZIP do wybranego folderu, pliki z telefonu, cykl D-pad z pendrive'em. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V772FileManagerStage3Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var base: File

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        FileRepository.init(ctx); ApkInstallerHelper.resetForTest()
        base = File(ctx.cacheDir, "fm3").apply { deleteRecursively(); mkdirs() }
    }

    private fun node(f: File) = runBlocking { FileRepository.node(f.path)!! }
    private fun write(f: File, text: String) = f.apply { parentFile?.mkdirs(); writeText(text) }

    @Test fun routerPicksActionByExtensionAndPassesSiblings() {
        val r = DiptvFileRouter
        fun n(name: String) = FileNode("/x/$name", name, false, 1, 0)
        assertEquals(DiptvFileRouter.Route.PLAYLIST, r.routeOf(n("lista.M3U8")))
        assertEquals(DiptvFileRouter.Route.VIDEO, r.routeOf(n("a.mkv"))); assertEquals(DiptvFileRouter.Route.VIDEO, r.routeOf(n("b.webm")))
        assertEquals(DiptvFileRouter.Route.AUDIO, r.routeOf(n("c.flac"))); assertEquals(DiptvFileRouter.Route.APK, r.routeOf(n("d.apk")))
        assertEquals(DiptvFileRouter.Route.ZIP, r.routeOf(n("e.zip"))); assertEquals(DiptvFileRouter.Route.IMAGE, r.routeOf(n("f.webp")))
        assertEquals(DiptvFileRouter.Route.TEXT, r.routeOf(n("napisy.srt"))); assertEquals(DiptvFileRouter.Route.EXTERNAL, r.routeOf(n("g.pdf")))
        val all = listOf(n("S01E01.mkv"), n("okladka.jpg"), n("S01E02.mp4"), n("S01E03.avi"), n("muzyka.mp3"))
        val (l, i) = r.siblings(all[2], all)
        assertEquals(listOf("S01E01.mkv", "S01E02.mp4", "S01E03.avi"), l.map { it.name }); assertEquals(1, i)
        // wejście odtwarzacza: lista ścieżek i indeks
        val pi = LocalPlayerActivity.intent(ctx, l.map { it.path }, i, audio = false)
        assertEquals(3, pi.getStringArrayListExtra(LocalPlayerActivity.EXTRA_ITEMS)!!.size); assertEquals(1, pi.getIntExtra(LocalPlayerActivity.EXTRA_INDEX, -1))
        assertNotNull("LibVLC dla pliku z dysku", LocalPlayerActivity.vlcIntent(ctx, "/x/a.mkv"))
        assertNull("dokument SAF – bez LibVLC", LocalPlayerActivity.vlcIntent(ctx, "content://a/tree/b/document/c"))
    }

    @Test fun textChunksEncodingAndSave() = runBlocking {
        // granica porcji nie przecina znaku UTF-8
        val b = "ąż".toByteArray(); assertEquals(2, FileRepository.utf8Cut(b, 3))
        // Windows-1250 (polskie napisy)
        val srt = File(base, "pl.srt").apply { writeBytes("1\r\n00:00:01,000 --> 00:00:02,000\r\nZażółć gęślą jaźń\r\n".toByteArray(charset("windows-1250"))) }
        val doc = TextDoc(node(srt)); doc.loadMore()
        assertTrue(doc.eof); assertEquals("Zażółć gęślą jaźń", doc.lines[2])
        assertTrue(doc.startEdit()); doc.edit(doc.text.replace("jaźń", "JAŹŃ")); doc.save()
        val back = srt.readBytes()
        assertEquals("zapis w tym samym kodowaniu i z CRLF", "Zażółć gęślą JAŹŃ", String(back, charset("windows-1250")).split("\r\n")[2])
        // duży log – porcjami, bez edycji
        val log = File(base, "duzy.log").apply { writeText((1..40_000).joinToString("\n") { "wiersz $it ąę" }) }
        val d2 = TextDoc(node(log)); d2.loadMore()
        assertFalse(d2.eof); val first = d2.lines.size; assertTrue(first in 1000..39_999)
        while (!d2.eof) d2.loadMore()
        assertEquals(40_000, d2.lines.size); assertEquals("wiersz 40000 ąę", d2.lines.last()); assertFalse("za duży do edycji", d2.canEdit)
    }

    @Test fun imagesAreDownsampledForTv() {
        assertEquals(2, PreviewImages.sampleSize(3840, 2160))
        assertEquals(4, PreviewImages.sampleSize(8000, 6000))
        assertEquals(1, PreviewImages.sampleSize(1280, 720))
    }

    @Test fun apkInstallUsesFileProviderWithReadGrant() {
        val apk = File(base, "app.apk").apply { writeBytes(ByteArray(100)) }
        val ac = Robolectric.buildActivity(FileManagerActivity::class.java, FileManagerActivity.intent(ctx, base.path)).setup()
        val a = ac.get()
        shadowOf(ctx.packageManager).setCanRequestPackageInstalls(true)
        assertEquals(ctx.packageName + ".fileprovider", ApkInstallerHelper.authority(ctx))
        // (Robolectric na Windows nie odwzorowuje ścieżek FileProvider – adres dokumentu idzie tą samą drogą)
        assertEquals(ApkInstallerHelper.Result.STARTED, ApkInstallerHelper.install(a, "content://" + ctx.packageName + ".fileprovider/root/app.apk"))
        val i = ApkInstallerHelper.lastIntent!!
        assertEquals("content", i.data!!.scheme); assertEquals(ctx.packageName + ".fileprovider", i.data!!.authority)
        assertTrue(i.flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals("application/vnd.android.package-archive", i.type)
        shadowOf(ctx.packageManager).setCanRequestPackageInstalls(false)
        assertEquals(ApkInstallerHelper.Result.NEED_PERMISSION, ApkInstallerHelper.install(a, apk.path))
        assertEquals(apk.path, ApkInstallerHelper.pending)
        ac.pause().stop().destroy()
    }

    @Test fun uploadFromPhoneGoesToOpenFolderAndRefreshes() {
        val ac = Robolectric.buildActivity(FileManagerActivity::class.java, FileManagerActivity.intent(ctx, base.path)).setup()
        val a = ac.get()
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)) }
        org.robolectric.shadows.ShadowStatFs.registerStats(base, 1_000_000, 900_000, 900_000)
        val data = ByteArray(300_000) { it.toByte() }
        assertFalse(FilesRemote.receive(false, "x.srt", ByteArrayInputStream(data), data.size.toLong()).first)
        val ok = FilesRemote.receive(true, "napisy.srt", ByteArrayInputStream(data), data.size.toLong())
        assertTrue(ok.second, ok.first)
        assertTrue(File(base, "napisy.srt").readBytes().contentEquals(data))
        // przerwane przesyłanie – brak pliku
        val cut = FilesRemote.receive(true, "film.mkv", ByteArrayInputStream(data), data.size * 2L)
        assertFalse(cut.first); assertFalse(File(base, "film.mkv").exists())
        repeat(40) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); Thread.sleep(10) }
        assertTrue("lista odświeżona", a.entries.any { it.name == "napisy.srt" })
        ac.pause().stop().destroy()
        assertFalse("po zamknięciu eksploratora odbiór odrzucony", FilesRemote.receive(true, "y.txt", ByteArrayInputStream(data), 10).first)
    }

}
