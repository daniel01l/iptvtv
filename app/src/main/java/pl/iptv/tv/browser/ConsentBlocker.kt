package pl.iptv.tv.browser

import pl.iptv.tv.data.Prefs

/**
 * (po 7.46) Okna zgód na pliki cookie / RODO przy pierwszym wejściu na stronę – zamykane bez pokazywania.
 *
 * Skrypt [JS] (wstrzykiwany na starcie i po wczytaniu strony; idempotentny – `window.__dcb`):
 *  1. od razu ukrywa stylem kontenery znanych platform zgód (OneTrust, Cookiebot, Didomi, Quantcast, Usercentrics,
 *     Sourcepoint, consentmanager, TrustArc, CookieYes, Complianz, Funding Choices i ogólne „cookie banner”),
 *  2. klika w nich przycisk odmowy („Odrzuć”, „Tylko niezbędne”, „Reject”…), a gdy go nie ma – akceptacji
 *     („Akceptuję”, „Zgadzam się”, „Przejdź do serwisu”…) – strona zapamiętuje wybór i okno nie wraca,
 *  3. przywraca przewijanie strony zablokowane przez okno; obserwuje zmiany strony przez [WATCH_MS] (okna doładowywane).
 * Wyłączane w opcjach przeglądarki ([enabled] = [Prefs.browserConsent]).
 */
object ConsentBlocker {
    var enabled: Boolean get() = Prefs.browserConsent; set(v) { Prefs.browserConsent = v }

    const val WATCH_MS = 25_000

    private val handlers = java.util.WeakHashMap<android.webkit.WebView, androidx.webkit.ScriptHandler>()

    /**
     * Rejestracja na starcie KAŻDEGO dokumentu i ramki (także okien zgód w ramkach innych domen – Sourcepoint, Funding
     * Choices). `evaluateJavascript` w onPageStarted trafiał często jeszcze w poprzedni dokument, a onPageFinished na
     * stronach z reklamami przychodzi po wielu sekundach – okno zgody zdążyło się pokazać. Bez obsługi w WebView – false.
     */
    fun install(w: android.webkit.WebView): Boolean = runCatching {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) return false
        // wersja komputerowa w JS – sam skrypt sprawdza, czy UA strony to Windows (tryb domeny)
        androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, BrowserUa.DESKTOP_JS, setOf("*"))
        // listy filtrów (ukrywanie elementów – tylko gdy WebView ma most [FilterLists.Bridge]) i wideo (pilot w ramkach, pełny ekran)
        androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, FilterLists.JS, setOf("*"))
        PageMedia.refresh(w)
        refresh(w)
        true
    }.getOrDefault(false)

    /** Po zmianie przełącznika: skrypt zgód dodany / usunięty (działa od następnego wczytania strony). */
    fun refresh(w: android.webkit.WebView) {
        runCatching {
            handlers.remove(w)?.remove()
            if (enabled && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
                handlers[w] = androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, DOC_START_JS, setOf("*"))
        }
    }

    /** Na starcie dokumentu nie ma jeszcze `<head>` / `<body>` – [JS] sam czeka na DOMContentLoaded. */
    private val DOC_START_JS: String get() = JS

    /** Skrypt (pusty przy wyłączonej opcji). */
    fun script(): String = if (enabled) JS else ""

    private const val CONTAINERS = "#onetrust-consent-sdk,#onetrust-banner-sdk,#CybotCookiebotDialog,#CybotCookiebotDialogBodyUnderlay," +
        "#didomi-host,#didomi-notice,.didomi-popup-open .didomi-popup-backdrop,#qc-cmp2-container,.qc-cmp2-container,#usercentrics-root," +
        "#usercentrics-cmp-ui,[id^=sp_message_container],.message-overlay,#cmpbox,#cmpbox2,#cmpwrapper,.cmpboxBG,#truste-consent-track," +
        "#truste-consent-content,.truste_overlay,.truste_box_overlay,#consent_blackbar,.cky-consent-container,.cky-overlay,.cmplz-cookiebanner," +
        ".fc-consent-root,.fc-dialog-overlay,.fc-dialog-container,#cookie-law-info-bar,.cli-modal-backdrop,#cookie-notice,#cookieNotice,.cookie-notice," +
        "#cookie-banner,.cookie-banner,#cookiebanner,.cookiebanner,#cookies-banner,.cookies-banner,#cookieConsent,.cookieConsent," +
        "#cookie-consent,.cookie-consent,#gdpr-banner,.gdpr-banner,#rodo-popup,.rodo-popup,#rodo,.rodo,.cc-window,.cc-banner," +
        "#tcf-modal,.tcf-modal,[aria-label*=cookie i][role=dialog],[aria-label*=zgod i][role=dialog],[class*=consent-modal],[class*=ConsentModal]"

    /** Tekst przycisku odmowy / akceptacji (bez wielkości liter). */
    private const val REJECT = "nie wyra[zż]am|do not consent|don.t consent|odrzu[cć]|nie zgadzam|tylko (niezb[eę]dne|wymagane|konieczne)|niezb[eę]dne|reject|decline|deny|refuse|necessary only|only necessary|essential only|continue without|kontynuuj bez"
    private const val ACCEPT = "^consent$|wyra[zż]am zgod|zezw[oó]l|akceptuj|akceptuję|zaakceptuj|zgadzam|zgoda|przejd[zź] do serwisu|przejd[zź] dalej|rozumiem|accept|agree|allow all|got it|^ok$|i understand"

    /**
     * Znacznik `__dcb` dopiero po wstawieniu stylu: wstrzyknięcie w onPageStarted trafiało w pusty dokument (brak
     * `documentElement`) – błąd + ustawiony znacznik blokowały wszystkie późniejsze uruchomienia, okno zgody zostawało.
     */
    val JS: String get() = "(function(){var LOG=console.log.bind(console);var go=function(){" + BODY + "};" +
        "if(document.documentElement&&(document.head||document.body))go();else document.addEventListener('DOMContentLoaded',go);})()"

    private val BODY: String = "try{if(window.__dcb)return;var C='" + CONTAINERS + "';" +
        "var st=document.createElement('style');st.textContent=C+'{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important}';" +
        "(document.head||document.documentElement).appendChild(st);window.__dcb=1;" +
        "var R=new RegExp('" + REJECT + "','i'),A=new RegExp('" + ACCEPT + "','i');" +
        "function txt(b){return ((b.innerText||b.textContent||b.value||b.getAttribute('aria-label')||'')+'').trim().slice(0,80)}" +
        "var W=/cookie|consent|zgod|prywatno|personal data|dane osobowe|RODO|GDPR/i;" +
        // znane kontenery + otwarte shadow DOM (np. Usercentrics, nowe Funding Choices) + przyklejone nakładki z tekstem o zgodzie
        "function shadows(n,out,d){if(d>4)return;n.querySelectorAll('*').forEach(function(e){if(e.shadowRoot){out.push(e.shadowRoot);shadows(e.shadowRoot,out,d+1)}})}" +
        "function overlays(out){document.querySelectorAll('body > div,body > section,body > aside,body > dialog,body > div > div,[role=dialog],[aria-modal=true]').forEach(function(e){" +
        "try{if(out.indexOf(e)>=0)return;var s=getComputedStyle(e);if(s.display==='none'||s.visibility==='hidden')return;" +
        "if(s.position!=='fixed'&&s.position!=='sticky'&&e.getAttribute('aria-modal')!=='true')return;var t=(e.innerText||'');" +
        "if(t.length>20&&t.length<6000&&W.test(t))out.push(e)}catch(x){}})}" +
        "function roots(){var out=[];document.querySelectorAll(C).forEach(function(e){out.push(e)});" +
        "var sh=[];shadows(document,sh,0);sh.forEach(function(r){var k=r.querySelectorAll(C);if(k.length)k.forEach(function(e){out.push(e)});else if(W.test(r.textContent||''))out.push(r)});" +
        "overlays(out);return out}" +
        "function hide(r){try{var e=r.host||r;if(e&&e.style&&e!==document.body&&e!==document.documentElement)e.style.setProperty('display','none','important')}catch(x){}}" +
        "function pick(r,re){var bs=r.querySelectorAll('button,a[role=button],[role=button],input[type=button],input[type=submit],a.cc-btn,a[class*=btn]');" +
        "for(var i=0;i<bs.length;i++){var t=txt(bs[i]);if(t&&t.length<60&&t.indexOf('?')<0&&re.test(t))return bs[i]}return null}" +
        "var H=new WeakSet(),any=false,q=0;function run(){var rs=roots();" +
        // każde okno zgód osobno (strona bywa ma dwa – np. Complianz + Google Funding Choices pokazane później)
        "rs.forEach(function(r){if(H.has(r))return;var b=pick(r,R)||pick(r,A);if(!b)return;H.add(r);" +
        "any=true;try{b.click();LOG('[diptv] zgoda: '+txt(b))}catch(e){}setTimeout(function(){hide(r)},400)});if(!any)return;" +
        "[document.documentElement,document.body].forEach(function(e){if(!e)return;var s=getComputedStyle(e);if(s.overflow==='hidden'||s.overflowY==='hidden'){e.style.setProperty('overflow','auto','important')}" +
        "e.classList.remove('didomi-popup-open','sp-message-open','qc-cmp-ui-showing','cmp-open','modal-open','no-scroll','noscroll')})}" +
        "run();var mo=new MutationObserver(function(){if(q)return;q=setTimeout(function(){q=0;run()},300)});mo.observe(document.documentElement,{childList:true,subtree:true});" +
        "setTimeout(function(){try{mo.disconnect()}catch(e){}}," + WATCH_MS + ");" +
        "var n=0,iv=setInterval(function(){run();if(++n>25)clearInterval(iv)},1000);}catch(e){LOG('[diptv] blad zgod: '+e)}"
}
