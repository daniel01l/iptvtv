package pl.iptv.tv.ottbridge.core

/** Kategoria portalu (filtr w zakładce „Telewizja internetowa”). */
object OttCategory {
    const val VOD = 0        // platformy VOD / online (CANAL+ Online, Polsat Box Go, Player, TVP VOD…)
    const val OPERATOR = 1   // operatorzy kablowi / GSM (Vectra, PLAY NOW, Orange, TOYA, INEA, Netia…)
}

/**
 * Ścieżka logowania operatora. [label] – etykieta na przycisku wyboru; [url] – strona logowania (WebView);
 * [authDomains] – domeny, między którymi może skakać przepływ SSO (przechwytywacz śledzi je wszystkie).
 */
data class OttAuthPath(val label: String, val url: String, val authDomains: List<String> = emptyList())

/**
 * Wtyczka operatora OTT. Implementacja nie może niczego robić w konstruktorze (rejestr tworzy ją leniwie, przy pierwszym
 * użyciu) ani wołać sieci / magazynu sesji na wątku głównym – funkcje `suspend` przełączają się same (Dispatchers.IO).
 */
interface OttProviderPlugin {
    /** Stały identyfikator (klucz w [OttSessionVault] i w rejestrze), np. „canalplus”. */
    val providerId: String
    val displayName: String
    /** Kolor marki „#RRGGBB” – akcent kafelka / karty operatora. */
    val brandColorHex: String
    /** Logo: „asset:ścieżka” z katalogu assets albo adres http(s); puste – rysowany znak słowny ([logoText]). */
    val logoAssetOrUrl: String
    /** Strona logowania operatora (WebView). */
    val loginUrl: String

    /** Kategoria portalu ([OttCategory]). */
    val category: Int get() = OttCategory.VOD

    /** Krótki tekst na rysowanym logo, gdy brak [logoAssetOrUrl] (domyślnie [displayName]). */
    val logoText: String get() = displayName

    /**
     * Domeny (gospodarze), między którymi wolno śledzić przepływ logowania i przechwytywać token / ciasteczka –
     * subdomeny SSO oraz domena odtwarzacza. Pusta lista – bez ograniczeń (śledzi wszystko).
     */
    val allowedAuthDomains: List<String> get() = emptyList()

    /**
     * Druga ścieżka logowania (konto abonenckie / SSO operatora), gdy portal ma dwie metody, np. Polsat Box Go vs
     * iPolsat Box, PLAY NOW vs Play24, Orange vs Mój Orange. null – jedna metoda.
     */
    val secondaryLoginUrl: String? get() = null
    /** Etykieta podstawowej / drugiej ścieżki logowania (wybór przy przycisku „Zaloguj”). */
    val primaryLoginLabel: String get() = "Konto $displayName"
    val secondaryLoginLabel: String? get() = null

    /** Wszystkie ścieżki logowania (co najmniej jedna – podstawowa). */
    fun authPaths(): List<OttAuthPath> = buildList {
        add(OttAuthPath(primaryLoginLabel, loginUrl, allowedAuthDomains))
        secondaryLoginUrl?.let { add(OttAuthPath(secondaryLoginLabel ?: "Konto abonenckie", it, allowedAuthDomains)) }
    }

    /**
     * Etykieta trybu gościa (np. „Darmowe kanały LIVE (bez logowania)”) albo null, gdy portal wymaga konta. Ekran gościa
     * to ten sam [pl.iptv.tv.ottbridge.login.OttWebLoginScreen] – użytkownik po prostu nie loguje się, a przechwytywacz
     * zapisuje otwarte (darmowe) endpointy i ciasteczka; lista powstaje po ich wykryciu.
     */
    val guestLabel: String? get() = null

    /**
     * Darmowe kanały bez logowania wprost z wtyczki (gdy portal ma znany, otwarty adres listy). null – skorzystaj z ekranu
     * gościa ([guestLabel]) albo z logowania.
     */
    suspend fun guestChannels(): List<OttChannel>? = null

    /** Szybkie sprawdzenie z pamięci wtyczki – bez sieci i bez odczytu dysku. */
    fun isLoggedIn(): Boolean

    /** Odświeża sesję (token / ciasteczka); false – trzeba zalogować się ponownie. */
    suspend fun refreshSession(): Boolean

    /** Lista kanałów operatora; [OttException] przy błędzie. */
    suspend fun fetchChannelList(): List<OttChannel>

    /** Źródło kanału [channelId] do odtwarzacza; [OttException] przy błędzie. */
    suspend fun resolveStream(channelId: String): OttStreamPayload
}
