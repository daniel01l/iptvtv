package pl.iptv.tv.data

object StartActions {
    const val LIST = 0
    const val LAST_CHANNEL = 1
    const val CHANNEL = 2
    const val GUIDE = 3
    const val FAVORITES = 4
    const val RECENT = 5
    const val SEARCH = 6
    const val SETTINGS = 7
    const val EDITOR = 8
    /** (7.35) Pulpit (START), menu STube, menu Stremio, biblioteka „Wszystkie aplikacje”. */
    const val DASHBOARD = 9
    const val STUBE = 10
    const val STREMIO = 11
    const val APPS = 12

    val LABELS = listOf(
        "Lista kanałów",
        "Ostatnio oglądany kanał",
        "Wybrany kanał",
        "Program TV (przewodnik)",
        "Grupa „Ulubione”",
        "Grupa „Ostatnio oglądane”",
        "Wyszukiwarka",
        "Ustawienia",
        "Edytor listy kanałów",
        "Pulpit",
        "Menu STube",
        "Menu Stremio",
        "Wszystkie aplikacje",
    )
}
