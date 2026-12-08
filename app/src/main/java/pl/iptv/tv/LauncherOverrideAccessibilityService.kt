package pl.iptv.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.ui.LauncherOverride

/**
 * (Po 7.40) Usługa ułatwień dostępu opcji „Zastąp bieżący launcher”: przechwytuje klawisz HOME i wykrywa okno fabrycznego
 * ekranu głównego – w obu przypadkach otwiera pulpit aplikacji ([LauncherOverride]). Nie czyta treści okien
 * (`canRetrieveWindowContent` = false). Przy wyłączonym przełączniku w Ustawieniach nie nasłuchuje niczego ([applyState]).
 */
class LauncherOverrideAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: LauncherOverrideAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching { Prefs.init(this) }
        applyState()
        runCatching { pl.iptv.tv.ui.X25Theme.refreshLauncher(this) }
    }

    /** Nasłuch okien i filtr klawiszy tylko przy włączonej opcji – wyłączona nie kosztuje nic (klawisze nie przechodzą przez usługę). */
    fun applyState() {
        runCatching {
            val info = serviceInfo ?: return
            val on = LauncherOverride.wanted()
            // (po 7.46) przypisania klawiszy pilota w całym systemie – filtr klawiszy także bez „Zastąp bieżący launcher”
            val keys = on || pl.iptv.tv.ui.GlobalKeyDispatcher.systemWanted()
            info.eventTypes = if (on) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
            info.flags = if (keys) info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            else info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            serviceInfo = info
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        runCatching { LauncherOverride.onWindow(this, event.packageName?.toString(), event.className?.toString()) }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean =
        runCatching { LauncherOverride.onKey(this, event) || pl.iptv.tv.ui.GlobalKeyDispatcher.systemKey(this, event) }.getOrDefault(false)

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        runCatching { pl.iptv.tv.ui.X25Theme.refreshLauncher(this) }
        // (Po 7.41) system (np. TCL) wyłączył usługę, a opcja jest włączona – po pełnej konfiguracji aplikacja włącza ją z powrotem
        val app = applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ runCatching { pl.iptv.tv.ui.LauncherSetup.ensureService(app) } }, 1500)
        return super.onUnbind(intent)
    }

    override fun onDestroy() { instance = null; super.onDestroy() }
}
