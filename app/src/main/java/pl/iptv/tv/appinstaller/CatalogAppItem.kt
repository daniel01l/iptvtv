package pl.iptv.tv.appinstaller

import org.json.JSONArray
import org.json.JSONObject

/**
 * (po 7.46) Szybki instalator aplikacji – etap 1: pozycja katalogu.
 * - [installType] – sposób instalacji: karta w Sklepie Play, pojedynczy APK albo paczka wieloplikowa (`.apks` / `.xapk`).
 * - [downloadUrl] – adres pliku albo „przepis” na adres najnowszej wersji (patrz [ApkSourceResolver]); przy [InstallType.PLAY_STORE]
 *   to zapas dla urządzeń bez Sklepu Play.
 * - [iconUrl] – logo z sieci (np. z katalogu zdalnego); bez niego – rysowane logo marki ([brandColor] + [logoText]),
 *   a dla zainstalowanej aplikacji – jej prawdziwa ikona / baner z systemu.
 * - [latestVersionCode] – (opcjonalnie, z katalogu zdalnego) wersja nowsza od zainstalowanej → przycisk „Aktualizuj”.
 */
enum class InstallType { PLAY_STORE, DIRECT_APK, SPLIT_APK }

data class CatalogAppItem(
    val id: String,
    val name: String,
    val packageName: String,
    val category: String,
    val description: String,
    val iconUrl: String? = null,
    val installType: InstallType = InstallType.PLAY_STORE,
    val downloadUrl: String? = null,
    val expectedSha256: String? = null,
    val isRecommended: Boolean = false,
    val brandColor: String = "#2F80ED",
    val logoText: String = "",
    val latestVersionCode: Long? = null,
) {
    /** Instalacja bez Sklepu Play możliwa (plik albo przepis na plik). */
    val hasDirect: Boolean get() = !downloadUrl.isNullOrBlank()

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("package", packageName).put("category", category)
        .put("description", description).put("type", installType.name).put("recommended", isRecommended).put("color", brandColor)
        .apply {
            iconUrl?.let { put("icon", it) }; downloadUrl?.let { put("url", it) }; expectedSha256?.let { put("sha256", it) }
            if (logoText.isNotEmpty()) put("logo", logoText); latestVersionCode?.let { put("versionCode", it) }
        }

    companion object {
        const val CAT_VOD = "VOD i Streaming"
        const val CAT_TV = "Telewizja i Sport"
        const val CAT_MUSIC = "Muzyka"
        const val CAT_TOOLS = "Narzędzia i Media"
        const val CAT_GAMES = "Gry i Emulatory"
        val CATEGORIES = listOf(CAT_VOD, CAT_TV, CAT_MUSIC, CAT_TOOLS, CAT_GAMES)

        /** Pozycja z JSON katalogu zdalnego; null – brak wymaganych pól. */
        fun fromJson(o: JSONObject): CatalogAppItem? {
            val id = o.optString("id").trim(); val pkg = o.optString("package").trim(); val name = o.optString("name").trim()
            if (id.isEmpty() || pkg.isEmpty() || name.isEmpty()) return null
            val type = runCatching { InstallType.valueOf(o.optString("type", "PLAY_STORE").uppercase()) }.getOrDefault(InstallType.PLAY_STORE)
            fun opt(k: String) = o.optString(k, "").trim().takeIf { it.isNotEmpty() && it != "null" }
            return CatalogAppItem(id, name, pkg, opt("category") ?: CAT_TOOLS, opt("description") ?: "", opt("icon"), type, opt("url"),
                opt("sha256")?.lowercase(), o.optBoolean("recommended", false), opt("color") ?: "#2F80ED", opt("logo") ?: "",
                if (o.has("versionCode")) o.optLong("versionCode").takeIf { it > 0 } else null)
        }

        fun listToJson(l: List<CatalogAppItem>): JSONArray = JSONArray().apply { l.forEach { put(it.toJson()) } }
    }
}
