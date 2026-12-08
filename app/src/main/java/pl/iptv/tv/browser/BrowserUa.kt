package pl.iptv.tv.browser

import android.content.Context
import android.webkit.WebSettings
import org.json.JSONObject
import pl.iptv.tv.data.Prefs

/**
 * (po 7.46, przeglądarka – etap 2) User-Agent zapisywany per domena ([Prefs.browserUa] – {domena: tryb}).
 * Domyślnie [DESKTOP] (pełne wersje stron – na ekranie TV czytelniejsze niż mobilne); [TV] – UA systemowego WebView
 * bez „; wv” (strony z wersją na telewizory), [MOBILE] – zredukowany UA telefonu Chrome („Android 10; K”).
 * Wersja Chrome brana z UA zainstalowanego WebView – strony nie widzą przestarzałej przeglądarki.
 */
object BrowserUa {
    const val DESKTOP = 0; const val TV = 1; const val MOBILE = 2
    val LABELS = listOf("Komputer (Desktop)", "Android TV", "Telefon (Mobile)")

    @Volatile private var system: String? = null
    private fun system(c: Context): String = system ?: runCatching { WebSettings.getDefaultUserAgent(c) }.getOrDefault("")
        .replace("; wv", "").ifEmpty { "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36" }
        .also { system = it }

    fun chromeVersion(ua: String) = Regex("Chrome/(\\d+)").find(ua)?.groupValues?.get(1) ?: "120"

    fun string(c: Context, mode: Int): String {
        val sys = system(c); val v = chromeVersion(sys)
        return when (mode) {
            TV -> sys
            MOBILE -> "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$v.0.0.0 Mobile Safari/537.36"
            else -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$v.0.0.0 Safari/537.36"
        }
    }

    private fun map(): JSONObject = runCatching { JSONObject(Prefs.browserUa) }.getOrDefault(JSONObject())
    fun modeFor(url: String): Int = BrowserStore.hostOf(url).takeIf { it.isNotEmpty() }?.let { map().optInt(it, DESKTOP) } ?: DESKTOP
    fun setMode(url: String, mode: Int) {
        val h = BrowserStore.hostOf(url).ifEmpty { return }
        val m = map(); if (mode == DESKTOP) m.remove(h) else m.put(h, mode)
        Prefs.browserUa = m.toString()
    }
    fun forUrl(c: Context, url: String) = string(c, modeFor(url))

    /**
     * Wersja komputerowa strony: UA Windows + Chrome, szeroki viewport, a tam, gdzie WebView to obsługuje (116+), także
     * nagłówki Client Hints `Sec-CH-UA-Mobile: ?0` / `Sec-CH-UA-Platform: "Windows"` – sam UA nie wystarczał: portale
     * czytały „mobile” z Client Hints i przekierowywały do pobrania aplikacji.
     */
    fun applyDesktop(c: Context, w: android.webkit.WebView) {
        val ua = string(c, DESKTOP)
        w.settings.userAgentString = ua
        w.settings.useWideViewPort = true
        w.settings.loadWithOverviewMode = true
        applyMetadata(w, desktop = true, ua = ua)
    }

    /** Client Hints zgodne z trybem (bez obsługi w WebView – bez zmian). */
    fun applyMetadata(w: android.webkit.WebView, desktop: Boolean, ua: String) {
        runCatching {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.USER_AGENT_METADATA)) return
            val v = chromeVersion(ua)
            val brands = listOf(
                androidx.webkit.UserAgentMetadata.BrandVersion.Builder().setBrand("Chromium").setMajorVersion(v).setFullVersion("$v.0.0.0").build(),
                androidx.webkit.UserAgentMetadata.BrandVersion.Builder().setBrand("Google Chrome").setMajorVersion(v).setFullVersion("$v.0.0.0").build(),
                androidx.webkit.UserAgentMetadata.BrandVersion.Builder().setBrand("Not_A Brand").setMajorVersion("24").setFullVersion("24.0.0.0").build())
            val md = androidx.webkit.UserAgentMetadata.Builder().setBrandVersionList(brands).setFullVersion("$v.0.0.0")
                .setMobile(!desktop).setPlatform(if (desktop) "Windows" else "Android")
                .setPlatformVersion(if (desktop) "10.0.0" else "10.0.0").setArchitecture(if (desktop) "x86" else "")
                .setModel(if (desktop) "" else "K").setBitness(if (desktop) 64 else 0).setWow64(false).build()
            androidx.webkit.WebSettingsCompat.setUserAgentMetadata(w.settings, md)
        }
    }

    /**
     * Skrypt wstrzykiwany na starcie strony w trybie komputerowym: `navigator.platform`, `maxTouchPoints`, `userAgentData`
     * – wykrywanie telefonu w JS (ekran pobierania aplikacji) widzi komputer.
     */
    const val DESKTOP_JS = "(function(){try{if(!/Windows NT/.test(navigator.userAgent))return;var d=function(o,k,v){try{Object.defineProperty(o,k,{get:function(){return v},configurable:true})}catch(e){}};" +
        "d(Navigator.prototype,'platform','Win32');d(Navigator.prototype,'maxTouchPoints',0);" +
        "var u=navigator.userAgentData;if(u){var b=u.brands;d(Navigator.prototype,'userAgentData',{brands:b,mobile:false,platform:'Windows'," +
        "getHighEntropyValues:function(){return Promise.resolve({brands:b,mobile:false,platform:'Windows',platformVersion:'10.0.0',architecture:'x86',bitness:'64',model:''})}," +
        "toJSON:function(){return{brands:b,mobile:false,platform:'Windows'}}});}" +
        "if(window.matchMedia){var mm=window.matchMedia.bind(window);window.matchMedia=function(q){if(/(pointer\\s*:\\s*coarse)|(hover\\s*:\\s*none)/.test(q))" +
        "return{matches:false,media:q,onchange:null,addListener:function(){},removeListener:function(){},addEventListener:function(){},removeEventListener:function(){},dispatchEvent:function(){return false}};return mm(q)}}" +
        "}catch(e){}})()"
}
