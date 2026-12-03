package pl.iptv.tv.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** (Po 7.40) Prywatne playlisty w STube: YouTube przez połączoną sesję, Spotify przez połączone konto (Web API, PKCE). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V744PrivateListsTest {
    private val server = MockWebServer()
    private val ytBase = YtSession.base; private val spAuth = SpotifyAccount.authBase; private val spApi = SpotifyAccount.apiBase

    @After fun tearDown() {
        YtSession.base = ytBase; SpotifyAccount.authBase = spAuth; SpotifyAccount.apiBase = spApi
        YtSession.useStorage(null); SpotifyAccount.useStorage(null)
        runCatching { server.shutdown() }
    }

    private fun row(id: String, title: String) = """{"playlistVideoRenderer":{"videoId":"$id","title":{"runs":[{"text":"$title"}]},"shortBylineText":{"runs":[{"text":"Kanał"}]},"lengthText":{"simpleText":"3:05"}}}"""

    @Test fun youtubePlaylistParsersReadTitleVideosAndNestedToken() {
        val first = JSONObject("""{"metadata":{"playlistMetadataRenderer":{"title":"Moja prywatna"}},"contents":{"x":[${row("aaaaaaaaaaa", "Pierwszy")},${row("bbbbbbbbbbb", "Drugi")},
            {"continuationItemRenderer":{"continuationEndpoint":{"commandExecutorCommand":{"commands":[{"x":1},{"continuationCommand":{"token":"TOK"}}]}}}}],
            "sidebar":{"videoRenderer":{"videoId":"zzzzzzzzzzz","title":{"simpleText":"Propozycja"}}}}}""")
        assertEquals("Moja prywatna", YtSession.playlistTitle(first))
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb"), YtSession.playlistVideos(first).map { it.id })       // bez propozycji z boku
        assertEquals("PT3M5S", YtSession.playlistVideos(first).first().duration)
        assertEquals("TOK", YtSession.playlistToken(first))
        assertNull(YtSession.playlistToken(JSONObject("""{"contents":[${row("ccccccccccc", "x")}]}""")))
        assertEquals("Nagłówek", YtSession.playlistTitle(JSONObject("""{"header":{"pageHeaderRenderer":{"pageTitle":"Nagłówek"}}}""")))
    }

    @Test fun youtubePrivatePlaylistIsReadThroughSessionWithAllPages() = runBlocking {
        YtSession.useStorage(null)
        assertTrue(YtSession.save("SID=1; SAPISID=abc/def; __Secure-3PAPISID=abc/def; LOGIN_INFO=x"))
        server.enqueue(MockResponse().setBody("""{"metadata":{"playlistMetadataRenderer":{"title":"Prywatna"}},"contents":[${row("aaaaaaaaaaa", "A")},
            {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"T2"}}}}]}"""))
        server.enqueue(MockResponse().setBody("""{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${row("bbbbbbbbbbb", "B")}]}}]}"""))
        server.start(); YtSession.base = server.url("/").toString().trimEnd('/')
        val (name, vids) = YtSession.playlist("PLprivate12345")
        assertEquals("Prywatna", name); assertEquals(listOf("A", "B"), vids.map { it.title })
        val r1 = server.takeRequest(); val b1 = r1.body.readUtf8()
        assertTrue(b1.contains("\"browseId\":\"VLPLprivate12345\"")); assertTrue(r1.getHeader("Authorization")!!.startsWith("SAPISIDHASH "))
        assertTrue(server.takeRequest().body.readUtf8().contains("\"continuation\":\"T2\""))
        // bez sesji – jasny komunikat z kodem 401 (okno proponuje połączenie konta)
        YtSession.clear()
        val e = runCatching { YtSession.playlist("PLprivate12345") }.exceptionOrNull() as YtException
        assertEquals(401, e.http); assertEquals(YtSession.PRIVATE_NEEDS_SESSION, e.message)
    }

    @Test fun accountListsAndPrivateLinksAreRecognised() {
        assertEquals("WL", StubeLinks.classify("https://www.youtube.com/playlist?list=WL")!!.ref)
        assertEquals("LL", StubeLinks.classify("https://youtube.com/playlist?list=LL&si=x")!!.ref)
        assertEquals(StubeLinks.KIND_PLAYLIST, StubeLinks.classify("https://www.youtube.com/playlist?list=PLabcdefghij123")!!.kind)
        assertNull(StubeLinks.classify("https://www.youtube.com/watch?v=aaaaaaaaaaa&list=WLx"))
        assertEquals("WL", StubeImport.classify("https://www.youtube.com/playlist?list=WL")!!.id)
        assertEquals("playlist/37i9dQZF1DXcBWIGoYBM5M", StubeImport.classify("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc&pt=xyz")!!.id)
    }

    @Test fun spotifyPkceClientIdAndItemParser() {
        SpotifyAccount.useStorage(null)
        assertEquals("0123456789abcdef0123456789abcdef", SpotifyAccount.cleanClientId(" Client ID: 0123456789ABCDEF0123456789abcdef "))
        assertEquals("", SpotifyAccount.cleanClientId("moja-aplikacja"))
        // BASE64URL(SHA-256(verifier)) – wartość policzona niezależnie (openssl)
        assertEquals("9ikvlSRk0zDQZyPKSKTsRc0atpoVlXAi6cSvPtHeAm4", SpotifyAccount.challenge("dBjftJeZ4CVP-mB92K27uhbEJ1ZTFsJKu4oUeftSGk0"))
        SpotifyAccount.clientId = "0123456789abcdef0123456789abcdef"
        val url = SpotifyAccount.authUrl("verifier", "st")
        assertTrue(url.startsWith("https://accounts.spotify.com/authorize?")); assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A8765%2Fspotify-callback")); assertTrue(url.contains("playlist-read-private"))
        val (tracks, next) = SpotifyAccount.parseItems(JSONObject("""{"next":"https://api.spotify.com/v1/x?offset=100","items":[
            {"track":{"name":"Piosenka","duration_ms":185000,"artists":[{"name":"Ala"},{"name":"Ola"},{"name":"Ela"}]}},
            {"item":{"name":"Nowy format","artists":[{"name":"Zespół"}]}},
            {"track":{"name":"Podcast","type":"episode"}}, {"track":null}]}"""))
        assertEquals(listOf(StubeImport.Track("Ala, Ola", "Piosenka", 185), StubeImport.Track("Zespół", "Nowy format", 0)), tracks)
        assertEquals("https://api.spotify.com/v1/x?offset=100", next)
    }

    @Test fun spotifyPrivatePlaylistThroughConnectedAccount() = runBlocking {
        SpotifyAccount.useStorage(null)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(r: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val p = r.path.orEmpty()
                return when {
                    p.startsWith("/api/token") -> MockResponse().setBody("""{"access_token":"AT","refresh_token":"RT","expires_in":3600}""")
                    r.getHeader("Authorization") != "Bearer AT" -> MockResponse().setResponseCode(401)
                    p.startsWith("/v1/playlists/abc/items") -> MockResponse().setResponseCode(404)
                    p.startsWith("/v1/playlists/abc/tracks") -> MockResponse().setBody("""{"items":[{"track":{"name":"T1","artists":[{"name":"A1"}]}}],"next":null}""")
                    p.startsWith("/v1/playlists/abc") -> MockResponse().setBody("""{"name":"Tajna lista"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        SpotifyAccount.authBase = base; SpotifyAccount.apiBase = "$base/v1"
        // bez konta – 401 z komunikatem
        assertEquals(401, (runCatching { SpotifyAccount.tracks("playlist/abc") }.exceptionOrNull() as YtException).http)
        SpotifyAccount.clientId = "0123456789abcdef0123456789abcdef"
        SpotifyAccount.exchange("code", "verifier")
        assertTrue(SpotifyAccount.connected)
        val (name, tracks) = SpotifyAccount.tracks("playlist/abc")
        assertEquals("Tajna lista", name); assertEquals(listOf(StubeImport.Track("A1", "T1", 0)), tracks)
        // konto bez dostępu do listy
        assertEquals(SpotifyAccount.NO_ACCESS, runCatching { SpotifyAccount.tracks("playlist/inna") }.exceptionOrNull()?.message)
        SpotifyAccount.clear(); assertFalse(SpotifyAccount.connected)
    }
}
