package pl.iptv.tv.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * (7.42) Pulpit Start: sekcja mieszana (kafelki z różnych kategorii, playlisty / kanały STube jako kafelki, własne nazwy),
 * nowe pola wyglądu (nagłówek, znacznik, limit, karuzela „Wszystkie aplikacje”), duplikowanie sekcji i kopiowanie wyglądu.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class V746StartMixTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val SL = StartLayout

    @Before fun setup() { Prefs.init(ctx); Prefs.startLayout = ""; SL.resetForTest() }
    @After fun tearDown() { Prefs.startLayout = ""; SL.resetForTest() }

    @Test fun stubeTileItemKeepsIdTitleAndThumb() {
        val item = SL.ytItem("link:abc", "Moja\tlista\nrocka", "https://i.ytimg.com/x.jpg")
        assertTrue(item.startsWith(SL.MIX_YT))
        val y = SL.ytOf(item)!!
        assertEquals("link:abc", y.id); assertEquals("Moja lista rocka", y.title); assertEquals("https://i.ytimg.com/x.jpg", y.thumb)
        assertEquals("STube", SL.ytOf(SL.ytItem("PLx", ""))!!.title)
        assertNull(SL.ytOf("a:pkg/.Main")); assertNull(SL.ytOf(SL.MIX_YT))
        assertEquals("STube: Moja lista rocka", SL.mixLabel(item))
        assertEquals("Aplikacja: Netflix", SL.mixLabel(SL.MIX_APP + "com.netflix/.Main") { "Netflix" })
        assertEquals("Aplikacja: com.netflix", SL.mixLabel(SL.MIX_APP + "com.netflix/.Main"))
        assertEquals("Bluetooth", SL.mixLabel(SL.MIX_SYS + SL.SYS_BT))
    }

    @Test fun addToStartCreatesMixedSectionAndNeverDuplicatesAPlaylist() {
        assertTrue(SL.mixSections().isEmpty())
        val s = SL.addToMix(SL.ytItem("link:1", "Rock"))!!
        assertEquals(SL.MIX, s.type); assertEquals(SL.MIX_TITLE, s.title); assertEquals(1, s.items.size)
        assertEquals(listOf(SL.FAV, SL.APPS, SL.SYSTEM, SL.MIX), SL.sections().map { it.type })          // nowa sekcja na końcu, reszta bez zmian
        // ta sama playlista z nową nazwą – jeden kafelek (nowsza nazwa); inna – drugi kafelek tej samej sekcji
        SL.addToMix(SL.ytItem("link:1", "Rock 2"))
        SL.addToMix(SL.ytItem("channel:UC1", "Kanał"))
        val items = SL.section(s.id)!!.items
        assertEquals(listOf("Rock 2", "Kanał"), items.map { SL.ytOf(it)!!.title })
        // ukryta sekcja wraca na pulpit; pusty identyfikator – zawsze nowa sekcja; wskazana – do niej
        SL.setHidden(s.id, true)
        assertFalse(SL.addToMix(SL.ytItem("PLz", "Z"))!!.hidden)
        val second = SL.addToMix(SL.ytItem("PLq", "Q"), "")!!
        assertNotEquals(s.id, second.id); assertEquals(2, SL.mixSections().size)
        SL.addToMix(SL.MIX_CH + "tvp1", second.id)
        assertEquals(2, SL.section(second.id)!!.items.size); assertEquals(3, SL.section(s.id)!!.items.size)
        // limit kafelków sekcji
        repeat(SL.MIX_MAX) { SL.addToMix(SL.MIX_CH + "k$it", second.id) }
        assertEquals(SL.MIX_MAX, SL.section(second.id)!!.items.size)
        assertNull(SL.addToMix(SL.MIX_CH + "ponad", second.id))
    }

    @Test fun mixedItemsCanBeReorderedRenamedAndRemoved() {
        val s = SL.add(SL.MIX, title = "Mieszana")!!
        val a = SL.MIX_APP + "pkg/.A"; val c = SL.MIX_CH + "tvp1"; val y = SL.ytItem("PL1", "Lista"); val k = SL.MIX_SYS + SL.SYS_RAM
        SL.setItems(s.id, listOf(a, c, y, k))
        assertTrue(SL.hasOwnItems(SL.section(s.id)!!)); assertEquals(listOf(a, c, y, k), SL.itemsOf(SL.section(s.id)!!))
        assertTrue(SL.moveItem(s.id, k, -1000)); assertTrue(SL.moveItem(s.id, a, 1))
        assertEquals(listOf(k, c, a, y), SL.section(s.id)!!.items)
        SL.setName(s.id, y, "  Do auta  "); SL.setName(s.id, c, "Jedynka")
        assertEquals(mapOf(y to "Do auta", c to "Jedynka"), SL.section(s.id)!!.names)
        // zapis i odczyt zachowują kolejność i nazwy
        SL.resetForTest()
        val back = SL.section(s.id)!!
        assertEquals(listOf(k, c, a, y), back.items); assertEquals("Do auta", back.names[y]); assertEquals("Mieszana", back.title)
        // usunięty kafelek traci nazwę; pusta nazwa = domyślna
        SL.removeItem(s.id, c); SL.setName(s.id, y, "")
        assertEquals(listOf(k, a, y), SL.section(s.id)!!.items); assertTrue(SL.section(s.id)!!.names.isEmpty())
        // sekcja mieszana może zostać pusta (zostaje kafelek „Dodaj kafelek”) i może ich być kilka
        SL.setItems(s.id, emptyList()); assertTrue(SL.section(s.id)!!.items.isEmpty())
        assertTrue(SL.canAdd(SL.MIX)); assertNotNull(SL.kind(SL.MIX)); assertTrue(SL.coverFor(SL.MIX))
    }

    @Test fun newLookFieldsSurviveSaveAndOldLayoutsKeepDefaults() {
        Prefs.startLayout = """[{"id":"apps","t":"apps","a":"","s":{"sc":2,"l":1,"c":6}},{"id":"fav","t":"fav","a":""}]"""
        SL.resetForTest()
        val old = SL.section("apps")!!.style
        assertEquals(SL.HEAD_NORMAL, old.head); assertEquals(0, old.dot); assertEquals(0, old.max); assertEquals(SL.LAYOUT_GRID, old.layout); assertEquals(6, old.columns)
        SL.setStyle("apps") { it.copy(layout = SL.LAYOUT_CAROUSEL, head = SL.HEAD_BIG, dot = 3, max = 10) }
        SL.resetForTest()
        val st = SL.section("apps")!!.style
        assertEquals(SL.LAYOUT_CAROUSEL, st.layout); assertEquals(SL.HEAD_BIG, st.head); assertEquals(3, st.dot); assertEquals(10, st.max); assertEquals(2, st.scale)
        assertTrue(SL.section("fav")!!.style.isDefault)
        // wartości spoza zakresu z uszkodzonego zapisu → bezpieczne
        Prefs.startLayout = """[{"id":"fav","t":"fav","a":"","s":{"l":9,"hd":99,"dt":-4,"mx":7}}]"""
        SL.resetForTest()
        val bad = SL.section("fav")!!.style
        assertEquals(2, bad.layout); assertEquals(SL.HEAD_LABELS.size - 1, bad.head); assertEquals(0, bad.dot); assertEquals(0, bad.max)
        assertEquals(SL.DOT_LABELS.size - 1, SL.DOT_NONE); assertEquals(SL.DOT_LABELS.size - 1, SL.DOT_COLORS.size)
    }

    @Test fun sectionCanBeDuplicatedAndItsLookCopiedToAll() {
        val ch = SL.add(SL.CHANNELS, SL.SRC_FAV, title = "Ulubione")!!
        SL.setStyle(ch.id) { it.copy(scale = 3, shape = SL.SHAPE_SOFT, head = SL.HEAD_SMALL) }
        val copy = SL.duplicate(ch.id)!!
        val l = SL.sections()
        assertEquals(l.indexOfFirst { it.id == ch.id } + 1, l.indexOfFirst { it.id == copy.id })          // tuż pod oryginałem
        assertEquals(SL.CHANNELS, copy.type); assertEquals(SL.SRC_FAV, copy.arg); assertEquals("Ulubione", copy.title); assertEquals(3, copy.style.scale)
        assertNotEquals(ch.id, copy.id)
        assertNull(SL.duplicate(SL.FAV))                                                                  // rodzaj pojedynczy
        SL.styleToAll(ch.id)
        assertTrue(SL.sections().all { it.style.scale == 3 && it.style.shape == SL.SHAPE_SOFT && it.style.head == SL.HEAD_SMALL })
        // przesunięcie o dużą wartość = na początek / koniec
        assertTrue(SL.move(copy.id, -1000)); assertEquals(copy.id, SL.sections().first().id)
        assertTrue(SL.move(copy.id, 1000)); assertEquals(copy.id, SL.sections().last().id)
        // kopia konfiguracji (eksport / import) przenosi sekcję mieszaną z nazwami
        val m = SL.addToMix(SL.ytItem("PL1", "Lista"))!!
        SL.setName(m.id, SL.ytItem("PL1", "Lista"), "Moja")
        val json = SL.exportJson()
        SL.reset(); assertTrue(SL.mixSections().isEmpty())
        assertTrue(SL.importJson(json))
        assertEquals("Moja", SL.mixSections().single().names.values.single())
    }
}
