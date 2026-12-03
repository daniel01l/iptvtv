package pl.iptv.tv.ui

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import pl.iptv.tv.data.NarratorTts
import pl.iptv.tv.data.Prefs
import pl.iptv.tv.data.SponsorBlock
import pl.iptv.tv.data.StremioSubs
import pl.iptv.tv.data.StubeDatabase
import pl.iptv.tv.data.StubeHistory
import pl.iptv.tv.data.YtCandidate
import pl.iptv.tv.data.YtKeyless
import pl.iptv.tv.data.YtPlayable
import pl.iptv.tv.data.YtStreams
import pl.iptv.tv.data.YtVideo
import java.time.Duration

/**
 * (7.40) Odtwarzacz STube: ◄ ► przy ukrytym panelu pokazują wyłącznie dolny pasek postępu (oba motywy – puszczenie klawisza nie
 * otwiera panelu), ⏯ w panelu v2 osiągalny z rzędu funkcji; Lektor AI: głos ElevenLabs z wpisu użytkownika, opis błędu usługi,
 * łańcuch silników, poziomy głośności filmu.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class V740Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun idle(ms: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun waitFor(cond: () -> Boolean) { repeat(60) { idle(100); Thread.sleep(10); if (cond()) return } }
    private lateinit var db: StubeDatabase
    private lateinit var server: MockWebServer

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, StubeDatabase::class.java).allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
        StubeHistory.useDatabase(db)
        server = MockWebServer().apply { dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                if (request.path!!.startsWith("/sb/")) MockResponse().setBody("[]") else MockResponse().setResponseCode(404)
        } }
        server.start()
        SponsorBlock.apiBase = server.url("/sb").toString().trimEnd('/')
        Prefs.permissionsAsked = true; Prefs.setupDone = true; Prefs.stubeResume = false; Prefs.stubeInternal = true
        Prefs.ytQuality = 0; Prefs.ytSubLang = ""; Prefs.ytApiKey = ""; Prefs.ytMusicView = false
        YtEqSession.factory = { YtEqSession(null as YtEqSession.Device?) }
        YtKeyless.clearCache()
        YtKeyless.source = object : YtKeyless.Source {
            override fun kiosk(id: String) = emptyList<YtVideo>()
            override fun search(q: String) = emptyList<YtVideo>()
        }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    @After fun tearDown() {
        YtStreams.resolverOverride = null; YtEqSession.factory = null
        YtEngine.releasePlayer(); YtEngine.listeners.clear()
        YtKeyless.source = YtKeyless.NewPipeSource; YtKeyless.clearCache()
        Ui.applyPreset(ModernTheme.ID); Ui.changed()
        Prefs.narratorVoice = 0; Prefs.narratorEngine = 0; Prefs.narratorElevenKey = ""; Prefs.narratorElevenVoice = ""; Prefs.narratorAzureKey = ""; Prefs.narratorOpenAiKey = ""
        server.shutdown(); StubeHistory.useDatabase(null); db.close()
    }

    private fun player(): org.robolectric.android.controller.ActivityController<YtPlayerActivity> {
        YtStreams.resolverOverride = { YtPlayable.Muxed("Rozmowa o filmach", 600, YtCandidate(server.url("/v.mp4").toString(), 360), emptyList(), emptyList(), channel = "Kanał Autora") }
        val c = Robolectric.buildActivity(YtPlayerActivity::class.java, YtPlayerActivity.intent(ctx, YtVideo("abcdefghijk", "Rozmowa o filmach", "Kanał Autora"))).setup()
        waitFor { YtEngine.playable != null && c.get().player != null }
        idle(300)
        val a = c.get(); val d = a.window.decorView
        val w = a.resources.displayMetrics.widthPixels; val h = a.resources.displayMetrics.heightPixels
        d.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); d.layout(0, 0, w, h)
        return c
    }

    private fun pv(v: View): androidx.media3.ui.PlayerView? = v as? androidx.media3.ui.PlayerView
        ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { pv(g.getChildAt(it)) } }

    private fun press(a: YtPlayerActivity, code: Int) {
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)); idle()
    }

    /** (Po 7.40) Kafelek „Wygaszacz” w rzędzie funkcji odtwarzacza (oba motywy) i ikona w trybie muzycznym – otwierają wygaszacz od razu. */
    private fun saverTile(v2: Boolean) {
        if (v2) { Ui.applyPreset(ModernV2.ID); Ui.changed() }
        val c = player(); val a = c.get()
        assertEquals(StubeSaver.SAVER_TILE, if (v2) a.saverBtn.contentDescription.toString() else a.saverBtn.text.toString())
        assertEquals(View.VISIBLE, a.saverBtn.visibility); assertNotNull(a.saverBtn.parent)
        assertFalse(a.ambientShown)
        a.saverBtn.performClick(); idle()
        assertTrue(a.ambientShown)
        press(a, KeyEvent.KEYCODE_DPAD_CENTER)                 // dowolny klawisz wybudza
        assertFalse(a.ambientShown)
        // ikona w trybie muzycznym: ten sam wygaszacz
        assertEquals(StubeSaver.SAVER_TILE, a.stageForTest.saverBtn.contentDescription.toString())
        assertNotNull(a.stageForTest.saverBtn.parent)
        a.stageForTest.saverBtn.performClick(); idle()
        assertTrue(a.ambientShown)
        c.pause().stop().destroy()
    }

    @Test fun screensaverTileInPlayerAndMusicModeModern() = saverTile(false)
    @Test fun screensaverTileInPlayerAndMusicModeV2() = saverTile(true)

    /** ◄ ► przy ukrytym panelu: 10 s na naciśnięcie, widać tylko dolny pasek postępu – panel (kafelki, przyciemnienie) się nie otwiera. */
    private fun hiddenArrows(v2: Boolean) {
        if (v2) { Ui.applyPreset(ModernV2.ID); Ui.changed() }
        val c = player(); val a = c.get()
        assertEquals(v2, a.v2c != null)
        val view = pv(a.window.decorView)!!
        view.controllerAutoShow = false; view.hideController(); idle()
        val exo = YtEngine.player!!
        exo.seekTo(100_000); idle()
        press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(110_000, exo.currentPosition)
        assertTrue(a.seekBarShown); assertFalse(a.controllerShown)
        press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(120_000, exo.currentPosition)
        press(a, KeyEvent.KEYCODE_DPAD_LEFT); press(a, KeyEvent.KEYCODE_DPAD_LEFT); press(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(90_000, exo.currentPosition)
        assertTrue(a.seekBarShown); assertFalse(a.controllerShown)
        // OK – dopiero teraz cały panel
        press(a, KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(a.controllerShown)
        c.pause().stop().destroy()
    }

    @Test fun hiddenArrowsShowOnlySeekBarInModern() = hiddenArrows(false)

    @Test fun hiddenArrowsShowOnlySeekBarInModernV2() = hiddenArrows(true)

    @Test fun playButtonIsReachableFromFunctionRowInV2() {
        Ui.applyPreset(ModernV2.ID); Ui.changed()
        val c = player(); val a = c.get()
        val v = a.v2c!!
        assertTrue(v.playFirst)                                   // ⏯ pierwszy, za nim ⏮ ⏭ i kafelki
        val view = pv(a.window.decorView)!!
        view.controllerAutoShow = false; view.hideController(); idle()
        press(a, KeyEvent.KEYCODE_DPAD_CENTER); idle(300)
        assertTrue(a.controllerShown)
        v.play.requestFocus(); idle()
        assertSame(v.play, a.window.decorView.findFocus())
        val exo = YtEngine.player!!
        exo.seekTo(100_000); idle()
        // na ⏯ strzałki w bok przewijają o 10 s (kursor zostaje)
        press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(110_000, exo.currentPosition); assertSame(v.play, a.window.decorView.findFocus())
        // ▲ – pierwsza pozycja rzędu funkcji (⏮), ► dalej, ◄ z pierwszej wraca na ⏯ (nie przeskakuje go)
        press(a, KeyEvent.KEYCODE_DPAD_UP)
        assertSame(v.prev, a.window.decorView.findFocus())
        press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertSame(v.next, a.window.decorView.findFocus())
        press(a, KeyEvent.KEYCODE_DPAD_LEFT); press(a, KeyEvent.KEYCODE_DPAD_LEFT)
        assertSame(v.play, a.window.decorView.findFocus())
        // ▼ – pasek postępu, tam ◄ ► co minutę; ▲ wraca na ⏯
        press(a, KeyEvent.KEYCODE_DPAD_DOWN)
        assertSame(v.timeBar, a.window.decorView.findFocus())
        press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(170_000, exo.currentPosition)
        press(a, KeyEvent.KEYCODE_DPAD_UP)
        assertSame(v.play, a.window.decorView.findFocus())
        c.pause().stop().destroy()
    }

    /** (7.40) Nowoczesny (v1): okna odtwarzacza jak „Opcje odtwarzania” trybu muzycznego – panel z ikonami zamiast okna systemowego. */
    @Test fun modernThemeMenusUseTheMusicStyleSheet() {
        val c = player(); val a = c.get()
        assertNull(a.v2c)
        fun rowLabels(): List<String> { val out = ArrayList<String>()
            fun w(v: View) { if (v is android.widget.TextView) out += v.text.toString(); if (v is android.view.ViewGroup) (0 until v.childCount).forEach { w(v.getChildAt(it)) } }
            a.stage.optionRows.forEach { w(it) }; return out }
        // MENU: pełne opcje w panelu (bez emoji, z ikonami), kursor w oknie
        press(a, KeyEvent.KEYCODE_MENU)
        assertTrue(a.stage.optionsOpen)
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
        val labels = rowLabels()
        assertTrue(labels.toString(), labels.containsAll(listOf("Prędkość", "Jakość", "Autoodtwarzanie", StubeSaver.STYLE_TITLE, "Zatrzymaj odtwarzanie")))
        assertTrue(labels.none { it.startsWith("⏩") || it.startsWith("🎞") })
        assertTrue(a.stage.optionRows.all { r -> (r as android.view.ViewGroup).getChildAt(0) is android.widget.ImageView })
        // ▼ ▲ zostają w oknie
        press(a, KeyEvent.KEYCODE_DPAD_DOWN); assertEquals(1, a.stage.focusedOption)
        press(a, KeyEvent.KEYCODE_DPAD_UP); press(a, KeyEvent.KEYCODE_DPAD_UP); assertEquals(0, a.stage.focusedOption)
        // „Styl wygaszacza”: style, a pod nimi przełącznik tekstu – przełączenie zostawia okno z nową wartością
        Prefs.ytSaverText = true
        a.stage.optionRows[labels.indexOfFirst { it == StubeSaver.STYLE_TITLE }.let { i -> rowIndexOf(a, StubeSaver.STYLE_TITLE) }].performClick(); idle()
        val saver = rowLabels()
        assertTrue(saver.toString(), saver.containsAll(StubeSaver.Style.values().map { it.label } + StubeSaver.TEXT_TOGGLE + "wł."))
        assertEquals(StubeSaver.TEXT_TOGGLE, saver.dropLast(1).last())
        a.stage.optionRows.last().performClick(); idle()
        assertFalse(Prefs.ytSaverText); assertTrue(a.stage.optionsOpen)
        assertTrue(rowLabels().contains("wył.")); assertEquals(StubeSaver.Style.values().size, a.stage.focusedOption)
        Prefs.ytSaverText = true
        // WSTECZ zamyka okno
        press(a, KeyEvent.KEYCODE_BACK); assertFalse(a.stage.optionsOpen)
        c.pause().stop().destroy()
    }

    private fun rowIndexOf(a: YtPlayerActivity, label: String): Int = a.stage.optionRows.indexOfFirst { r ->
        var hit = false
        fun w(v: View) { if (v is android.widget.TextView && v.text.toString() == label) hit = true; if (v is android.view.ViewGroup) (0 until v.childCount).forEach { w(v.getChildAt(it)) } }
        w(r); hit }

    /** (7.40) LibVLC w Stremio: zapas pobierania z wyprzedzeniem wg pamięci urządzenia, progi strażników startu i zastoju. */
    @Test fun vlcPrefetchAndWatchdogSettings() {
        val V = StremioVlcPlayerActivity
        assertEquals(32_768, V.prefetchKb(2_000_000_000L)); assertEquals(65_536, V.prefetchKb(3_000_000_000L))
        assertEquals(131_072, V.prefetchKb(8_000_000_000L)); assertEquals(131_072, V.prefetchKb(0))       // nieznana pamięć – pełny zapas
        assertTrue(V.START_KICK_MS in 2_000..6_000); assertEquals(2, V.START_KICKS)
        assertTrue(V.STALL_MS > V.START_KICK_MS); assertTrue(V.STALL_COOLDOWN_MS > V.STALL_MS)
        assertTrue(V.SHARED_IDLE_MS >= 60_000)
        // zamrożony obraz: zwykły → bezpieczny → programowy (dalej już bez zmian)
        assertEquals(V.VIDEO_SAFE, V.nextVideoMode(V.VIDEO_NORMAL)); assertEquals(V.VIDEO_SOFTWARE, V.nextVideoMode(V.VIDEO_SAFE)); assertEquals(V.VIDEO_SOFTWARE, V.nextVideoMode(V.VIDEO_SOFTWARE))
        assertTrue(V.FREEZE_MS in 2_000..6_000); assertTrue(V.SAFE_CACHING_MS > V.CACHING_MS)
    }

    // ---------------- Lektor AI ----------------

    @Test fun elevenVoiceIdFromUserEntry() {
        assertEquals("pNInz6obpgDQGcFmaJgB", NarratorTts.elevenIdFrom("pNInz6obpgDQGcFmaJgB"))
        assertEquals("pNInz6obpgDQGcFmaJgB", NarratorTts.elevenIdFrom("  \"pNInz6obpgDQGcFmaJgB\"\n"))
        assertEquals("pNInz6obpgDQGcFmaJgB", NarratorTts.elevenIdFrom("voice_id: pNInz6obpgDQGcFmaJgB"))
        assertEquals("pNInz6obpgDQGcFmaJgB", NarratorTts.elevenIdFrom("https://elevenlabs.io/app/voice-library?voiceId=pNInz6obpgDQGcFmaJgB"))
        assertNull(NarratorTts.elevenIdFrom("Lektor Filmowy"))                  // nazwa głosu – szukana na koncie
        assertNull(NarratorTts.elevenIdFrom("Supercalifragilisticexpialidocious"))   // dłuższe słowo to nie identyfikator
        assertNull(NarratorTts.elevenIdFrom(""))
    }

    @Test fun elevenVoiceByNameAndServiceErrorAreReported() {
        val calls = ArrayList<String>()
        val el = MockWebServer().apply { dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val p = request.path!!; calls += p
                return when {
                    p.startsWith("/v1/voices") -> MockResponse().setBody("""{"voices":[{"voice_id":"AAAAAAAAAAAAAAAAAAAA","name":"Adam"},{"voice_id":"BBBBBBBBBBBBBBBBBBBB","name":"Lektor Filmowy"}]}""")
                    p.contains("BBBBBBBBBBBBBBBBBBBB") -> MockResponse().setBody(okio.Buffer().write(ByteArray(600) { 1 }))
                    else -> MockResponse().setResponseCode(402).setBody("""{"detail":{"status":"payment_required","message":"Free users cannot use library voices via the API."}}""")
                }
            }
        } }
        el.start()
        val oldBase = NarratorTts.elevenBase
        try {
            NarratorTts.elevenBase = el.url("").toString().trimEnd('/')
            Prefs.narratorElevenKey = "klucz"
            val dir = java.io.File(ctx.cacheDir, "narrator-test").apply { mkdirs() }
            // nazwa głosu z konta → jego identyfikator w zapytaniu
            Prefs.narratorElevenVoice = "lektor filmowy"
            val ok = java.io.File(dir, "a.mp3")
            kotlinx.coroutines.runBlocking { NarratorTts.synth(ctx, "Dzień dobry", NarratorTts.ELEVEN, ok) }
            assertEquals(600, ok.length())
            assertTrue(calls.any { it.startsWith("/v1/text-to-speech/BBBBBBBBBBBBBBBBBBBB") })
            // identyfikator odrzucony przez usługę: błąd z kodem i jej opisem (zamiast cichego przejścia na inny głos)
            Prefs.narratorElevenVoice = "CCCCCCCCCCCCCCCCCCCC"
            val e = runCatching { kotlinx.coroutines.runBlocking { NarratorTts.synth(ctx, "Dzień dobry", NarratorTts.ELEVEN, java.io.File(dir, "b.mp3")) } }.exceptionOrNull()
            assertTrue(e is NarratorTts.ServiceError)
            assertEquals(402, (e as NarratorTts.ServiceError).code)
            val text = NarratorTts.describe(NarratorTts.ELEVEN, e)
            assertTrue(text, text.startsWith("ElevenLabs: ") && "płatnego" in text && "Free users cannot use library voices" in text)
            assertFalse(java.io.File(dir, "b.mp3").exists())
            // nieznana nazwa – podpowiedź, bez zapytania o dźwięk
            Prefs.narratorElevenVoice = "Nie Ma Takiego"
            val n = calls.size
            val e2 = runCatching { kotlinx.coroutines.runBlocking { NarratorTts.synth(ctx, "x", NarratorTts.ELEVEN, java.io.File(dir, "c.mp3")) } }.exceptionOrNull()
            assertTrue(e2!!.message!!.contains("Voice ID"))
            assertTrue(calls.drop(n).none { it.startsWith("/v1/text-to-speech") })
            dir.deleteRecursively()
        } finally { NarratorTts.elevenBase = oldBase; el.shutdown() }
    }

    @Test fun errorTextFromServiceReplies() {
        assertEquals("Invalid API key", NarratorTts.errorText("""{"detail":{"status":"invalid_api_key","message":"Invalid API key"}}"""))
        assertEquals("Incorrect API key provided", NarratorTts.errorText("""{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}"""))
        assertEquals("Not found", NarratorTts.errorText("""{"detail":"Not found"}"""))
        assertEquals("", NarratorTts.errorText("<html><body>502</body></html>"))
        assertEquals("zwykły tekst", NarratorTts.errorText("  zwykły   tekst "))
    }

    @Test fun engineChainAlwaysEndsWithSystemVoice() {
        Prefs.narratorAzureKey = ""; Prefs.narratorElevenKey = ""; Prefs.narratorOpenAiKey = ""
        Prefs.narratorVoice = NarratorTts.ELEVEN; Prefs.narratorEngine = NarratorTts.ENGINE_AUTO
        assertEquals(listOf(NarratorTts.SYSTEM), NarratorTts.chain())                 // bez kluczy – od razu systemowy
        Prefs.narratorElevenKey = "e"; Prefs.narratorOpenAiKey = "o"
        assertEquals(listOf(NarratorTts.ELEVEN, NarratorTts.OPENAI, NarratorTts.SYSTEM), NarratorTts.chain())
        Prefs.narratorEngine = NarratorTts.ENGINE_KEY
        assertEquals(listOf(NarratorTts.ELEVEN, NarratorTts.SYSTEM), NarratorTts.chain())
        Prefs.narratorEngine = NarratorTts.ENGINE_SYSTEM
        assertEquals(listOf(NarratorTts.SYSTEM), NarratorTts.chain())
        // Marek i Zofia – jedna usługa, w łańcuchu raz
        Prefs.narratorEngine = NarratorTts.ENGINE_AUTO; Prefs.narratorAzureKey = "a"; Prefs.narratorVoice = NarratorTts.AZURE_ZOFIA
        assertEquals(listOf(NarratorTts.AZURE_ZOFIA, NarratorTts.ELEVEN, NarratorTts.OPENAI, NarratorTts.SYSTEM), NarratorTts.chain())
    }

    @Test fun duckLevelsEveryTenPercentDefaultForty() {
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 100), AiNarrator.DUCK_LEVELS)
        assertEquals(40, AiNarrator.DUCK_DEFAULT)
        assertEquals(3, AiNarrator.duckIndex(40))
        assertEquals(1, AiNarrator.duckIndex(22))            // dawna wartość – najbliższy poziom
        assertEquals(9, AiNarrator.duckIndex(100))
        ctx.getSharedPreferences("iptv", 0).edit().remove("narrator_duck").commit()
        assertEquals(40, Prefs.narratorDuck)
    }

    @Test fun narratorCuesAreCleanedAndMerged() {
        assertEquals("Idziesz? Tak.", AiNarrator.clean("<i>- Idziesz?</i>\n- Tak."))
        assertEquals("To koniec", AiNarrator.clean("{\\an8}To koniec [muzyka] ♪"))
        assertEquals("", AiNarrator.clean("♪ ♪"))
        val cues = AiNarrator.cues(listOf(
            StremioSubs.Line(1000, 2000, "Kiedy wróciłem do domu"), StremioSubs.Line(2100, 3000, "nikogo już nie było."),
            StremioSubs.Line(5000, 6000, "[śmiech]"), StremioSubs.Line(7000, 8000, "Halo?")))
        assertEquals(2, cues.size)
        assertEquals(AiNarratorEngine.Cue(1000, 3000, "Kiedy wróciłem do domu nikogo już nie było."), cues[0])
        assertEquals("Halo?", cues[1].text)
    }
}
