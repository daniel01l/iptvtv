package pl.iptv.tv.filemanager

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.Immutable
import java.util.Locale

/** Rodzaj pliku – ikona, akcja „Otwórz”. */
enum class FileType { FOLDER, VIDEO, AUDIO, IMAGE, ARCHIVE, APK, PLAYLIST, SUBTITLE, TEXT, DOC, OTHER }

/**
 * Element katalogu. [path] – ścieżka w systemie plików albo adres dokumentu `content://` (SAF); jest też stabilnym kluczem
 * list (`key = { it.path }`). [size] -1 dla katalogów, [modified] w ms (0 – nieznane).
 */
@Immutable
data class FileNode(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long,
    val mime: String? = null,
    val hidden: Boolean = name.startsWith("."),
) {
    val ext: String get() = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val type: FileType get() = if (isDir) FileType.FOLDER else FileTypes.of(name, mime)
    val isDoc: Boolean get() = FsPath.isDoc(path)
}

/** Rozpoznawanie rodzaju pliku po rozszerzeniu (zapas – typ MIME z SAF). */
object FileTypes {
    private val VIDEO = setOf("mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "webm", "wmv", "flv", "mpg", "mpeg", "3gp", "vob", "ogv")
    private val AUDIO = setOf("mp3", "aac", "m4a", "flac", "wav", "ogg", "oga", "opus", "wma", "ac3", "dts", "mka", "alac", "aiff")
    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    private val ARCHIVE = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
    private val PLAYLIST = setOf("m3u", "m3u8", "pls", "xspf")
    private val SUBTITLE = setOf("srt", "ass", "ssa", "vtt", "sub")
    private val TEXT = setOf("txt", "log", "json", "xml", "csv", "md", "ini", "conf", "cfg", "nfo", "html", "htm")
    private val DOC = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "epub")

    fun of(name: String, mime: String? = null): FileType {
        val e = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            e in VIDEO -> FileType.VIDEO
            e in AUDIO -> FileType.AUDIO
            e in IMAGE -> FileType.IMAGE
            e == "apk" -> FileType.APK
            e in ARCHIVE -> FileType.ARCHIVE
            e in PLAYLIST -> FileType.PLAYLIST
            e in SUBTITLE -> FileType.SUBTITLE
            e in TEXT -> FileType.TEXT
            e in DOC -> FileType.DOC
            mime?.startsWith("video/") == true -> FileType.VIDEO
            mime?.startsWith("audio/") == true -> FileType.AUDIO
            mime?.startsWith("image/") == true -> FileType.IMAGE
            mime?.startsWith("text/") == true -> FileType.TEXT
            else -> FileType.OTHER
        }
    }

    /** Typ MIME do otwarcia w innej aplikacji / do utworzenia dokumentu. */
    fun mimeOf(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(e)?.let { return it }
        return when (e) {
            "mkv" -> "video/x-matroska"; "ts", "m2ts", "mts" -> "video/mp2t"; "m3u", "m3u8" -> "audio/x-mpegurl"
            "apk" -> "application/vnd.android.package-archive"; "srt" -> "application/x-subrip"
            else -> "application/octet-stream"
        }
    }
}

/** Sortowanie katalogu (katalogi zawsze nad plikami). */
enum class SortMode(val label: String) {
    NAME_ASC("Nazwa A–Z"), NAME_DESC("Nazwa Z–A"), DATE_NEW("Data – najnowsze"), DATE_OLD("Data – najstarsze"),
    SIZE_BIG("Rozmiar – największe"), SIZE_SMALL("Rozmiar – najmniejsze"), TYPE("Typ pliku");

    fun comparator(): Comparator<FileNode> {
        val byName = Comparator<FileNode> { a, b -> NaturalOrder.compare(a.name, b.name) }
        val inner: Comparator<FileNode> = when (this) {
            NAME_ASC -> byName
            NAME_DESC -> byName.reversed()
            DATE_NEW -> compareByDescending<FileNode> { it.modified }.then(byName)
            DATE_OLD -> compareBy<FileNode> { it.modified }.then(byName)
            SIZE_BIG -> compareByDescending<FileNode> { it.size }.then(byName)
            SIZE_SMALL -> compareBy<FileNode> { it.size }.then(byName)
            TYPE -> compareBy<FileNode> { it.type.ordinal }.thenBy { it.ext }.then(byName)
        }
        return compareBy<FileNode> { !it.isDir }.then(inner)
    }
}

/** Porównanie nazw „jak człowiek”: bez wielkości liter, liczby jako liczby („Odc 2” przed „Odc 10”). */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb); if (c != 0) return c
                i = ei; j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}

/** Ścieżki: system plików albo dokumenty SAF (`content://…/tree/…/document/…`). */
object FsPath {
    fun isDoc(path: String) = path.startsWith("content://")

    fun treeUri(doc: Uri): Uri = DocumentsContract.buildTreeDocumentUri(doc.authority, DocumentsContract.getTreeDocumentId(doc))

    fun sameTree(a: String, b: String): Boolean = runCatching {
        val ua = Uri.parse(a); val ub = Uri.parse(b)
        ua.authority == ub.authority && DocumentsContract.getTreeDocumentId(ua) == DocumentsContract.getTreeDocumentId(ub)
    }.getOrDefault(false)

    fun docId(path: String): String = DocumentsContract.getDocumentId(Uri.parse(path))

    /**
     * Katalog nadrzędny. Dla dokumentu – według identyfikatora dostawcy pamięci zewnętrznej („XXXX:a/b” → „XXXX:a”),
     * nigdy powyżej korzenia drzewa; null – korzeń.
     */
    fun parent(path: String): String? {
        if (!isDoc(path)) return java.io.File(path).parent
        return runCatching {
            val u = Uri.parse(path)
            val tree = DocumentsContract.getTreeDocumentId(u)
            val id = DocumentsContract.getDocumentId(u)
            if (id == tree) return null
            val cut = id.lastIndexOf('/')
            val pid = when {
                cut > id.indexOf(':') -> id.substring(0, cut)
                id.contains(':') -> id.substringBefore(':') + ":"
                else -> return null
            }
            DocumentsContract.buildDocumentUriUsingTree(treeUri(u), if (pid.length < tree.length) tree else pid).toString()
        }.getOrNull()
    }

    /** Ostatni człon (nazwa) ścieżki / dokumentu. */
    fun name(path: String): String =
        if (isDoc(path)) runCatching { docId(path).substringAfterLast('/').substringAfter(':') }.getOrDefault(path).ifBlank { "/" }
        else java.io.File(path).name.ifBlank { path }

    fun child(dir: String, name: String): String = dir.trimEnd('/') + "/" + name

    /** Czy [inner] leży w [outer] (albo jest nim) – ochrona przed kopiowaniem katalogu do samego siebie. */
    fun isInside(inner: String, outer: String): Boolean {
        if (isDoc(inner) != isDoc(outer)) return false
        if (isDoc(inner)) return runCatching { sameTree(inner, outer) && (docId(inner) == docId(outer) || docId(inner).startsWith(docId(outer).trimEnd('/') + "/")) }.getOrDefault(false)
        val o = runCatching { java.io.File(outer).canonicalFile }.getOrElse { java.io.File(outer).absoluteFile }
        var f: java.io.File? = runCatching { java.io.File(inner).canonicalFile }.getOrElse { java.io.File(inner).absoluteFile }
        while (f != null) { if (f == o) return true; f = f.parentFile }
        return false
    }
}

/** Postęp operacji plikowej (kopiowanie, przenoszenie, usuwanie, ZIP). */
@Immutable
data class FileTransferProgress(
    val op: Op = Op.NONE,
    val active: Boolean = false,
    val fileName: String = "",
    val percent: Int = 0,
    val speedMBs: Float = 0f,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val doneFiles: Int = 0,
    val totalFiles: Int = 0,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val error: String? = null,
    /** Katalog docelowy (odświeżenie widoku po zakończeniu). */
    val target: String? = null,
) {
    enum class Op(val label: String) { NONE(""), COPY("Kopiowanie"), MOVE("Przenoszenie"), DELETE("Usuwanie"), ZIP("Pakowanie do ZIP"), UNZIP("Rozpakowywanie ZIP") }
}

/** Właściwości pliku / katalogu. */
data class FileProps(
    val path: String, val name: String, val isDir: Boolean, val size: Long, val files: Int, val dirs: Int,
    val modified: Long, val permissions: String, val readable: Boolean, val writable: Boolean, val mime: String?, val hidden: Boolean,
)

object FileFormat {
    fun size(b: Long): String {
        if (b < 0) return "—"
        if (b < 1024) return "$b B"
        val u = arrayOf("KB", "MB", "GB", "TB")
        var v = b / 1024.0; var i = 0
        while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
        return String.format(Locale.ROOT, if (v >= 100) "%.0f %s" else "%.1f %s", v, u[i]).replace('.', ',')
    }

    fun exact(b: Long): String = String.format(Locale.ROOT, "%,d B", b).replace(',', ' ')

    fun date(ms: Long): String =
        if (ms <= 0) "—" else java.text.SimpleDateFormat("d.MM.yyyy HH:mm", Locale.getDefault()).format(java.util.Date(ms))
}
