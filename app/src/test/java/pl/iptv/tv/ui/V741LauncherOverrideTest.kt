package pl.iptv.tv.ui

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.BootReceiver
import pl.iptv.tv.LauncherOverrideAccessibilityService
import pl.iptv.tv.data.Prefs
import java.time.Duration

/**
 * (Po 7.40) „Zastąp bieżący launcher”: usługa ułatwień dostępu przechwytuje HOME i okno fabrycznego ekranu głównego → pulpit
 * (raz – ograniczenie częstości, ochrona przed pętlą), działa tylko przy włączonym przełączniku; Ustawienia pokazują stan
 * usługi i okno z przejściem do systemowych Ułatwień dostępu.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V741LauncherOverrideTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val LO = LauncherOverride
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private val started = ArrayList<Intent>()
    private val STOCK = "com.google.android.apps.tv.launcherx"
    private val STOCK_HOME = "$STOCK.home.HomeActivity"

    private fun texts(v: View, out: MutableList<TextView> = ArrayList()): List<TextView> {
        if (v is TextView) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }
    private fun home(action: Int) = KeyEvent(action, KeyEvent.KEYCODE_HOME)

    @Before fun setup() {
        Prefs.init(ctx); LO.resetForTest(); Prefs.launcherOverride = false
        BootReceiver.realBootForTest = false; X25Theme.launcherForTest = null
        LO.launcher = { _, i -> started += i }
        LO.homesForTest = mapOf(STOCK to setOf(STOCK_HOME))
        LO.nowForTest = 100_000L
    }
    @After fun tearDown() {
        LO.resetForTest(); Prefs.launcherOverride = false; BootReceiver.realBootForTest = null; MainActivity.aliveForTest = null
        X25Theme.launcherForTest = null; X25Theme.refreshLauncher(ctx)
    }

    @Test fun serviceIsDeclaredWithAccessibilityPermission() {
        val info = ctx.packageManager.getServiceInfo(LO.component(ctx), android.content.pm.PackageManager.GET_META_DATA)
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", info.permission)
        assertTrue(info.exported)
        assertTrue(info.metaData.containsKey("android.accessibilityservice"))
        assertEquals(LauncherOverrideAccessibilityService::class.java.name, info.name)
    }

    @Test fun systemListOfEnabledServicesIsRecognized() {
        val cn = LO.component(ctx)
        assertFalse(LO.enabledIn(null, cn)); assertFalse(LO.enabledIn("", cn))
        assertFalse(LO.enabledIn("com.other/.Service", cn))
        assertTrue(LO.enabledIn("com.other/.Service:" + cn.flattenToString(), cn))
        assertTrue(LO.enabledIn(cn.flattenToShortString(), cn))
        // odczyt z ustawień systemu
        assertFalse(LO.serviceEnabled(ctx))
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, cn.flattenToString())
        assertTrue(LO.serviceEnabled(ctx))
        // sama usługa bez przełącznika w aplikacji – opcja nieaktywna
        assertFalse(LO.active(ctx))
        Prefs.launcherOverride = true
        assertTrue(LO.active(ctx))
        X25Theme.refreshLauncher(ctx); assertTrue("HOME prowadzi na pulpit jak w trybie launchera", X25Theme.launcherHome)
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
    }

    @Test fun homeKeyOpensDashboardOnlyWhenOptionIsOn() {
        // wyłączone: klawisz przechodzi do systemu, nic się nie otwiera
        assertFalse(LO.onKey(ctx, home(KeyEvent.ACTION_DOWN))); assertFalse(LO.onKey(ctx, home(KeyEvent.ACTION_UP)))
        assertFalse(LO.onWindow(ctx, STOCK, STOCK_HOME))
        assertTrue(started.isEmpty())
        Prefs.launcherOverride = true; LO.serviceForTest = true
        // inne klawisze nietknięte
        assertFalse(LO.onKey(ctx, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        // HOME pochłonięty w obu fazach, pulpit otwierany raz – przy puszczeniu
        assertTrue(LO.onKey(ctx, home(KeyEvent.ACTION_DOWN))); assertTrue(started.isEmpty())
        assertTrue(LO.onKey(ctx, home(KeyEvent.ACTION_UP)))
        assertEquals(1, started.size)
        val i = started[0]
        assertEquals(LO.FLAGS, i.flags and LO.FLAGS)
        assertEquals(ctx.packageName, i.component!!.packageName)
        val expected = if (X25Theme.dashboardOn) ModernHomeActivity::class.java else MainActivity::class.java
        assertEquals(expected.name, i.component!!.className)
        // okno launchera tuż po HOME (to samo naciśnięcie) – bez drugiego otwarcia
        LO.nowForTest = 100_000L + LO.DEBOUNCE_MS - 1
        assertFalse(LO.onWindow(ctx, STOCK, STOCK_HOME)); assertEquals(1, started.size)
        LO.nowForTest = 100_000L + LO.DEBOUNCE_MS
        assertTrue(LO.onWindow(ctx, STOCK, STOCK_HOME)); assertEquals(2, started.size)
    }

    @Test fun onlyStockHomeScreenIsRedirected() {
        Prefs.launcherOverride = true
        assertTrue(LO.isSystemHome(ctx, STOCK, STOCK_HOME))
        // inne okno tego samego pakietu (panel, okno dialogowe) i inne aplikacje – bez reakcji
        assertFalse(LO.isSystemHome(ctx, STOCK, "$STOCK.dashboard.DashboardActivity"))
        assertFalse(LO.isSystemHome(ctx, STOCK, null))
        assertFalse(LO.isSystemHome(ctx, "com.netflix.ninja", "com.netflix.ninja.MainActivity"))
        assertFalse(LO.isSystemHome(ctx, ctx.packageName, MainActivity::class.java.name))
        assertFalse(LO.isSystemHome(ctx, "com.android.tv.settings", "com.android.tv.settings.FallbackHome"))
        assertFalse(LO.isSystemHome(ctx, null, null))
        // znany launcher spoza listy systemu
        assertTrue(LO.isSystemHome(ctx, "com.google.android.tvlauncher", "com.google.android.tvlauncher.MainActivity"))
        assertFalse(LO.isSystemHome(ctx, "com.google.android.tvlauncher", "android.widget.FrameLayout"))
        assertFalse(LO.onWindow(ctx, "com.netflix.ninja", "x.Y")); assertTrue(started.isEmpty())
    }

    @Test fun redirectLoopPausesTheService() {
        Prefs.launcherOverride = true
        var t = 100_000L
        var opened = 0
        repeat(LO.STORM_COUNT) { LO.nowForTest = t; if (LO.onWindow(ctx, STOCK, STOCK_HOME)) opened++; t += LO.DEBOUNCE_MS }
        assertEquals(LO.STORM_COUNT - 1, opened)
        // wstrzymanie: fabryczny ekran główny zostaje, HOME też nie przekierowuje
        LO.nowForTest = t + 1000; assertFalse(LO.onWindow(ctx, STOCK, STOCK_HOME))
        assertTrue(LO.onKey(ctx, home(KeyEvent.ACTION_UP))); assertEquals(opened, started.size)
        LO.nowForTest = t + LO.STORM_PAUSE_MS + 1; assertTrue(LO.onWindow(ctx, STOCK, STOCK_HOME))
    }

    @Test fun firstCallRightAfterBootRunsStartAction() {
        Prefs.launcherOverride = true; Prefs.homeBootId = ""
        BootReceiver.realBootForTest = true; MainActivity.aliveForTest = false
        val first = LO.intentFor(ctx)
        assertEquals(MainActivity::class.java.name, first.component!!.className)
        assertTrue(first.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false))
        assertFalse(first.getBooleanExtra(MainActivity.EXTRA_SKIP_START, true))
        // kolejne – bez akcji startowej
        val next = LO.intentFor(ctx)
        assertFalse(next.getBooleanExtra(MainActivity.EXTRA_FROM_BOOT, false))
    }

    @Test fun settingsToggleShowsStatusAndSetupDialog() {
        Prefs.permissionsAsked = true; Prefs.setupDone = true
        val key = "10|Uruchamianie i działanie w tle"
        Prefs.settingsClosed = Prefs.settingsClosed - key; Prefs.settingsOpen = (Prefs.settingsOpen - key) + key
        for (theme in listOf(ModernV2.ID, ModernTheme.ID)) {
            Ui.applyPreset(theme); Prefs.launcherOverride = false; LO.serviceForTest = false
            val ctl = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra("tab", 10)).setup()
            val s = ctl.get(); idle()
            fun all() = texts(s.window.decorView)
            val toggle = all().firstOrNull { it.text.toString() == LO.TITLE }
            assertNotNull("przełącznik w motywie $theme", toggle)
            assertTrue(all().any { it.text.toString() == LO.STATUS_NEEDED })
            val row = toggle!!.parent as View
            assertTrue(row.isFocusable && row.isClickable)
            row.performClick(); idle()
            assertTrue(Prefs.launcherOverride)
            // usługa nie działa → okno z instrukcją i przyciskiem do Ułatwień dostępu (osiągalnym pilotem)
            val d = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(d.isShowing)
            val open = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            assertEquals(LO.OPEN_ACCESSIBILITY, open.text.toString()); assertTrue(open.isFocusable)
            open.performClick(); idle()
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(s).nextStartedActivity.action)
            // powrót z ustawień systemu z włączoną usługą – stan odświeżony
            LO.serviceForTest = true
            ctl.pause().resume(); idle()
            assertTrue(all().any { it.text.toString() == LO.STATUS_ON })
            assertFalse(all().any { it.text.toString() == LO.STATUS_NEEDED })
            s.finish(); idle()
        }
    }
}
