package pl.iptv.tv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.StubeDatabase
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.X25Store
import pl.iptv.tv.ui.theme.Avatars
import java.time.Duration

/**
 * (Po 7.40) Panel „Profil i opcje” na pulpicie: pozycje (bez „Moje playlisty” / „Ustawienia aplikacji”, okna ustawień STube
 * i Stremio), panel zarządzania ze skrótami ustawień systemu (powrót – ten sam element pod kursorem), zdjęcie profilu.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V741ProfilePanelTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private var frameView: View? = null
    private val frameCanvas by lazy { Canvas(Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)) }
    private fun idle(ms: Long = 200) {
        repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 3 + 1)); frameView?.let { v ->
            v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1920, 1080); v.draw(frameCanvas) } }
    }
    private fun waitFor(cond: () -> Boolean) { repeat(60) { idle(100); Thread.sleep(5); if (cond()) return } }
    private lateinit var db: StubeDatabase
    private var open: ActivityController<ModernHomeActivity>? = null
    private val H = ModernHomeActivity

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
        StubeHistory.useDatabase(db); X25Store.clearCache()
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.modernHome = true; Prefs.modernOverlay = true; Prefs.profileAvatar = ""
        Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false
        // ekrany ustawień systemu „istnieją” na urządzeniu testowym
        for (action in SystemShortcuts.ITEMS.flatMap { it.actions } + Settings.ACTION_SETTINGS)
            shadowOf(ctx.packageManager).addResolveInfoForIntent(Intent(action), ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "S" } })
    }

    @After fun tearDown() {
        open = null; frameView = null        // jak ModernTest: ekran nie jest niszczony (zamknięcie psuło kompozycję następnego testu klasy)
        Prefs.profileAvatar = ""; Prefs.modernHome = true; Prefs.modernOverlay = true
        Ui.applyPreset(ModernTheme.ID); Ui.changed(); X25Theme.justEnabled = false; StubeHistory.useDatabase(null); db.close()
    }

    private fun home(): ModernHomeActivity {
        val c = Robolectric.buildActivity(ModernHomeActivity::class.java).setup().visible()
        c.windowFocusChanged(true); open = c
        frameView = c.get().window.decorView
        waitFor { c.get().focusedKey != null }
        return c.get()
    }

    private fun key(a: android.app.Activity, code: Int) {
        val t = android.os.SystemClock.uptimeMillis()
        a.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0)); a.dispatchKeyEvent(KeyEvent(t, t + 50, KeyEvent.ACTION_UP, code, 0)); idle()
    }

    @Test fun panelItemsAndSettingsWindows() {
        for (theme in listOf(ModernTheme.ID, ModernV2.ID)) {
            Ui.applyPreset(theme); Ui.changed(); X25Theme.justEnabled = false
            val a = home()
            key(a, KeyEvent.KEYCODE_MENU)
            assertTrue(theme, a.optionsOpen)
            assertEquals(listOf("Ekran główny przy starcie", "Menu jako panel nakładkowy", H.OPTION_STUBE, H.OPTION_STREMIO, "Wszystkie aplikacje", "Ustawienia systemu"), a.optionLabels)
            // kursor od razu na pierwszej pozycji
            waitFor { a.optionFocusKey != null }
            assertEquals(H.OPT_ROW + "Ekran główny przy starcie", a.optionFocusKey)
            // „Konto i ustawienia …” – okno nad pulpitem (nie Ustawienia aplikacji / lista wtyczek), panel zostaje
            for (label in listOf(H.OPTION_STREMIO, H.OPTION_STUBE)) {
                ShadowDialog.reset()
                a.clickOption(label); idle()
                val d = ShadowDialog.getLatestDialog()
                assertNotNull("$theme $label", d); assertTrue(d.isShowing)
                assertNull(shadowOf(a).nextStartedActivity)
                d.dismiss(); idle()
                assertTrue(a.optionsOpen)
            }
            open?.pause()?.stop()?.destroy(); open = null; frameView = null
        }
        // konto Stremio tylko w oknie z pulpitu
        Ui.applyPreset(ModernTheme.ID); Ui.changed()
        val a = home()
        fun keys(host: android.app.Activity?) = StremioSettingsUi.items(host).filterIsInstance<StremioSettingsUi.Item.Action>().map { it.key }
        assertEquals("account", keys(a).first()); assertFalse("account" in keys(null))
        // niezalogowany: logowanie na ekranie Stremio
        StremioSettingsUi.account(a) { }
        assertEquals(StremioActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
    }

    @Test fun systemShortcutsOpenSettingsAndCursorReturnsToTheSameIcon() {
        assertEquals(listOf("wifi", "bt", "sound", "display", "storage", "date", "lang", "access"), SystemShortcuts.ITEMS.map { it.key })
        val a = home()
        key(a, KeyEvent.KEYCODE_MENU); waitFor { a.optionFocusKey != null }
        a.clickSystemTile(SystemShortcuts.BLUETOOTH)
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(a).nextStartedActivity?.action)
        assertEquals(H.OPT_SYSTEM + "bt", a.optionFocusKey)
        // powrót z ustawień systemu: panel otwarty, kursor na tej samej ikonie (► przechodzi na następną)
        open!!.pause().stop(); idle(); open!!.start().resume(); idle()
        assertTrue(a.optionsOpen); assertEquals(H.OPT_SYSTEM + "bt", a.optionFocusKey)
        key(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(H.OPT_SYSTEM + "sound", a.optionFocusKey)
        key(a, KeyEvent.KEYCODE_DPAD_LEFT); key(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(H.OPT_SYSTEM + "wifi", a.optionFocusKey)
        // kursor nie wychodzi z panelu
        key(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(H.OPT_SYSTEM + "wifi", a.optionFocusKey)
        // urządzenie bez ekranu Wi-Fi – ogólne ustawienia systemu
        val item = SystemShortcuts.Item("x", "X", listOf("pl.iptv.none"))
        assertTrue(SystemShortcuts.open(a, item)); assertEquals(Settings.ACTION_SETTINGS, SystemShortcuts.lastAction)
        // ekran odtworzony przez system podczas pobytu w ustawieniach
        a.focusOptionForTest(H.OPT_SYSTEM + "date")
        val c = open!!; c.recreate(); frameView = c.get().window.decorView; idle()
        assertTrue(c.get().optionsOpen); assertEquals(H.OPT_SYSTEM + "date", c.get().optionFocusKey)
    }

    @Test fun profilePictureChoiceAndThemeDefaults() {
        // zdjęcia: do Nowoczesnego – płaskie koła ze znakiem, do v2 – sylwetki i ilustracje; domyślne wg motywu
        assertEquals("m:user", Avatars.defaultId(false)); assertEquals("s:0", Avatars.defaultId(true))
        assertTrue(Avatars.V1.size >= 12 && Avatars.V1.all { it.kind == Avatars.GLYPH })
        assertEquals(23, Avatars.V2.count { it.kind == Avatars.PHOTO })
        assertEquals(Avatars.V1, Avatars.themed(false)); assertEquals(Avatars.V2, Avatars.others(false))
        assertEquals((Avatars.V1 + Avatars.V2).size, (Avatars.V1 + Avatars.V2).map { it.id }.toSet().size)
        // każde rysuje się w małym i dużym rozmiarze; obraz dekodowany raz
        Avatars.preload(ctx); val decodes = Avatars.decodes
        for (av in Avatars.all(true)) for (s in listOf(40, 136)) {
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            Avatars.drawable(ctx, av.id).apply { setBounds(0, 0, s, s) }.draw(Canvas(bmp))
            assertEquals(av.id, (Avatars.find(av.id))!!.id)
        }
        assertEquals(decodes, Avatars.decodes)
        for (av in Avatars.V2.filter { it.kind == Avatars.PHOTO }) assertEquals(224, Avatars.bitmap(ctx, av.res)!!.width)

        val a = home()
        assertEquals("m:user", a.avatarNow)
        key(a, KeyEvent.KEYCODE_MENU); waitFor { a.optionFocusKey != null }
        // ▲ z pierwszej pozycji – zdjęcie profilu; OK otwiera wybór
        key(a, KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(H.OPT_AVATAR, a.optionFocusKey)
        key(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(H.OPT_ROW + "Ekran główny przy starcie", a.optionFocusKey)
        key(a, KeyEvent.KEYCODE_DPAD_UP)
        a.clickAvatar(); idle()
        assertTrue(a.avatarPickerOpen)
        // WSTECZ: najpierw okno wyboru, panel zostaje
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertFalse(a.avatarPickerOpen); assertTrue(a.optionsOpen)
        a.clickAvatar(); idle()
        a.chooseAvatar("p:galaxy"); idle()
        assertEquals("p:galaxy", Prefs.profileAvatar); assertEquals("p:galaxy", a.avatarNow)
        assertFalse(a.avatarPickerOpen); assertTrue(a.optionsOpen); assertEquals(H.OPT_AVATAR, a.optionFocusKey)
        // nieznany zapis – zdjęcie domyślne motywu
        Prefs.profileAvatar = "x:none"; assertEquals("m:user", Avatars.currentId())
        a.onBackPressedDispatcher.onBackPressed(); idle()
        assertFalse(a.optionsOpen)
    }
}
