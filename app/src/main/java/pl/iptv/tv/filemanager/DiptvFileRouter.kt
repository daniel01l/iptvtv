package pl.iptv.tv.filemanager

import java.util.Locale

/**
 * (po 7.46) Eksplorator plików – etap 3: inteligentny router typów plików.
 * Kliknięcie pliku → [routeOf] (rozszerzenie, zapas – typ MIME) → akcja ekranu eksploratora ([Host]):
 * - [Route.PLAYLIST] `.m3u` / `.m3u8` – okno: nowa lista w Live TV (menedżer list M3U) albo edytor tekstowy,
 * - [Route.VIDEO] / [Route.AUDIO] – wbudowany odtwarzacz z listą sąsiednich plików tego samego rodzaju (następny / poprzedni),
 * - [Route.APK] – instalator systemowy ([ApkInstallerHelper]),
 * - [Route.ZIP] – podgląd zawartości / wypakowanie tutaj / do wybranego folderu,
 * - [Route.IMAGE] – pełnoekranowy podgląd z ◄ ►, [Route.TEXT] – podgląd i prosta edycja,
 * - [Route.EXTERNAL] – inna aplikacja (FileProvider).
 */
object DiptvFileRouter {
    enum class Route { PLAYLIST, VIDEO, AUDIO, APK, ZIP, IMAGE, TEXT, EXTERNAL }

    val VIDEO = setOf("mp4", "mkv", "avi", "ts", "webm", "mov", "m4v", "m2ts", "mts", "mpg", "mpeg", "wmv", "flv", "3gp", "vob", "ogv")
    val AUDIO = setOf("mp3", "flac", "aac", "ogg", "wav", "m4a", "opus", "oga", "wma", "ac3", "mka", "aiff", "alac")
    val IMAGE = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    val TEXT = setOf("txt", "json", "xml", "log", "srt", "ass", "ssa", "vtt", "sub", "m3u", "m3u8", "xspf", "pls", "ini", "conf", "cfg",
        "csv", "md", "nfo", "properties", "yml", "yaml", "html", "htm", "sh")
    val PLAYLIST = setOf("m3u", "m3u8")

    /** Akcje, które router zleca ekranowi. */
    interface Host {
        fun choosePlaylistAction(n: FileNode)
        fun playMedia(items: List<FileNode>, index: Int, audio: Boolean)
        fun installApk(n: FileNode)
        fun chooseZipAction(n: FileNode)
        fun previewImages(items: List<FileNode>, index: Int)
        fun previewText(n: FileNode)
        fun openExternal(n: FileNode)
    }

    fun routeOf(n: FileNode): Route {
        if (n.isDir) return Route.EXTERNAL
        val e = n.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = n.mime.orEmpty()
        return when {
            e in PLAYLIST -> Route.PLAYLIST
            e in VIDEO -> Route.VIDEO
            e in AUDIO -> Route.AUDIO
            e == "apk" -> Route.APK
            e == "zip" -> Route.ZIP
            e in IMAGE -> Route.IMAGE
            e in TEXT -> Route.TEXT
            mime.startsWith("video/") -> Route.VIDEO
            mime.startsWith("audio/") -> Route.AUDIO
            mime.startsWith("image/") -> Route.IMAGE
            mime.startsWith("text/") -> Route.TEXT
            else -> Route.EXTERNAL
        }
    }

    /** Sąsiednie pliki tego samego rodzaju (kolejność listy na ekranie) i pozycja [n] wśród nich. */
    fun siblings(n: FileNode, all: List<FileNode>, route: Route = routeOf(n)): Pair<List<FileNode>, Int> {
        val same = all.filter { !it.isDir && routeOf(it) == route }
        val i = same.indexOfFirst { it.path == n.path }
        return if (i >= 0) same to i else listOf(n) to 0
    }

    /** Otwiera plik [n]; [all] – elementy widoczne w katalogu (dla listy następny / poprzedni). */
    fun open(h: Host, n: FileNode, all: List<FileNode>): Route {
        val r = routeOf(n)
        when (r) {
            Route.PLAYLIST -> h.choosePlaylistAction(n)
            Route.VIDEO -> siblings(n, all, r).let { (l, i) -> h.playMedia(l, i, audio = false) }
            Route.AUDIO -> siblings(n, all, r).let { (l, i) -> h.playMedia(l, i, audio = true) }
            Route.APK -> h.installApk(n)
            Route.ZIP -> h.chooseZipAction(n)
            Route.IMAGE -> siblings(n, all, r).let { (l, i) -> h.previewImages(l, i) }
            Route.TEXT -> h.previewText(n)
            Route.EXTERNAL -> h.openExternal(n)
        }
        return r
    }
}
