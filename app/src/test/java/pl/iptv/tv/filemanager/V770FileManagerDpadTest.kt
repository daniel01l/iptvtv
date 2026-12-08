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

/**
 * (po 7.46) Eksplorator plików – pełny cykl pilota: kursor startowy, ▼, wejście do folderu, WSTECZ z kursorem na folderze,
 * podgląd tekstu, MENU, ZIP do wybranego folderu, podpięcie i odpięcie pendrive'a.
 * Osobna klasa (nazwa przed V771): Compose w Robolectric nie dostaje klatek w kolejnych klasach z ekranami Compose w tym samym
 * procesie testów (jak V766BrowserDpadTest) – uruchomiony sam albo jako pierwszy w pakiecie przechodzi.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V770FileManagerDpadTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private lateinit var base: File

    @Before fun setup() {
        Prefs.init(ctx); Prefs.permissionsAsked = true; Prefs.setupDone = true
        FileRepository.init(ctx)
        base = File(ctx.cacheDir, "fm3").apply { deleteRecursively(); mkdirs() }
    }

    private fun write(f: File, text: String) = f.apply { parentFile?.mkdirs(); writeText(text) }

    @Test fun dpadCycleWithFocusMemoryPreviewsZipAndUsbStick() {
        write(File(base, "Alfa/notatka.txt"), "linia 1\nlinia 2")
        File(base, "Beta").mkdirs()
        write(File(base, "Beta/zdjecie.txt"), "x")
        write(File(base, "czytaj.txt"), "Hej")
        ZipOutputStream(File(base, "paczka.zip").outputStream()).use { z -> z.putNextEntry(ZipEntry("w/srodku.txt")); z.write("abc".toByteArray()); z.closeEntry() }
        val usb = File(ctx.cacheDir, "usbstick").apply { deleteRecursively(); mkdirs() }
        write(File(usb, "film.txt"), "z pendrive'a")

        val c = Robolectric.buildActivity(FileManagerActivity::class.java, FileManagerActivity.intent(ctx, base.path)).setup().visible()
        c.windowFocusChanged(true)
        val a = c.get()
        val canvas = android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1920, 1080, android.graphics.Bitmap.Config.ARGB_8888))
        fun frame(ms: Long = 150) = repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 3 + 1)); val v = a.window.decorView
            v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, 1920, 1080); v.draw(canvas)
        }
        fun waitFor(what: String, cond: () -> Boolean) {
            val end = System.nanoTime() + 4_000_000_000L
            while (!cond() && System.nanoTime() < end) { frame(100); Thread.sleep(5) }
            assertTrue(what + " (fokus: ${a.focusedKey}, cel: ${a.focusTarget}, dir: ${a.dir}, n: ${a.entries.size}, próby: ${a.focusAttempts}, błąd: ${a.focusErrors})", cond())
        }
        fun key(code: Int) {
            val t = android.os.SystemClock.uptimeMillis()
            a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0)); a.dispatchKeyEvent(KeyEvent(t, t + 50, KeyEvent.ACTION_UP, code, 0)); frame()
        }
        fun f(name: String) = "f:" + File(base, name).path
        frame(600)
        waitFor("kursor startowy na pierwszym elemencie") { a.focusedKey == f("Alfa") }
        key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("▼ – drugi folder") { a.focusedKey == f("Beta") }
        key(KeyEvent.KEYCODE_DPAD_CENTER); waitFor("OK – wejście do Beta, kursor na pierwszym pliku") { a.dir == File(base, "Beta").path && a.focusedKey == "f:" + File(base, "Beta/zdjecie.txt").path }
        key(KeyEvent.KEYCODE_BACK); waitFor("WSTECZ – powrót z kursorem na folderze Beta") { a.dir == base.path && a.focusedKey == f("Beta") }
        // podgląd tekstu i powrót kursora na plik
        key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("kursor na czytaj.txt") { a.focusedKey == f("czytaj.txt") }
        key(KeyEvent.KEYCODE_DPAD_CENTER); waitFor("podgląd tekstu") { a.preview is FmPreview.Text }
        key(KeyEvent.KEYCODE_BACK); waitFor("WSTECZ zamyka podgląd, kursor wraca na plik") { a.preview == null && a.focusedKey == f("czytaj.txt") }
        // MENU – menu kontekstowe, WSTECZ – zamknięcie i kursor na miejscu
        key(KeyEvent.KEYCODE_MENU); waitFor("MENU otwiera menu kontekstowe") { a.overlay is FmOverlay.Actions }
        key(KeyEvent.KEYCODE_BACK); waitFor("menu zamknięte, kursor na pliku") { a.overlay == null && a.focusedKey == f("czytaj.txt") }
        // ZIP – do wybranego folderu
        key(KeyEvent.KEYCODE_DPAD_DOWN); waitFor("kursor na paczka.zip") { a.focusedKey == f("paczka.zip") }
        key(KeyEvent.KEYCODE_DPAD_CENTER); waitFor("okno archiwum") { (a.overlay as? FmOverlay.Actions)?.items?.any { it.key == "pick" } == true }
        (a.overlay as FmOverlay.Actions).items.first { it.key == "pick" }.run(); a.closeOverlay(); frame()
        assertNotNull(a.pendingExtract)
        a.openDir(File(base, "Alfa").path); frame(300)
        a.extractHere(); runBlocking { FileRepository.joinForTest() }; frame(300)
        assertTrue(File(base, "Alfa/paczka/w/srodku.txt").exists())
        // pendrive: podpięcie → komunikat, otwarcie, odpięcie → powrót do pamięci wewnętrznej
        Thread.sleep(300); frame()
        val internal = StorageVolumeInfo("internal", "Pamięć wewnętrzna", VolumeKind.INTERNAL, android.os.Environment.getExternalStorageDirectory().absolutePath)
        val stick = StorageVolumeInfo("vol:usb1", "SanDisk USB", VolumeKind.USB, usb.path, 16L shl 30, 8L shl 30, removable = true)
        StorageVolumeProvider.setForTest(listOf(internal, stick)); frame(300)
        assertTrue("podpięcie zauważone", "vol:usb1" in a.mounted)
        a.openVolume(stick); frame(300)
        waitFor("pendrive otwarty") { a.dir == usb.path && a.focusedKey == "f:" + File(usb, "film.txt").path }
        StorageVolumeProvider.setForTest(listOf(internal)); frame(300)
        waitFor("odpięcie – powrót do pamięci wewnętrznej") { a.root?.id == "internal" }
        c.pause().stop().destroy()
    }
}
