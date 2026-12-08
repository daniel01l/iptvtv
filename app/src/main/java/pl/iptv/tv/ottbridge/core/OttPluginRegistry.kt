package pl.iptv.tv.ottbridge.core

/**
 * Rejestr wtyczek OTT. Rejestracja zapamiętuje tylko fabrykę (bez tworzenia obiektu), wtyczka powstaje przy pierwszym [get].
 * Nic nie jest wywoływane przy starcie aplikacji – rejestr inicjalizuje się sam przy pierwszym odwołaniu (0 ms narzutu).
 */
object OttPluginRegistry {
    private class Entry(val displayName: String, val factory: () -> OttProviderPlugin) {
        @Volatile var instance: OttProviderPlugin? = null
    }

    private val entries = LinkedHashMap<String, Entry>()

    /** Wbudowane wtyczki (tylko fabryki, bez tworzenia obiektów – 0 ms narzutu przy starcie). */
    private val builtIn: List<Triple<String, String, () -> OttProviderPlugin>> = listOf(
        Triple(pl.iptv.tv.ottbridge.providers.DemoWidevineProvider.ID, "Demo (Widevine test)") { pl.iptv.tv.ottbridge.providers.DemoWidevineProvider() },
        Triple("cplus", "CANAL+ Online") { pl.iptv.tv.ottbridge.providers.CplusProvider() },
        Triple("polsatboxgo", "Polsat Box Go") { pl.iptv.tv.ottbridge.providers.PolsatBoxGoProvider() },
        Triple("pilotwp", "Pilot WP") { pl.iptv.tv.ottbridge.providers.PilotWpProvider() },
        Triple("sweettv", "SWEET.TV") { pl.iptv.tv.ottbridge.providers.SweetTvProvider() },
        Triple("megogo", "MEGOGO") { pl.iptv.tv.ottbridge.providers.MegogoProvider() },
        Triple("player", "Player") { pl.iptv.tv.ottbridge.providers.PlayerProvider() },
        Triple("tvpvod", "TVP VOD") { pl.iptv.tv.ottbridge.providers.TvpVodProvider() },
        Triple("gonettv", "Gonettv") { pl.iptv.tv.ottbridge.providers.GonetTvProvider() },
        Triple("vectra", "Vectra TV Smart Go") { pl.iptv.tv.ottbridge.providers.VectraSmartGoProvider() },
        Triple("playnow", "PLAY NOW") { pl.iptv.tv.ottbridge.providers.PlayNowProvider() },
        Triple("orangetv", "Orange TV Go") { pl.iptv.tv.ottbridge.providers.OrangeTvProvider() },
        Triple("toyago", "TOYA GO") { pl.iptv.tv.ottbridge.providers.ToyaGoProvider() },
        Triple("inea", "INEA Online TV") { pl.iptv.tv.ottbridge.providers.IneaOnlineTvProvider() },
        Triple("netiago", "Netia GO") { pl.iptv.tv.ottbridge.providers.NetiaGoProvider() },
    )

    @Volatile private var builtInLoaded = false

    /** Ile wtyczek faktycznie utworzono (testy – sprawdzenie leniwości). */
    @Volatile var created = 0; private set

    private fun ensureBuiltIn() {
        if (builtInLoaded) return
        synchronized(this) {
            if (builtInLoaded) return
            builtIn.forEach { (id, name, f) -> entries.getOrPut(id) { Entry(name, f) } }
            builtInLoaded = true
        }
    }

    /** Rejestruje fabrykę wtyczki [providerId] (ponowna rejestracja zastępuje dotychczasową, także już utworzoną). */
    fun register(providerId: String, displayName: String, factory: () -> OttProviderPlugin) {
        require(providerId.isNotBlank()) { "providerId" }
        ensureBuiltIn()
        synchronized(this) { entries[providerId] = Entry(displayName, factory) }
    }

    fun unregister(providerId: String) { synchronized(this) { entries.remove(providerId) } }

    /** Identyfikatory i nazwy zarejestrowanych operatorów – bez tworzenia wtyczek (lista w Ustawieniach). */
    fun available(): List<Pair<String, String>> {
        ensureBuiltIn()
        return synchronized(this) { entries.map { it.key to it.value.displayName } }
    }

    fun contains(providerId: String): Boolean { ensureBuiltIn(); return synchronized(this) { providerId in entries } }

    /** Wtyczka [providerId] (tworzona raz, przy pierwszym wywołaniu) albo null. */
    fun get(providerId: String): OttProviderPlugin? {
        ensureBuiltIn()
        val e = synchronized(this) { entries[providerId] } ?: return null
        e.instance?.let { return it }
        synchronized(e) {
            e.instance?.let { return it }
            val p = e.factory()
            check(p.providerId == providerId) { "Wtyczka ${p.providerId} zarejestrowana jako $providerId" }
            e.instance = p
            created++
            return p
        }
    }

    /** Utworzone dotąd wtyczki (bez tworzenia nowych). */
    fun loaded(): List<OttProviderPlugin> = synchronized(this) { entries.values.mapNotNull { it.instance } }

    fun resetForTest() { synchronized(this) { entries.clear(); builtInLoaded = false; created = 0 } }
}
