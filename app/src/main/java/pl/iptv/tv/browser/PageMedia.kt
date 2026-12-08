package pl.iptv.tv.browser

import pl.iptv.tv.data.Prefs

/**
 * (po 7.46) Wideo na stronach – skrypt każdego dokumentu i ramki (także osadzonych odtwarzaczy z innej domeny):
 *  - polecenia pilota przez `postMessage` ([command]): ramka główna nie ma dostępu do `<video>` w ramce innej domeny,
 *    więc wysyła polecenie do wszystkich ramek, a skrypt w ramce wykonuje je na swoim wideo i przekazuje dalej w głąb;
 *    tylko stały zestaw poleceń ([COMMANDS]) – strona nie może nic zlecić aplikacji,
 *  - automatyczny pełny ekran ([Prefs.browserAutoFull]): duże wideo (≥ [BIG_FRACTION] okna) po rozpoczęciu odtwarzania
 *    przechodzi na pełny ekran (gest użytkownika – kliknięcie kursorem – jeszcze trwa).
 */
object PageMedia {
    const val BIG_FRACTION = 0.45
    val COMMANDS = setOf("toggle", "play", "pause", "fwd", "back", "fwd30", "back30")

    /** Ciało polecenia na zmiennej `v` (element wideo). */
    private const val APPLY = "function ap(v,c){try{if(c==='toggle'){if(v.paused)v.play();else v.pause()}else if(c==='play')v.play();" +
        "else if(c==='pause')v.pause();else{var s=c==='fwd'?10:c==='back'?-10:c==='fwd30'?30:c==='back30'?-30:0;" +
        "v.currentTime=Math.max(0,Math.min(isFinite(v.duration)?v.duration-0.5:1e9,v.currentTime+s))}return 1}catch(e){return 0}}"

    /** Wybór wideo: pełnoekranowe, inaczej grające, inaczej największe widoczne. */
    private const val PICK = "function pk(){var f=document.fullscreenElement||document.webkitFullscreenElement;" +
        "var vs=[].slice.call(document.querySelectorAll('video'));var v=f&&(f.tagName==='VIDEO'?f:f.querySelector&&f.querySelector('video'));" +
        "if(!v)v=vs.filter(function(x){return !x.paused&&!x.ended})[0];" +
        "if(!v)v=vs.filter(function(x){return x.clientWidth>0}).sort(function(a,b){return b.clientWidth*b.clientHeight-a.clientWidth*a.clientHeight})[0];return v}"

    private const val RELAY = "function rl(c){var fs=document.querySelectorAll('iframe');for(var i=0;i<fs.length;i++){try{fs[i].contentWindow.postMessage({__diptv:c},'*')}catch(e){}}return fs.length}"

    /** Skrypt na start dokumentu (każda ramka). */
    fun script(): String = "(function(){try{if(window.__dmd)return;window.__dmd=1;$APPLY;$PICK;$RELAY;" +
        "var OK=" + COMMANDS.joinToString(",", "{", "}") { "'$it':1" } + ";" +
        "window.addEventListener('message',function(e){var d=e.data;if(!d||typeof d.__diptv!=='string'||!OK[d.__diptv])return;" +
        "var v=pk();if(v)ap(v,d.__diptv);else rl(d.__diptv)});" +
        (if (Prefs.browserAutoFull) "document.addEventListener('play',function(e){try{var v=e.target;if(!v||v.tagName!=='VIDEO')return;" +
            "if(document.fullscreenElement||document.webkitFullscreenElement)return;" +
            // ramka główna: wideo ≥ 45 % okna; osadzony odtwarzacz (ramka): ≥ 25 % ekranu; ciche autoodtwarzanie (reklamy, tła) – nie
            "var a=v.clientWidth*v.clientHeight;var big=window.top===window?a>=innerWidth*innerHeight*$BIG_FRACTION:a>=screen.width*screen.height*0.25;" +
            "if(!big)return;if(v.muted&&v.autoplay&&!v.controls)return;" +
            "(v.requestFullscreen||v.webkitRequestFullscreen||v.webkitEnterFullscreen||function(){}).call(v)}catch(x){}},true);" else "") +
        "}catch(e){}})()"

    private val handlers = java.util.WeakHashMap<android.webkit.WebView, androidx.webkit.ScriptHandler>()

    /** Rejestracja / ponowna rejestracja (zmiana „pełny ekran po uruchomieniu”) skryptu na start dokumentu. */
    fun refresh(w: android.webkit.WebView) {
        runCatching {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) return
            handlers.remove(w)?.remove()
            handlers[w] = androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, script(), setOf("*"))
        }
    }

    /**
     * Polecenie z ramki głównej: wideo tej strony, a gdy go nie ma – ramki (wynik 2). 0 – na stronie nie ma wideo ani ramek
     * (klawisz idzie wtedy do WebView).
     */
    fun command(c: String): String {
        require(c in COMMANDS)
        return "(function(){$APPLY;$PICK;$RELAY;var v=pk();if(v){ap(v,'$c');return 1}return rl('$c')>0?2:0})()"
    }
}
