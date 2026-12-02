package pl.iptv.tv.data

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.iptv.tv.data.AddonSearchRules as R

/**
 * (7.37) Limit źródeł wtyczki liczony osobno dla chmury i pozostałych; napisy Stremio – formaty plików, kolejność języków,
 * odsiew komunikatów błędów; archiwum – progi bufora.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V737Test {
    @Before fun setUp() { R.resetForTest(); StremioSubSearch.resetForTest() }
    @After fun tearDown() { R.resetForTest() }

    private val addon = "https://addon.example/manifest.json"
    private fun cloud(i: Int, q: String = "1080p") = StremioStream("Wtyczka", addon, name = "[RD+] $q", title = "Film.$i.$q.x264 ⚡", url = "https://addon.example/resolve/realdebrid/c$i/f.mkv")
    private fun other(i: Int, q: String = "1080p") = StremioStream("Wtyczka", addon, name = "[RD download] $q", title = "Film.$i.$q.x264", url = "https://addon.example/resolve/realdebrid/d$i/f.mkv")

    @Test fun limitIsCountedSeparatelyForCloudAndOtherSources() {
        val all = (1..8).map { cloud(it) } + (1..8).map { other(it) }
        assertTrue(all.take(8).all { it.isDebridCached() }); assertTrue(all.drop(8).none { it.isDebridCached() })
        // wszystkie rodzaje, limit 5: po 5 z chmury i 5 pozostałych (dawniej 5 łącznie – same z chmury)
        val five = R.apply(addon, all)
        assertEquals(5, five.count { it.isDebridCached() }); assertEquals(5, five.count { !it.isDebridCached() })
        R.update(addon) { it.copy(maxResultsPerResolution = 10) }
        assertEquals(16, R.apply(addon, all).size)                        // jest tylko po 8 – wszystkie
        R.update(addon) { it.copy(maxResultsPerResolution = 3) }
        val three = R.apply(addon, all)
        assertEquals(3, three.count { it.isDebridCached() }); assertEquals(3, three.count { !it.isDebridCached() })
        // tylko chmura: sam limit
        R.update(addon) { it.copy(kinds = setOf(R.KIND_CACHED)) }
        assertEquals(3, R.apply(addon, all).size); assertTrue(R.apply(addon, all).all { it.isDebridCached() })
        // tylko „do pobrania”: sam limit z tej grupy
        R.update(addon) { it.copy(kinds = setOf(R.KIND_DOWNLOAD), maxResultsPerResolution = 5) }
        assertEquals(5, R.apply(addon, all).size); assertTrue(R.apply(addon, all).none { it.isDebridCached() })
        // limit na każdą rozdzielczość osobno
        R.update(addon) { it.copy(kinds = R.KINDS.toSet(), maxResultsPerResolution = 2) }
        val mixed = all + (1..4).map { cloud(100 + it, "2160p") } + (1..4).map { other(100 + it, "2160p") }
        assertEquals(8, R.apply(addon, mixed).size)
    }

    @Test fun subtitleFormatsAreParsed() {
        val srt = "1\n00:00:01,000 --> 00:00:03,500\nPierwsza linia\n\n2\n00:00:04,000 --> 00:00:06,000\n<i>Druga</i> linia\n"
        assertEquals(listOf("Pierwsza linia", "Druga linia"), StremioSubs.parse(srt).map { it.text })
        val vtt = "WEBVTT\n\n00:01.000 --> 00:03.000\nTekst VTT\n"
        assertEquals(1000L, StremioSubs.parse(vtt).single().startMs)
        // MicroDVD: klatki przeliczane klatkażem filmu (pierwszy wiersz z samym klatkażem pomijany)
        val micro = "{1}{1}25.000\n{25}{75}Witaj|świecie\n{100}{150}{y:i}Kursywa\n"
        val m = StremioSubs.parse(micro, 25f)
        assertEquals(2, m.size); assertEquals(1000L, m[0].startMs); assertEquals(3000L, m[0].endMs); assertEquals("Witaj\nświecie", m[0].text); assertEquals("Kursywa", m[1].text)
        // MPL2: dziesiąte części sekundy
        val mpl = "[10][35]Pierwszy wiersz|/druga część\n[40][]Bez końca\n[90][120]Trzeci\n"
        val p = StremioSubs.parse(mpl)
        assertEquals(3, p.size); assertEquals(1000L, p[0].startMs); assertEquals(3500L, p[0].endMs); assertEquals("Pierwszy wiersz\ndruga część", p[0].text)
        assertEquals(4000L, p[1].startMs); assertEquals(7500L, p[1].endMs)
        // TMPlayer: wiersz znika, gdy zaczyna się następny
        val tmp = "00:00:05:Linia A\n00:00:07:Linia B\n"
        val t = StremioSubs.parse(tmp)
        assertEquals(5000L, t[0].startMs); assertEquals(7000L, t[0].endMs); assertEquals("Linia B", t[1].text)
        // ASS / SSA
        val ass = "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:01.50,0:00:04.00,Default,,0,0,0,,{\\an8}Napis, z przecinkiem\\Ndruga linia\n"
        val a = StremioSubs.parse(ass).single()
        assertEquals(1500L, a.startMs); assertEquals(4000L, a.endMs); assertEquals("Napis, z przecinkiem\ndruga linia", a.text)
        assertTrue(StremioSubs.parse("To nie są napisy").isEmpty())
        // plik SRT z wierszy (odtwarzacz czytający plik)
        assertTrue(StremioSubSearch.toSrt(m).startsWith("1\n00:00:01,000 --> 00:00:03,000\nWitaj\nświecie\n\n2\n"))
    }

    @Test fun subtitleEncodingsAndRanking() {
        val text = "Zażółć gęślą jaźń"
        assertEquals(text, StremioApi.decode(text.toByteArray(Charsets.UTF_8)))
        assertEquals(text, StremioApi.decode(text.toByteArray(charset("windows-1250"))))
        assertEquals(text, StremioApi.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)))
        fun s(lang: String, url: String = "http://s/$lang") = StremioSubtitle("id", url, lang, "Wtyczka")
        val list = listOf(s("ara"), s("eng"), s("ger"), s("pol", "http://s/pol1"), s("Polish", "http://s/pol2"), s("[❌] Failed to fetch"), s("spa"))
        val ok = list.filter(StremioSubSearch::usable)
        assertEquals(6, ok.size)
        val ranked = StremioSubSearch.rank(ok, preferred = "ger")
        assertEquals(listOf("pol", "Polish", "ger", "eng", "ara", "spa"), ranked.filterNot { SubTranslate.isTranslated(it) }.map { it.lang })
        // (7.40) propozycja tłumaczenia bezpośrednio pod angielskimi – także przy polskich napisach
        assertEquals(listOf("pol", "Polish", "ger", "eng", SubTranslate.LANG, "ara", "spa"), ranked.map { it.lang })
        assertEquals(listOf("pol", "Polish", "eng", "ara", "ger", "spa"), StremioSubSearch.rank(ok).filterNot { SubTranslate.isTranslated(it) }.map { it.lang })
        // kandydaci po nieudanym wczytaniu: ten sam język, od wybranych
        assertEquals(listOf("http://s/eng"), StremioSubSearch.sameLanguage(ok, ok.first { it.lang == "eng" }).map { it.url })
        assertEquals("Polski", StremioSubs.langName("Polish")); assertEquals("Polski", StremioSubs.langName("pol")); assertEquals("Angielski", StremioSubs.langName("english"))
    }

    @Test fun archiveUsesBiggerBufferThanLive() {
        val C = pl.iptv.tv.ui.AdaptiveLiveLoadControl
        assertTrue(C.ARCHIVE_START_MS > pl.iptv.tv.ui.Playback.LIVE_START_BUFFER_MS)
        assertTrue(C.ARCHIVE_REBUFFER_MS > pl.iptv.tv.ui.Playback.LIVE_REBUFFER_MS)
        val lc = pl.iptv.tv.ui.AdaptiveLiveLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 60_000, 500, 2_000).build(), 2_000)
        assertFalse(lc.archive); lc.archive = true; assertTrue(lc.archive)
    }
}
