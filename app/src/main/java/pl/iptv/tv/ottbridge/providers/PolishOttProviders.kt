package pl.iptv.tv.ottbridge.providers

import pl.iptv.tv.ottbridge.core.OttCategory

/**
 * Wtyczki polskich platform OTT – szkielety logowania przez WebView ([BaseWebLoginProvider]): tożsamość portalu (nazwa,
 * kolor, logo słowne), adresy logowania (w tym druga ścieżka SSO: konto bezpośrednie vs konto abonenckie operatora),
 * dozwolone domeny przepływu SSO oraz kategoria (platforma VOD/online albo operator kablowy/GSM). Pobieranie listy
 * kanałów i rozwiązywanie strumienia dziedziczą generyczną heurystykę z [BaseWebLoginProvider] (działa dla portali o
 * typowym API JSON; nietypowe wymagają nadpisania). Rejestracja w [pl.iptv.tv.ottbridge.core.OttPluginRegistry.builtIn].
 */

class CplusProvider : BaseWebLoginProvider() {
    override val providerId = "cplus"
    override val displayName = "CANAL+ Online"
    override val brandColorHex = "#000000"; override val logoText = "CANAL+"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://pl.canalplus.com/"
    override val allowedAuthDomains = listOf("canalplus.com", "mycanal.fr")
}

class PolsatBoxGoProvider : BaseWebLoginProvider() {
    override val providerId = "polsatboxgo"
    override val displayName = "Polsat Box Go"
    override val brandColorHex = "#E2231A"; override val logoText = "Polsat Box Go"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://polsatboxgo.pl/"
    override val allowedAuthDomains = listOf("polsatboxgo.pl", "cyfrowypolsat.pl", "polsatbox.pl")
    override val primaryLoginLabel = "Konto Polsat Box Go"
    override val secondaryLoginUrl = "https://polsatboxgo.pl/logowanie?ipolsatbox"
    override val secondaryLoginLabel = "Konto abonenckie (iPolsat Box)"
}

class PilotWpProvider : BaseWebLoginProvider() {
    override val providerId = "pilotwp"
    override val displayName = "Pilot WP"
    override val brandColorHex = "#5BA829"; override val logoText = "Pilot WP"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://pilot.wp.pl/"
    override val allowedAuthDomains = listOf("pilot.wp.pl", "wp.pl")
}

class SweetTvProvider : BaseWebLoginProvider() {
    override val providerId = "sweettv"
    override val displayName = "SWEET.TV"
    override val brandColorHex = "#FF7A00"; override val logoText = "SWEET.TV"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://sweet.tv/"
    override val allowedAuthDomains = listOf("sweet.tv")
}

class MegogoProvider : BaseWebLoginProvider() {
    override val providerId = "megogo"
    override val displayName = "MEGOGO"
    override val brandColorHex = "#6C2BD9"; override val logoText = "MEGOGO"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://megogo.net/"
    override val allowedAuthDomains = listOf("megogo.net")
}

class PlayerProvider : BaseWebLoginProvider() {
    override val providerId = "player"
    override val displayName = "Player"
    override val brandColorHex = "#FF5A00"; override val logoText = "player."
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://player.pl/"
    override val allowedAuthDomains = listOf("player.pl", "tvn.pl", "canalplus.com")
    override val primaryLoginLabel = "Konto Player"
    override val secondaryLoginUrl = "https://player.pl/rejestracja-logowanie?canalplus"
    override val secondaryLoginLabel = "Konto CANAL+"
}

class TvpVodProvider : BaseWebLoginProvider() {
    override val providerId = "tvpvod"
    override val displayName = "TVP VOD"
    override val brandColorHex = "#1F4E9D"; override val logoText = "TVP VOD"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.VOD
    override val loginUrl = "https://vod.tvp.pl/"
    override val allowedAuthDomains = listOf("tvp.pl", "sso.tvp.pl")
    override val secondaryLoginUrl = "https://sso.tvp.pl/"
    override val secondaryLoginLabel = "Konto TVP (sso.tvp.pl)"
    /** TVP udostępnia darmowe kanały LIVE bez logowania – ekran gościa przechwytuje otwarte endpointy. */
    override val guestLabel = "Darmowe kanały LIVE TVP (bez logowania)"
}

class GonetTvProvider : BaseWebLoginProvider() {
    override val providerId = "gonettv"
    override val displayName = "Gonettv"
    override val brandColorHex = "#0098DB"; override val logoText = "GONET.TV"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://www.gonet.tv/"
    override val allowedAuthDomains = listOf("gonet.tv")
}

class VectraSmartGoProvider : BaseWebLoginProvider() {
    override val providerId = "vectra"
    override val displayName = "Vectra TV Smart Go"
    override val brandColorHex = "#E30613"; override val logoText = "TV Smart GO"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://tvsmart.pl/"
    override val allowedAuthDomains = listOf("tvsmart.pl", "vectra.pl")
    override val primaryLoginLabel = "Konto TV Smart GO"
    override val secondaryLoginUrl = "https://strefaklienta.vectra.pl/"
    override val secondaryLoginLabel = "Strefa Klienta Vectra / Multimedia"
}

class PlayNowProvider : BaseWebLoginProvider() {
    override val providerId = "playnow"
    override val displayName = "PLAY NOW"
    override val brandColorHex = "#9B1B8F"; override val logoText = "PLAY NOW"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://playnow.pl/"
    override val allowedAuthDomains = listOf("playnow.pl", "play.pl", "upctv.pl", "libertyglobal.com")
    override val primaryLoginLabel = "Konto PLAY NOW"
    override val secondaryLoginUrl = "https://24.play.pl/"
    override val secondaryLoginLabel = "Konto Play24 / UPC"
}

class OrangeTvProvider : BaseWebLoginProvider() {
    override val providerId = "orangetv"
    override val displayName = "Orange TV Go"
    override val brandColorHex = "#FF7900"; override val logoText = "Orange TV Go"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://tvgo.orange.pl/"
    override val allowedAuthDomains = listOf("orange.pl")
    override val primaryLoginLabel = "Usługa TV (Orange TV Go)"
    override val secondaryLoginUrl = "https://www.orange.pl/zaloguj"
    override val secondaryLoginLabel = "Mój Orange"
}

class ToyaGoProvider : BaseWebLoginProvider() {
    override val providerId = "toyago"
    override val displayName = "TOYA GO"
    override val brandColorHex = "#E2001A"; override val logoText = "TOYA GO"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://go.toya.net.pl/"
    override val allowedAuthDomains = listOf("toya.net.pl")
    override val primaryLoginLabel = "Konto TOYA GO"
    override val secondaryLoginUrl = "https://eboa.toya.net.pl/"
    override val secondaryLoginLabel = "eBOA TOYA"
}

class IneaOnlineTvProvider : BaseWebLoginProvider() {
    override val providerId = "inea"
    override val displayName = "INEA Online TV"
    override val brandColorHex = "#E2001A"; override val logoText = "INEA"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://onlinetv.inea.pl/"
    override val allowedAuthDomains = listOf("inea.pl")
    override val primaryLoginLabel = "Konto Online TV"
    override val secondaryLoginUrl = "https://mojeinea.inea.pl/"
    override val secondaryLoginLabel = "Moja INEA"
}

class NetiaGoProvider : BaseWebLoginProvider() {
    override val providerId = "netiago"
    override val displayName = "Netia GO"
    override val brandColorHex = "#E2001A"; override val logoText = "Netia GO"
    override val logoAssetOrUrl = ""
    override val category = OttCategory.OPERATOR
    override val loginUrl = "https://netiago.pl/"
    override val allowedAuthDomains = listOf("netiago.pl", "netia.pl")
    override val primaryLoginLabel = "Konto Netia GO"
    override val secondaryLoginUrl = "https://netiaonline.pl/"
    override val secondaryLoginLabel = "Netia Online"
}
