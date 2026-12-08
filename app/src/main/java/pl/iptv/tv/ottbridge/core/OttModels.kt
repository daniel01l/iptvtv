package pl.iptv.tv.ottbridge.core

import java.util.UUID

/** Kanał operatora OTT – ten sam zestaw pól co pozycja listy M3U (tvg-id, logo, grupa), bez adresu strumienia. */
data class OttChannel(
    val id: String,
    val name: String,
    val tvgId: String = "",
    val logoUrl: String = "",
    val groupTitle: String = "",
    val epgId: String = "",
)

/**
 * Gotowe źródło do odtwarzacza: manifest (DASH / HLS), opcjonalny DRM ([drmScheme] – np. Media3 `C.WIDEVINE_UUID`)
 * z adresem licencji i nagłówkami żądania licencji oraz nagłówki samego strumienia.
 */
data class OttStreamPayload(
    val manifestUrl: String,
    val drmScheme: UUID? = null,
    val licenseUrl: String? = null,
    val drmHeaders: Map<String, String> = emptyMap(),
    val streamHeaders: Map<String, String> = emptyMap(),
) {
    val hasDrm: Boolean get() = drmScheme != null && !licenseUrl.isNullOrBlank()
}

/**
 * Błąd operatora OTT. [httpStatus] – kod odpowiedzi (np. 401 / 403), gdy znany (`0` – nieznany); [needsLogin] – sesja wygasła
 * albo jej brak (ekran proponuje ponowne logowanie); [concurrencyLimit] – przekroczono limit jednoczesnych ekranów konta.
 */
class OttException(
    message: String,
    val needsLogin: Boolean = false,
    val httpStatus: Int = 0,
    val concurrencyLimit: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /** Kod oznacza wygaśnięcie / brak autoryzacji (do odświeżenia sesji). */
    val isAuth: Boolean get() = needsLogin || httpStatus == 401 || httpStatus == 403
}
