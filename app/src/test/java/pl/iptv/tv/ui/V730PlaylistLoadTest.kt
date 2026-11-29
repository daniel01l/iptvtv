package pl.iptv.tv.ui

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.HttpStatusException
import pl.iptv.tv.data.M3uParser
import pl.iptv.tv.data.M3uVod
import pl.iptv.tv.data.PlaylistCancelledException
import pl.iptv.tv.data.PlaylistErrors
import pl.iptv.tv.data.PlaylistFormatException
import pl.iptv.tv.data.PlaylistProgress
import pl.iptv.tv.data.PlaylistScope
import pl.iptv.tv.data.PlaylistSource
import pl.iptv.tv.data.PlaylistState
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.Repository
import pl.iptv.tv.data.VodLibrary
import pl.iptv.tv.data.Xtream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * 7.30 – wczytywanie ogromnych list: zakres Live TV / VOD w parserze (pozycje poza zakresem nie tworzą kanałów), wykrywanie listy
 * mieszanej i pytanie o zakres tylko wtedy, „Dociągnij VOD” bez ponownego pobierania, źródła GZIP / XSPF / JSON, strona HTML jako
 * błąd formatu, adres Xtream `get.php` → API `player_api.php` z powrotem do M3U przy błędzie, odcinki seriali na żądanie.
 */
@RunWith(AndroidJUnit4::class)
@LooperMode(LooperMode.Mode.PAUSED)
class V730PlaylistLoadTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private var server: MockWebServer? = null

    private val MIXED = "﻿#EXTM3U\r\n" +
        "#EXTINF:-1 tvg-id=\"tvp1\" group-title=\"Ogólne\",TVP 1 HD\r\nhttp://srv/live/u/p/1.ts\r\n" +
        "#EXTINF:-1 group-title=\"Ogólne\",TVP 2 HD\r\nhttp://srv/u/p/2\r\n" +
        "#EXTINF:-1 group-title=\"Filmy\",Kino na żywo\r\nhttp://srv/u/p/3.ts\r\n" +
        "<html>śmieci</html>\r\nto nie jest adres\r\n" +
        "#EXTINF:-1 group-title=\"VOD | Filmy\",Szybki film (2021)\r\nhttp://srv/movie/u/p/101.mp4\r\n" +
        "#EXTINF:-1 tvg-type=\"movie\" group-title=\"VOD\",Film bez rozszerzenia\r\nhttp://srv/x/102\r\n" +
        "#EXTINF:-1 group-title=\"Seriale\",Detektyw S01E01\r\nhttp://srv/series/u/p/201.mkv\r\n"

    @Before fun setup() {
        Prefs.playlistsJson = "[]"; Prefs.playlistScopes = "{}"; Prefs.activePlaylist = "main"; Prefs.vodSeparate = true
        Repository.resetAllEdits(); Repository.clearPlaylist(); VodLibrary.resetForTest()
        File(ctx.filesDir, "playlist.m3u").delete()
    }

    @After fun tearDown() {
        server?.shutdown(); server = null
        Prefs.playlistScopes = "{}"; Prefs.playlistsJson = "[]"; Repository.clearPlaylist(); VodLibrary.resetForTest()
        File(ctx.filesDir, "playlist.m3u").delete()
    }

    private fun file(name: String, text: String) = File(ctx.filesDir, name).apply { writeText(text) }

    @Test fun parserScopesCountsAndSkipsJunk() {
        val st = M3uParser.Stats()
        val scan = M3uParser.parse(MIXED.reader(), stats = st, collect = false)
        assertTrue(scan.channels.isEmpty())
        assertEquals(3, st.live); assertEquals(3, st.vod); assertEquals(2, st.skipped)
        val all = M3uParser.parse(MIXED)
        assertEquals(6, all.channels.size); assertEquals("TVP 1 HD", all.channels[0].name); assertEquals((1..6).toList(), all.channels.map { it.number })
        val live = M3uParser.parse(MIXED.reader(), PlaylistScope.LIVE)
        assertEquals(listOf("TVP 1 HD", "TVP 2 HD", "Kino na żywo"), live.channels.map { it.name })        // kanał filmowy na żywo zostaje
        val vod = M3uParser.parse(MIXED.reader(), PlaylistScope.VOD)
        assertEquals(listOf("Szybki film (2021)", "Film bez rozszerzenia", "Detektyw S01E01"), vod.channels.map { it.name })
        // współdzielone napisy grup
        assertSame(all.channels[0].group, all.channels[1].group)
        // klucze kanałów Live TV takie same w obu zakresach (ulubione i edycje przetrwają dociągnięcie VOD)
        assertEquals(live.channels.map { it.key }, all.channels.take(3).map { it.key })
        assertTrue(M3uParser.isStrongVod("http://a/b/film.MKV?token=1", ""))
        assertFalse(M3uParser.isStrongVod("http://a/movie/u/p/1.mp4", "live"))
        assertFalse(M3uParser.isStrongVod("http://a/u/p/1.ts", ""))
    }

    @Test fun xtreamAddressDetection() {
        val c = Xtream.detect("  http://host.tv:8080/sub/GET.php?username=jan&password=tajne&type=m3u_plus&output=m3u8 ")!!
        assertEquals(Xtream.Creds("http://host.tv:8080/sub", "jan", "tajne", "m3u8"), c)
        assertEquals("ts", Xtream.detect("https://host.tv/get.php?username=a&password=b")!!.output)
        assertEquals("https://host.tv", Xtream.detect("https://host.tv/get.php?username=a&password=b")!!.base)
        assertNull(Xtream.detect("http://host.tv/get.php?username=a&password="))
        assertNull(Xtream.detect("http://host.tv/lista.m3u?username=a&password=b"))
        assertNull(Xtream.detect("/sdcard/get.php"))
    }

    @Test fun sourcesGzipXspfJsonAndHtml() {
        val p = PlaylistProgress(null)
        val out = File(ctx.filesDir, "src.out")
        // GZIP wykrywany po nagłówku (nazwa bez .gz)
        val gz = File(ctx.filesDir, "lista.bin").apply { GZIPOutputStream(outputStream()).use { it.write(MIXED.toByteArray()) } }
        PlaylistSource.fetch(ctx, gz.absolutePath, out, p)
        assertEquals(6, out.reader().use { M3uParser.parse(it) }.channels.size)
        // XSPF
        val xspf = file("l.xspf", """<?xml version="1.0" encoding="UTF-8"?><playlist version="1" xmlns="http://xspf.org/ns/0/"><trackList>
            <track><location>http://srv/1.ts</location><title>Jedynka "HD"</title><image>http://l/1.png</image><album>Ogólne</album></track>
            <track><location>http://srv/film.mp4</location><title>Film</title></track></trackList></playlist>""")
        PlaylistSource.fetch(ctx, "file://" + xspf.absolutePath, out, p)
        val x = out.reader().use { M3uParser.parse(it) }.channels
        assertEquals(listOf("Jedynka 'HD'", "Film").size, x.size)
        assertEquals("http://srv/1.ts", x[0].url); assertEquals("http://l/1.png", x[0].logo); assertEquals("Ogólne", x[0].group)
        // JSON – tablica i obiekt z tablicą
        val json = file("l.json", """{"channels":[{"name":"A","url":"http://srv/a.ts","group":"G","logo":"http://l/a.png","tvg_id":"a.pl"},
            {"title":"B","stream_url":"http://srv/b.mkv","category":"Filmy","id":7,"x":null,"ok":true},{"name":"bez adresu"}]}""")
        PlaylistSource.fetch(ctx, json.absolutePath, out, p)
        val j = out.reader().use { M3uParser.parse(it) }.channels
        assertEquals(listOf("A", "B"), j.map { it.name }); assertEquals("a.pl", j[0].tvgId); assertEquals("Filmy", j[1].group)
        // strona HTML zamiast listy – błąd formatu
        val html = file("l.m3u", "<!DOCTYPE html><html><body>403</body></html>")
        try { PlaylistSource.fetch(ctx, html.absolutePath, out, p); fail("HTML") } catch (e: PlaylistFormatException) { assertTrue(PlaylistErrors.describe(e).contains("HTML")) }
        assertTrue(PlaylistErrors.describe(HttpStatusException(404, "http://x")).contains("HTTP 404"))
        assertTrue(PlaylistErrors.describe(java.net.SocketTimeoutException()).contains("timeout"))
        assertTrue(PlaylistErrors.describe(OutOfMemoryError()).contains("pamięci"))
    }

    @Test fun mixedFileAsksOnceLiveFirstThenVodWithoutReading() = runBlocking {
        val f = file("mixed730.m3u", MIXED)
        var asked = 0; var counts = 0 to 0
        val n = Repository.loadPlaylist(f.absolutePath, choose = { l, v -> asked++; counts = l to v; PlaylistScope.LIVE })
        assertEquals(1, asked); assertEquals(3 to 3, counts)
        assertEquals(3, n); assertEquals(3, Repository.allChannels.size)
        assertTrue(Repository.vodPending())
        assertTrue(VodLibrary.current().movies.none { it.channel.url.contains("/movie/") })
        // ponowny start aplikacji: kopia pełna, zakres zapamiętany
        Repository.clearPlaylist(); assertTrue(Repository.loadPlaylistFromCache()); assertEquals(3, Repository.allChannels.size)
        // odświeżenie w tle (bez pytania) – ten sam zakres
        assertEquals(3, Repository.loadPlaylist(f.absolutePath))
        // dociągnięcie VOD: źródło usunięte – wystarcza kopia; kanały zostają
        val keys = Repository.allChannels.map { it.key }
        f.delete()
        assertEquals(3, Repository.loadVodPart())
        assertFalse(Repository.vodPending())
        assertEquals(6, Repository.allChannels.size); assertEquals(keys, Repository.allChannels.take(3).map { it.key })
        assertEquals(3, Repository.channels.size)                                   // Live TV bez filmów (vodSeparate)
        val cat = VodLibrary.current()
        assertEquals(2, cat.movies.size); assertEquals(1, cat.series.size)
    }

    @Test fun singleKindSourceNeverAsksAndCancelKeepsOldList() = runBlocking {
        val live = file("live730.m3u", "#EXTM3U\n#EXTINF:-1,A\nhttp://srv/1.ts\n#EXTINF:-1,B\nhttp://srv/2.ts\n")
        var asked = 0
        assertEquals(2, Repository.loadPlaylist(live.absolutePath, choose = { _, _ -> asked++; PlaylistScope.VOD }))
        assertEquals(0, asked); assertFalse(Repository.vodPending())
        val vod = file("vod730.m3u", "#EXTM3U\n#EXTINF:-1,F\nhttp://srv/movie/u/p/1.mp4\n")
        assertEquals(1, Repository.loadPlaylist(vod.absolutePath, choose = { _, _ -> asked++; PlaylistScope.LIVE }))
        assertEquals(0, asked)
        // anulowanie wyboru – wyjątek, dotychczasowa lista i źródło bez zmian, plik tymczasowy usunięty
        val mixed = file("mixed730b.m3u", MIXED)
        try { Repository.loadPlaylist(mixed.absolutePath, choose = { _, _ -> null }); fail("anulowanie") } catch (_: PlaylistCancelledException) {}
        assertEquals(1, Repository.allChannels.size); assertEquals(vod.absolutePath, Prefs.playlistSource)
        assertFalse(File(ctx.filesDir, "playlist.m3u.part").exists())
        // „Tylko VOD” i „Wszystko”
        assertEquals(3, Repository.loadPlaylist(mixed.absolutePath, choose = { _, _ -> PlaylistScope.VOD }))
        assertEquals(PlaylistScope.VOD, PlaylistState.get()!!.scope); assertFalse(Repository.vodPending())
        assertEquals(6, Repository.loadPlaylist(mixed.absolutePath, choose = { _, _ -> PlaylistScope.ALL }))
        // pusta / błędna treść
        val empty = file("empty730.m3u", "#EXTM3U\n")
        try { Repository.loadPlaylist(empty.absolutePath); fail("pusta") } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("nie zawiera")) }
        assertEquals(6, Repository.allChannels.size)
    }

    // ---------------- Xtream API ----------------

    private val LIVE_JSON = """[{"num":1,"name":"TVP 1 HD","stream_type":"live","stream_id":11,"stream_icon":"http://l/1.png","epg_channel_id":"tvp1.pl","category_id":"1","tv_archive":1,"tv_archive_duration":"3","direct_source":""},
        {"num":2,"name":"Polsat","stream_id":"12","stream_icon":null,"epg_channel_id":null,"category_id":"1","tv_archive":0,"direct_source":"http://cdn/polsat.m3u8"}]"""
    private val VOD_JSON = """[{"name":"Film A (2020)","stream_id":101,"stream_icon":"http://l/a.jpg","category_id":"5","container_extension":"mkv"},
        {"name":"Film B","stream_id":102,"category_id":"5"}]"""
    private val SERIES_JSON = """[{"name":"Detektyw","series_id":7,"cover":"http://l/d.jpg","genre":"Kryminał","category_id":"9"}]"""
    private val INFO_JSON = """{"seasons":[],"info":{"name":"Detektyw"},"episodes":{"1":[{"id":"501","episode_num":2,"title":"Trop","container_extension":"mkv","season":1,"info":{"x":[1,2]}},
        {"id":"500","episode_num":"1","title":"","container_extension":"mp4"}],"2":[{"id":"510","episode_num":1,"title":"Powrót"}]}}"""

    private fun xtreamServer(auth: Int = 1, vodFails: Boolean = false): MutableList<String> {
        val hits = java.util.Collections.synchronizedList(ArrayList<String>())
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(r: RecordedRequest): MockResponse {
                    val u = r.requestUrl!!
                    if (u.encodedPath.endsWith("/get.php")) { hits += "m3u"; return MockResponse().setBody(MIXED) }
                    val a = u.queryParameter("action") ?: "auth"; hits += a
                    return MockResponse().setBody(when (a) {
                        "auth" -> """{"user_info":{"username":"jan","auth":$auth,"status":"Active"},"server_info":{"url":"x"}}"""
                        "get_live_categories" -> """[{"category_id":"1","category_name":"Ogólne","parent_id":0}]"""
                        "get_vod_categories" -> """[{"category_id":"5","category_name":"Filmy PL"}]"""
                        "get_series_categories" -> """[{"category_id":"9","category_name":"Seriale PL"}]"""
                        "get_live_streams" -> LIVE_JSON
                        "get_vod_streams" -> if (vodFails) return MockResponse().setResponseCode(500) else VOD_JSON
                        "get_series" -> SERIES_JSON
                        "get_series_info" -> INFO_JSON
                        else -> "[]"
                    })
                }
            }
            start()
        }
        return hits
    }
    private fun getPhp() = server!!.url("/get.php").toString() + "?username=jan&password=tajne&type=m3u_plus&output=ts"

    @Test fun xtreamApiLiveFirstThenVodAndSeriesOnDemand() = runBlocking {
        val hits = xtreamServer()
        val base = server!!.url("/").toString().trimEnd('/')
        val src = getPhp()
        var counts = 0 to 0
        assertEquals(2, Repository.loadPlaylist(src, choose = { l, v -> counts = l to v; PlaylistScope.LIVE }))
        assertEquals(1 to 2, counts)                                                // kategorie: 1 Live, 1 VOD + 1 seriali
        assertFalse("m3u" in hits); assertFalse("get_vod_streams" in hits); assertFalse("get_series" in hits)
        assertEquals(src, Prefs.playlistSource)                                     // zapisane źródło – nadal get.php
        val tvp = Repository.allChannels[0]
        assertEquals("$base/live/jan/tajne/11.ts", tvp.url); assertEquals("tvp1.pl", tvp.tvgId); assertEquals("Ogólne", tvp.group)
        assertEquals("xc", tvp.catchupType); assertEquals(3, tvp.catchupDays)
        assertEquals("http://cdn/polsat.m3u8", Repository.allChannels[1].url); assertFalse(Repository.allChannels[1].hasCatchup)
        assertTrue(Repository.vodPending())
        // dociągnięcie: filmy + seriale dopisane, kanały bez ponownego pobierania
        hits.clear()
        assertEquals(3, Repository.loadVodPart())
        assertFalse("get_live_streams" in hits); assertTrue("get_vod_streams" in hits); assertTrue("get_series" in hits)
        assertEquals(5, Repository.allChannels.size); assertEquals(2, Repository.channels.size); assertFalse(Repository.vodPending())
        val cat = VodLibrary.current()
        assertEquals(listOf("$base/movie/jan/tajne/101.mkv", "$base/movie/jan/tajne/102.mp4"), cat.movies.map { it.channel.url })
        assertEquals("Detektyw", cat.series.single().title)
        assertEquals("7", Xtream.seriesId(cat.series.single().episodes.single().channel.url))
        assertNull(cat.channelFor(cat.series.single().episodes.single().id))        // sam tytuł serialu nie jest adresem do odtworzenia
        // odcinki na żądanie
        val eps = Xtream.episodes(Xtream.active()!!, "7")
        assertEquals(listOf("500", "501", "510"), eps.map { it.id }); assertEquals(listOf(1, 1, 2), eps.map { it.season })
        val id = Xtream.episodeId("7", eps[1])
        assertTrue(M3uVod.isM3uId(id))
        assertEquals("$base/series/jan/tajne/501.mkv", cat.channelFor(id)!!.url)
        // kopia lokalna (offline) zawiera wszystko
        Repository.clearPlaylist(); assertTrue(Repository.loadPlaylistFromCache()); assertEquals(5, Repository.allChannels.size)
    }

    @Test fun xtreamAllAtOnceKeepsLiveWhenVodFailsAndFallsBackToM3u() = runBlocking {
        var hits = xtreamServer(vodFails = true)
        assertEquals(2, Repository.loadPlaylist(getPhp(), choose = { _, _ -> PlaylistScope.ALL }))
        assertTrue(Repository.vodPending()); assertFalse("m3u" in hits)             // kanały działają, VOD do dociągnięcia
        server!!.shutdown()
        // brak autoryzacji w API → zwykła lista M3U z tego samego adresu
        hits = xtreamServer(auth = 0)
        val src = getPhp()
        assertEquals(6, Repository.loadPlaylist(src))
        assertTrue("m3u" in hits); assertFalse("get_live_streams" in hits)
        assertEquals(src, Prefs.playlistSource); assertFalse(PlaylistState.get()!!.api)
    }

    @Test fun httpErrorIsReportedWithCode() = runBlocking {
        server = MockWebServer().apply { dispatcher = object : Dispatcher() { override fun dispatch(r: RecordedRequest) = MockResponse().setResponseCode(403) }; start() }
        try { Repository.loadPlaylist(server!!.url("/lista.m3u").toString()); fail("403") }
        catch (e: HttpStatusException) { assertEquals(403, e.code); assertTrue(PlaylistErrors.describe(e).contains("HTTP 403")) }
    }
}
