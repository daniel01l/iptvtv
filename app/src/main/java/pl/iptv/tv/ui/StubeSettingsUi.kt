package pl.iptv.tv.ui

import android.app.Activity
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.YouTubeTokens
import pl.iptv.tv.data.YtSession

/**
 * (7.39) Okno „Ustawienia STube” nad ekranem STube (ikona konta na pasku) – ten sam wygląd i mechanika co okno „Ustawienia
 * Stremio” ([StremioSettingsUi.sheet]): konto i sesja YouTube, region, odtwarzacz, SponsorBlock, kolejka, wygaszacz, wygląd,
 * historia. Wartości te same co w Ustawienia → YouTube ([Prefs]) – obie strony zawsze zgodne; pełna karta (klient OAuth, klucz API,
 * SmartTube, czyszczenie historii) pod pozycją „Wszystkie ustawienia YouTube…”.
 */
object StubeSettingsUi {
    const val TITLE = "Ustawienia STube"
    const val ALL = "Wszystkie ustawienia YouTube…"
    const val SESSION = "Konto YouTube (Sesja) – Dla Ciebie i Subskrypcje"
    const val SPOTIFY_NOTE = "Spotify: potrzebne tylko do prywatnych playlist w „＋ Dodaj playlistę” (publiczne działają bez konta). Oficjalne logowanie Spotify, sam odczyt playlist; wymaga własnego Client ID."
    const val SESSION_NOTE = "Sesja: logowanie na stronie Google w oknie aplikacji – ciasteczka zapisane tylko na tym urządzeniu (szyfrowane). " +
        "Daje spersonalizowaną stronę główną, składanki „Mix” i subskrypcje bez klucza API."

    private val QUALITIES = listOf(2160, 1440, 1080, 720, 480, 360)
    private val SPEEDS = listOf(50, 100, 125, 150, 200)
    private val AMBIENT = listOf(0, 2, 5, 10, 15, 30)

    fun items(host: Activity? = null): List<StremioSettingsUi.Item> = buildList {
        add(StremioSettingsUi.Item.Header("Konto"))
        if (YtSession.connected) {
            add(StremioSettingsUi.Item.Action("session", SESSION, { YtSessionUi.state() }) { a, refresh -> if (YtSession.expired) YtSessionUi.connect(a) { refresh() } else refresh() })
            add(StremioSettingsUi.Item.Action("session_out", YtSession.DISCONNECT) { a, refresh -> YtSessionUi.disconnect(a) { refresh() } })
        } else add(StremioSettingsUi.Item.Action("session", YtSession.CONNECT, { YtSessionUi.state() }) { a, refresh -> YtSessionUi.connect(a) { refresh() } })
        add(StremioSettingsUi.Item.Note(SESSION_NOTE))
        // (Po 7.40) konto Spotify – prywatne playlisty w „＋ Dodaj playlistę”
        if (pl.iptv.tv.data.SpotifyAccount.connected) add(StremioSettingsUi.Item.Action("spotify_out", pl.iptv.tv.data.SpotifyAccount.DISCONNECT, { SpotifyAccountUi.state() }) { a, refresh -> SpotifyAccountUi.disconnect(a) { refresh() } })
        else add(StremioSettingsUi.Item.Action("spotify", pl.iptv.tv.data.SpotifyAccount.CONNECT, { SpotifyAccountUi.state() }) { a, refresh -> SpotifyAccountUi.connect(a) { refresh() } })
        add(StremioSettingsUi.Item.Note(SPOTIFY_NOTE))
        // (7.39) logowanie kodem Google (OAuth) usunięte – starsze, zapisane logowanie można tylko wylogować
        if (YouTubeTokens.loggedIn) add(StremioSettingsUi.Item.Action("oauth", "Wyloguj starsze logowanie kodem Google", { "✔ " + YouTubeTokens.accountName.ifBlank { "zalogowano" } }) { a, refresh ->
            (a as? AppCompatActivity)?.let { act -> YouTubeAccountUi.logout(act) { refresh() } }
        })
        val L = pl.iptv.tv.data.StubeLocale
        add(StremioSettingsUi.Item.Choice("region", L.TITLE, L.OPTIONS.map { it.second }, emptyList(),
            { L.OPTIONS.indexOfFirst { o -> o.first.equals(Prefs.ytRegion, true) }.let { i -> if (i < 0) 1 else i } }) {
            Prefs.ytRegion = L.OPTIONS[it].first; pl.iptv.tv.data.YouTubeRepository.clearCache(); pl.iptv.tv.data.YtKeyless.clearCache(); YtSession.clearCache()
        })

        add(StremioSettingsUi.Item.Header("Odtwarzacz"))
        add(StremioSettingsUi.Item.Toggle("internal", "Wbudowany odtwarzacz (bez reklam)", { Prefs.stubeInternal }) { Prefs.stubeInternal = it })
        add(StremioSettingsUi.Item.Choice("quality", "Maksymalna jakość", QUALITIES.map { "${it}p" }, emptyList(),
            { QUALITIES.indexOf(Prefs.ytMaxHeight).let { i -> if (i < 0) 2 else i } }) { Prefs.ytMaxHeight = QUALITIES[it] })
        add(StremioSettingsUi.Item.Choice("speed", "Prędkość odtwarzania", SPEEDS.map { "%s×".format((it / 100f).toString()) }, emptyList(),
            { SPEEDS.indexOf(Prefs.ytSpeedPct).let { i -> if (i < 0) 1 else i } }) { Prefs.ytSpeedPct = SPEEDS[it] })
        add(StremioSettingsUi.Item.Toggle("members", pl.iptv.tv.data.YtSession.MEMBERS_TOGGLE, { Prefs.ytMembersVideos }) {
            Prefs.ytMembersVideos = it; pl.iptv.tv.data.YtSession.clearCache(); pl.iptv.tv.data.YtKeyless.clearCache() })
        add(StremioSettingsUi.Item.Toggle("autoplay", "Autoodtwarzanie następnej propozycji", { Prefs.ytAutoplay }) { Prefs.ytAutoplay = it })
        add(StremioSettingsUi.Item.Toggle("queue", "Po końcu filmu – następny z kolejki", { Prefs.queueAutoplay }) { Prefs.queueAutoplay = it })
        add(StremioSettingsUi.Item.Toggle("resume", "Wznawiaj filmy od miejsca przerwania", { Prefs.stubeResume }) { Prefs.stubeResume = it })
        add(StremioSettingsUi.Item.Toggle("sb", "SponsorBlock – pomijaj segmenty", { Prefs.sbEnabled }) { Prefs.sbEnabled = it })

        add(StremioSettingsUi.Item.Header("Muzyka i wygaszacz"))
        add(StremioSettingsUi.Item.Toggle("music", "Widok muzyczny (okładka, kolejka, tekst)", { Prefs.ytMusicView }) { Prefs.ytMusicView = it })
        add(StremioSettingsUi.Item.Toggle("lyrics", "Teksty piosenek (z internetu)", { Prefs.ytLyrics }) { Prefs.ytLyrics = it })
        add(StremioSettingsUi.Item.Choice("ambient", "Wygaszacz w pauzie", AMBIENT.map { if (it == 0) "Wyłączony" else "po $it min" }, emptyList(),
            { AMBIENT.indexOf(Prefs.ytAmbientMin).let { i -> if (i < 0) 2 else i } }) { Prefs.ytAmbientMin = AMBIENT[it] })
        add(StremioSettingsUi.Item.Choice("saver", StubeSaver.STYLE_TITLE, StubeSaver.Style.values().map { it.label }, emptyList(), { StubeSaver.style.ordinal }) { Prefs.ytSaverStyle = it })
        add(StremioSettingsUi.Item.Toggle("saver_music", StubeSaver.MUSIC_TOGGLE, { Prefs.ytSaverMusic }) { Prefs.ytSaverMusic = it })

        add(StremioSettingsUi.Item.Header("Wygląd i pasek"))
        add(StremioSettingsUi.Item.Choice("theme", "Motyw STube", StubeTheme.THEME_NAMES, emptyList(), { Prefs.stubeTheme.coerceIn(StubeTheme.THEMES.indices) }) { Prefs.stubeTheme = it })
        add(StremioSettingsUi.Item.Choice("layout", "Układ kafelków", StubeTheme.LAYOUTS.map { it.name }, emptyList(), { Prefs.stubeLayout.coerceIn(StubeTheme.LAYOUTS.indices) }) { Prefs.stubeLayout = it })
        if (host is STubeActivity) add(StremioSettingsUi.Item.Action("rail", "Pasek boczny – kolejność i widoczność ikon") { a, _ ->
            StremioSettingsUi.shown?.dismiss(); (a as? STubeActivity)?.editRailFromSettings() })

        add(StremioSettingsUi.Item.Header("Historia i telefon"))
        add(StremioSettingsUi.Item.Toggle("history", "Zapisuj historię wyszukiwania i oglądania", { Prefs.stubeHistory }) { Prefs.stubeHistory = it })
        if (pl.iptv.tv.BuildConfig.FULL_EDITION) add(StremioSettingsUi.Item.Action("ytcode", pl.iptv.tv.data.YtLounge.TITLE, { YtLoungeUi.state() }) { a, refresh -> (a as? AppCompatActivity)?.let { YtLoungeUi.show(it) { refresh() } } })
        add(StremioSettingsUi.Item.Action("phone", "Sterowanie z telefonu", { StubeRemoteUi.state() }) { a, refresh -> (a as? AppCompatActivity)?.let { StubeRemoteUi.show(it) { refresh() } } })
        add(StremioSettingsUi.Item.Action("all", ALL) { a, _ -> a.startActivity(Intent(a, SettingsActivity::class.java).putExtra("tab", SettingsActivity.YOUTUBE_TAB)) })
    }

    /** Okno ustawień nad bieżącym ekranem; [onClose] – po zamknięciu (ekran odświeża to, co zależy od ustawień). */
    fun show(a: Activity, onClose: () -> Unit = {}): android.app.Dialog = StremioSettingsUi.sheet(a, TITLE, { items(it) }, "session", onClose)
}
