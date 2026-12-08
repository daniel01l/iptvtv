package pl.iptv.tv.filemanager

import android.os.Looper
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
import java.io.File
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** (po 7.46) Eksplorator plików – etapy 1 i 2: sortowanie, wyszukiwanie, kopiowanie / przenoszenie / usuwanie, ZIP, ekran. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V771FileManagerTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var base: File

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        FileRepository.init(ctx)
        base = File(ctx.cacheDir, "fmtest").apply { deleteRecursively(); mkdirs() }
    }

    private fun write(f: File, bytes: Int = 10): File { f.parentFile?.mkdirs(); f.writeBytes(ByteArray(bytes) { (it % 251).toByte() }); return f }
    private suspend fun exec(block: suspend () -> kotlinx.coroutines.Job): FileTransferProgress {
        block().join()
        return FileRepository.progress.value
    }

    @Test fun listingSortsFoldersFirstNaturallyAndSearchFindsNested() = runBlocking {
        write(File(base, "Odc 10.mkv"), 300); write(File(base, "odc 2.mkv"), 100); write(File(base, "a.txt"), 500)
        File(base, "Zdir").mkdirs(); File(base, "bdir").mkdirs(); write(File(base, ".ukryty"))
        write(File(base, "bdir/głęboko/Żółw.mp4"))
        val names = FileRepository.list(base.path, SortMode.NAME_ASC).map { it.name }
        assertEquals(listOf("bdir", "Zdir", "a.txt", "odc 2.mkv", "Odc 10.mkv"), names)
        assertEquals("a.txt", FileRepository.list(base.path, SortMode.SIZE_BIG).first { !it.isDir }.name)
        assertEquals("Zdir", FileRepository.list(base.path, SortMode.NAME_DESC).first().name)
        assertTrue(FileRepository.list(base.path, showHidden = true).any { it.name == ".ukryty" })
        val found = FileRepository.search(base.path, "zolw")
        assertEquals(listOf("Żółw.mp4"), found.map { it.name })
        assertEquals(FileType.VIDEO, found[0].type)
    }

    @Test fun copyMoveDeleteWithProgressAndUniqueNames() = runBlocking {
        val src = File(base, "src").apply { mkdirs() }
        val dst = File(base, "dst").apply { mkdirs() }
        write(File(src, "film.mkv"), 300_000); write(File(src, "sub/napisy.srt"), 1000)
        val srcNode = FileRepository.node(src.path)!!
        val p = exec { FileRepository.copy(listOf(srcNode), dst.path, move = false) }
        assertNull(p.error); assertTrue(p.finished); assertEquals(100, p.percent); assertEquals(2, p.doneFiles)
        assertEquals(301_000L, p.totalBytes)
        assertTrue(File(dst, "src/film.mkv").readBytes().contentEquals(File(src, "film.mkv").readBytes()))
        // ponowna kopia – nazwa „(2)”
        exec { FileRepository.copy(listOf(srcNode), dst.path, move = false) }
        assertTrue(File(dst, "src (2)/sub/napisy.srt").exists())
        // do samego siebie – odmowa
        val self = exec { FileRepository.copy(listOf(srcNode), File(src, "sub").path, move = false) }
        assertNotNull(self.error)
        // przeniesienie
        val film = FileRepository.node(File(src, "film.mkv").path)!!
        exec { FileRepository.copy(listOf(film), dst.path, move = true) }
        assertFalse(File(src, "film.mkv").exists()); assertTrue(File(dst, "film.mkv").exists())
        // usuwanie drzewa
        val d = exec { FileRepository.delete(listOf(FileRepository.node(File(dst, "src").path)!!)) }
        assertNull(d.error); assertFalse(File(dst, "src").exists())
        assertEquals("film (2).mkv", FileRepository.uniqueName(dst.path, "film.mkv"))
    }

    @Test fun cancelRemovesPartialFile() = runBlocking {
        val big = write(File(base, "duzy.mkv"), 8 * 1024 * 1024)
        val dst = File(base, "out").apply { mkdirs() }
        val j = FileRepository.copy(listOf(FileRepository.node(big.path)!!), dst.path, move = false)
        FileRepository.cancel(); j.join()
        val p = FileRepository.progress.value
        assertTrue(p.cancelled || p.percent == 100)
        if (p.cancelled) assertFalse(File(dst, "duzy.mkv").exists())
    }

    @Test fun zipRoundTripAndZipSlipGuard() = runBlocking {
        val d = File(base, "pack").apply { mkdirs() }
        write(File(d, "a.txt"), 2000); write(File(d, "x/b.bin"), 70_000)
        val z = exec { FileRepository.zip(listOf(FileRepository.node(d.path)!!), base.path, "paczka") }
        assertNull(z.error)
        val zf = File(base, "paczka.zip"); assertTrue(zf.exists())
        ZipFile(zf).use { assertNotNull(it.getEntry("pack/x/b.bin")) }
        val u = exec { FileRepository.unzip(FileRepository.node(zf.path)!!, base.path) }
        assertNull(u.error)
        assertTrue(File(base, "paczka/pack/x/b.bin").readBytes().contentEquals(File(d, "x/b.bin").readBytes()))
        // złośliwe archiwum
        val evil = File(base, "evil.zip")
        ZipOutputStream(evil.outputStream()).use { o -> o.putNextEntry(ZipEntry("../../ucieczka.txt")); o.write(1); o.closeEntry()
            o.putNextEntry(ZipEntry("ok.txt")); o.write(2); o.closeEntry() }
        exec { FileRepository.unzip(FileRepository.node(evil.path)!!, base.path) }
        assertFalse(File(base.parentFile, "ucieczka.txt").exists())
        assertTrue(File(base, "evil/ok.txt").exists())
        assertNull(FileRepository.safeEntry("/../a")); assertEquals("a/b", FileRepository.safeEntry("./a//b"))
    }

    @Test fun protectedRootsAndValidNames() {
        assertTrue(FileRepository.isProtected("/storage/emulated/0/"))
        try { FileRepository.validName("a/b"); fail() } catch (_: java.io.IOException) {}
        assertEquals("ok", FileRepository.validName("  ok "))
        assertEquals(File("/a/b").path, FsPath.parent("/a/b/c"))
        assertTrue(FsPath.isInside("${base.path}/x/y", "${base.path}/x"))
    }

    @Test fun screenLoadsFolderEntersAndBackRestoresFocusOnLeftFolder() {
        File(base, "Filmy").mkdirs(); write(File(base, "Filmy/a.mkv")); write(File(base, "plik.txt"))
        val ac = Robolectric.buildActivity(FileManagerActivity::class.java, FileManagerActivity.intent(ctx, base.path)).setup()
        val a = ac.get()
        fun idle() { repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); Thread.sleep(5) } }
        idle()
        assertEquals(base.path, a.dir)
        assertEquals(listOf("Filmy", "plik.txt"), a.entries.map { it.name })
        val filmy = a.entries.first()
        a.click(filmy); idle()
        assertEquals(filmy.path, a.dir)
        assertEquals(listOf("a.mkv"), a.entries.map { it.name })
        assertTrue(a.crumbs().last().second == filmy.path)
        a.back(); idle()
        assertEquals(base.path, a.dir)
        // powrót – kursor ma wrócić na folder, z którego wyszliśmy
        assertTrue("fokus: ${a.focusedKey} / cel: ${a.focusTarget}", a.focusedKey == "f:" + filmy.path || a.focusTarget == "f:" + filmy.path)
        // menu kontekstowe i tryb wielokrotnego wyboru
        a.showMenu(filmy); idle()
        assertTrue(a.overlay is pl.iptv.tv.filemanager.ui.FmOverlay.Actions)
        a.closeOverlay(); a.selectAll(); assertEquals(2, a.selected.size); a.showSelectionMenu()
        val keys = (a.overlay as pl.iptv.tv.filemanager.ui.FmOverlay.Actions).items.map { it.key }
        assertTrue(keys.containsAll(listOf("all", "none", "copy", "cut", "delete")))
        a.closeOverlay()
        a.setFilterText("a.mk"); repeat(30) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
        runBlocking { kotlinx.coroutines.delay(300) }; idle()
        assertEquals(listOf("a.mkv"), a.visible().map { it.name })
        ac.pause().stop().destroy()
    }
}
