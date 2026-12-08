package pl.iptv.tv.filemanager

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * (po 7.46) Eksplorator plików – etap 1: silnik operacji plikowych.
 * - Wszystko na [Dispatchers.IO]; listowanie / wyszukiwanie / właściwości jako `suspend` (anulowane razem z wywołującym),
 *   operacje długie (kopiuj, przenieś, usuń, ZIP) – jedna naraz w [scope], postęp w [progress], przerwanie [cancel].
 * - Strumieniowo przez bufor [BUFFER] 64 KB – wielogigabajtowe pliki `.mkv` bez ładowania do pamięci (urządzenia 2 GB RAM).
 * - Ścieżki systemu plików i dokumenty SAF (`content://`) w jednym interfejsie; przenoszenie między partycjami
 *   (pamięć wewnętrzna ↔ USB) = kopia + usunięcie źródła, na tej samej partycji – szybkie `renameTo`.
 */
object FileRepository {
    private const val TAG = "FmRepo"
    const val BUFFER = 64 * 1024
    /** Najczęstsza aktualizacja postępu (ms). */
    private const val PROGRESS_MS = 200L
    /** Domyślny limit wyników wyszukiwania. */
    const val SEARCH_LIMIT = 500

    private lateinit var app: Context
    private val cr: ContentResolver get() = app.contentResolver

    fun init(c: Context) { if (!::app.isInitialized) app = c.applicationContext }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _progress = MutableStateFlow(FileTransferProgress())
    val progress: StateFlow<FileTransferProgress> = _progress
    val busy: Boolean get() = job?.isActive == true

    /** Przerywa trwającą operację (częściowo skopiowany plik jest usuwany). */
    fun cancel() { job?.cancel() }

    /** Chowa wynik zakończonej operacji. */
    fun dismiss() { if (!busy) _progress.value = FileTransferProgress() }

    // ================================================================ odczyt

    /** Zawartość katalogu posortowana wg [sort] (katalogi nad plikami). [showHidden] – także pliki „.ukryte”. */
    suspend fun list(dir: String, sort: SortMode = SortMode.NAME_ASC, showHidden: Boolean = false): List<FileNode> = withContext(Dispatchers.IO) {
        children(dir).filter { showHidden || !it.hidden }.sortedWith(sort.comparator())
    }

    /** Element pod ścieżką (null – nie istnieje). */
    suspend fun node(path: String): FileNode? = withContext(Dispatchers.IO) { nodeNow(path) }

    private fun nodeNow(path: String): FileNode? {
        if (!FsPath.isDoc(path)) {
            val f = File(path)
            return if (f.exists()) fileNode(f) else null
        }
        val u = Uri.parse(path)
        return runCatching {
            cr.query(u, DOC_COLS, null, null, null)?.use { c -> if (c.moveToFirst()) docNode(u, c, self = true) else null }
        }.getOrNull()
    }

    private fun fileNode(f: File) = FileNode(f.absolutePath, f.name.ifBlank { f.absolutePath }, f.isDirectory, if (f.isDirectory) -1 else f.length(), f.lastModified())

    private val DOC_COLS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private fun docNode(parentOrSelf: Uri, c: android.database.Cursor, self: Boolean): FileNode {
        val id = c.getString(0)
        val uri = if (self) parentOrSelf else DocumentsContract.buildDocumentUriUsingTree(FsPath.treeUri(parentOrSelf), id)
        val mime = c.getString(2)
        val dir = mime == Document.MIME_TYPE_DIR
        return FileNode(uri.toString(), c.getString(1) ?: id, dir, if (dir || c.isNull(3)) -1 else c.getLong(3),
            if (c.isNull(4)) 0 else c.getLong(4), mime)
    }

    /** Dzieci katalogu (bez sortowania). Wołać na wątku IO. */
    fun children(dir: String): List<FileNode> {
        if (!FsPath.isDoc(dir)) {
            val arr = File(dir).listFiles() ?: return emptyList()
            return arr.map { fileNode(it) }
        }
        val u = Uri.parse(dir)
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(FsPath.treeUri(u), DocumentsContract.getDocumentId(u))
        val out = ArrayList<FileNode>()
        runCatching { cr.query(kids, DOC_COLS, null, null, null)?.use { c -> while (c.moveToNext()) out += docNode(u, c, self = false) } }
            .onFailure { Log.w(TAG, "SAF lista: $it") }
        return out
    }

    /**
     * Wyszukiwanie rekurencyjne po nazwie w [dir] (bez wielkości liter i polskich znaków). Anulowane razem z wywołującym;
     * [onFound] – wyniki na bieżąco (np. lista rosnąca w czasie przeszukiwania dużego dysku).
     */
    suspend fun search(dir: String, query: String, limit: Int = SEARCH_LIMIT, showHidden: Boolean = false,
                       onFound: ((FileNode) -> Unit)? = null): List<FileNode> = withContext(Dispatchers.IO) {
        val q = fold(query.trim())
        val out = ArrayList<FileNode>()
        if (q.isEmpty()) return@withContext out
        val queue = ArrayDeque<String>().apply { add(dir) }
        while (queue.isNotEmpty() && out.size < limit) {
            ensureActive()
            for (n in children(queue.removeFirst())) {
                if (!showHidden && n.hidden) continue
                if (fold(n.name).contains(q)) { out += n; onFound?.invoke(n); if (out.size >= limit) break }
                if (n.isDir) queue.add(n.path)
            }
        }
        out
    }

    private fun fold(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").replace('ł', 'l')

    /** Właściwości: dokładny rozmiar (katalogi – rekurencyjnie), liczba plików, data, uprawnienia. */
    suspend fun properties(n: FileNode): FileProps = withContext(Dispatchers.IO) {
        var size = 0L; var files = 0; var dirs = 0
        if (n.isDir) {
            val q = ArrayDeque<String>().apply { add(n.path) }
            while (q.isNotEmpty()) {
                ensureActive()
                for (c in children(q.removeFirst())) if (c.isDir) { dirs++; q.add(c.path) } else { files++; size += c.size.coerceAtLeast(0) }
            }
        } else { size = n.size; files = 1 }
        var perm = ""; var r = true; var w = true
        if (!n.isDoc) {
            val f = File(n.path)
            r = f.canRead(); w = f.canWrite()
            perm = runCatching { modeString(android.system.Os.stat(n.path).st_mode) }.getOrElse {
                (if (n.isDir) "d" else "-") + (if (r) "r" else "-") + (if (w) "w" else "-") + (if (f.canExecute()) "x" else "-")
            }
        } else perm = "dostęp systemowy (SAF)"
        FileProps(n.path, n.name, n.isDir, size, files, dirs, n.modified, perm, r, w, n.mime ?: if (n.isDir) null else FileTypes.mimeOf(n.name), n.hidden)
    }

    internal fun modeString(mode: Int): String {
        val sb = StringBuilder(if ((mode and 0xF000) == 0x4000) "d" else "-")
        val bits = "rwxrwxrwx"
        for (i in 0 until 9) sb.append(if ((mode shr (8 - i)) and 1 == 1) bits[i] else '-')
        return sb.append(String.format(" (%o)", mode and 0x1FF)).toString()
    }

    // ================================================================ szybkie zmiany

    /** Nowy folder w [dir]; zwraca jego ścieżkę. Nazwa zajęta → „nazwa (2)”. */
    suspend fun createFolder(dir: String, name: String): String = withContext(Dispatchers.IO) {
        val clean = validName(name)
        mkdir(dir, uniqueName(dir, clean))
    }

    /** Zmiana nazwy; zwraca nową ścieżkę. */
    suspend fun rename(n: FileNode, newName: String): String = withContext(Dispatchers.IO) {
        val clean = validName(newName)
        if (clean == n.name) return@withContext n.path
        if (n.isDoc) {
            DocumentsContract.renameDocument(cr, Uri.parse(n.path), clean)?.toString() ?: throw IOException("Nie można zmienić nazwy")
        } else {
            val f = File(n.path); val t = File(f.parentFile, clean)
            if (t.exists()) throw IOException("Element o nazwie „$clean” już istnieje")
            if (!f.renameTo(t)) throw IOException("Nie można zmienić nazwy (brak uprawnień?)")
            t.absolutePath
        }
    }

    /** Dopuszczalna nazwa pliku (bez „/”, znaków sterujących, „.” i „..”). */
    fun validName(name: String): String {
        val n = name.trim()
        if (n.isEmpty() || n == "." || n == ".." || n.any { it == '/' || it == '\u0000' || it.code < 32 }) throw IOException("Nieprawidłowa nazwa")
        if (n.length > 255) throw IOException("Nazwa jest za długa")
        return n
    }

    /** Wolna nazwa w [dir]: „film.mkv” → „film (2).mkv”. */
    fun uniqueName(dir: String, name: String): String {
        val taken = children(dir).mapTo(HashSet()) { it.name.lowercase() }
        if (name.lowercase() !in taken) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot); val ext = name.substring(dot)
        var i = 2
        while ("$base ($i)$ext".lowercase() in taken) i++
        return "$base ($i)$ext"
    }

    private fun mkdir(dir: String, name: String): String {
        if (FsPath.isDoc(dir)) return DocumentsContract.createDocument(cr, Uri.parse(dir), Document.MIME_TYPE_DIR, name)?.toString()
            ?: throw IOException("Nie można utworzyć folderu „$name”")
        val f = File(dir, name)
        if (!f.mkdirs() && !f.isDirectory) throw IOException("Nie można utworzyć folderu „$name” (brak uprawnień?)")
        return f.absolutePath
    }

    private fun openIn(path: String): InputStream =
        if (FsPath.isDoc(path)) cr.openInputStream(Uri.parse(path)) ?: throw IOException("Nie można odczytać pliku") else FileInputStream(path)

    /** Nowy plik [name] w [dir] do zapisu; zwraca ścieżkę i strumień. */
    private fun createOut(dir: String, name: String): Pair<String, OutputStream> {
        if (FsPath.isDoc(dir)) {
            val u = DocumentsContract.createDocument(cr, Uri.parse(dir), FileTypes.mimeOf(name), name) ?: throw IOException("Nie można utworzyć „$name”")
            return u.toString() to (cr.openOutputStream(u, "w") ?: throw IOException("Nie można zapisać „$name”"))
        }
        val f = File(dir, name)
        return f.absolutePath to FileOutputStream(f)
    }

    /** Usuwa element bez postępu (pojedynczy plik / pusty katalog / dokument SAF z całą zawartością). */
    private fun removeOne(path: String, isDir: Boolean): Boolean =
        if (FsPath.isDoc(path)) runCatching { DocumentsContract.deleteDocument(cr, Uri.parse(path)) }.getOrDefault(false)
        else { val f = File(path); if (isDir) f.delete() || !f.exists() else f.delete() || !f.exists() }

    // ================================================================ operacje długie

    /** Kopiuje (albo przenosi – [move]) [sources] do [destDir]. */
    fun copy(sources: List<FileNode>, destDir: String, move: Boolean): Job =
        start(if (move) FileTransferProgress.Op.MOVE else FileTransferProgress.Op.COPY, destDir) { t ->
            for (s in sources) {
                if (s.isDir && FsPath.isInside(destDir, s.path)) throw IOException("Nie można skopiować folderu „${s.name}” do niego samego")
            }
            // przeniesienie na tej samej partycji – zmiana nazwy (natychmiast)
            val rest = ArrayList<FileNode>()
            for (s in sources) {
                currentCoroutineContext().ensureActive()
                if (move && !s.isDoc && !FsPath.isDoc(destDir) && FsPath.parent(s.path) != destDir.trimEnd('/')) {
                    val target = File(destDir, uniqueName(destDir, s.name))
                    if (File(s.path).renameTo(target)) { t.files++; t.name = s.name; continue }
                }
                if (move && FsPath.parent(s.path) == destDir.trimEnd('/')) continue   // ten sam katalog – nic do zrobienia
                rest += s
            }
            t.count(rest)
            for (s in rest) {
                copyTree(s, destDir, t)
                if (move) deleteTree(s, null)
            }
        }

    /** Bezpieczne usuwanie (pliki i całe drzewa katalogów). Korzenie nośników są chronione. */
    fun delete(nodes: List<FileNode>): Job = start(FileTransferProgress.Op.DELETE, nodes.firstOrNull()?.let { FsPath.parent(it.path) }) { t ->
        for (n in nodes) if (isProtected(n.path)) throw IOException("„${n.name}” to główny katalog nośnika – nie można go usunąć")
        t.countFiles(nodes)
        for (n in nodes) deleteTree(n, t)
    }

    /** Pakuje [nodes] do nowego pliku ZIP w [destDir] (nazwa – [zipName], zajęta → „(2)”). */
    fun zip(nodes: List<FileNode>, destDir: String, zipName: String): Job = start(FileTransferProgress.Op.ZIP, destDir) { t ->
        t.count(nodes)
        val name = uniqueName(destDir, validName(if (zipName.endsWith(".zip", true)) zipName else "$zipName.zip"))
        val (outPath, os) = createOut(destDir, name)
        var ok = false
        try {
            ZipOutputStream(os.buffered(BUFFER)).use { z ->
                for (n in nodes) zipNode(z, n, n.name, t)
            }
            ok = true
        } finally { if (!ok) removeOne(outPath, false) }
    }

    /** Rozpakowuje [zipFile] do nowego folderu w [destDir] (ochrona przed ścieżkami „../”). */
    fun unzip(zipFile: FileNode, destDir: String): Job = start(FileTransferProgress.Op.UNZIP, destDir) { t ->
        t.totalBytes = zipFile.size.coerceAtLeast(0); t.totalFiles = 0
        val root = mkdir(destDir, uniqueName(destDir, zipFile.name.substringBeforeLast('.').ifBlank { "archiwum" }))
        val dirs = HashMap<String, String>().apply { put("", root) }
        val counter = CountingInput(openIn(zipFile.path))
        ZipInputStream(counter.buffered(BUFFER)).use { z ->
            val buf = ByteArray(BUFFER)
            while (true) {
                currentCoroutineContext().ensureActive()
                val e = z.nextEntry ?: break
                val rel = safeEntry(e.name) ?: continue
                val parts = rel.split('/').filter { it.isNotEmpty() }
                if (parts.isEmpty()) continue
                val dirParts = if (e.isDirectory) parts else parts.dropLast(1)
                var key = ""; var dirPath = root
                for (p in dirParts) {
                    val k = if (key.isEmpty()) p else "$key/$p"
                    dirPath = dirs.getOrPut(k) { existingChild(dirPath, p)?.takeIf { it.isDir }?.path ?: mkdir(dirPath, p) }
                    key = k
                }
                if (e.isDirectory) continue
                t.name = parts.last()
                val (outPath, os) = createOut(dirPath, uniqueName(dirPath, parts.last()))
                var ok = false
                try {
                    os.use { o -> while (true) { val r = z.read(buf); if (r < 0) break; currentCoroutineContext().ensureActive(); o.write(buf, 0, r); t.bytes = counter.count; t.tick() } }
                    ok = true
                } finally { if (!ok) removeOne(outPath, false) }
                t.files++; t.tick()
            }
        }
    }

    /** Nazwa wpisu ZIP bez „..”, ścieżek bezwzględnych i liter dysku; null – wpis odrzucony (zip slip). */
    internal fun safeEntry(name: String): String? {
        val n = name.replace('\\', '/').trimStart('/')
        if (n.isEmpty()) return null
        val parts = n.split('/')
        if (parts.any { it == ".." } || n.contains(':')) return null
        return parts.filter { it.isNotEmpty() && it != "." }.joinToString("/").ifEmpty { null }
    }

    private fun existingChild(dir: String, name: String): FileNode? = children(dir).firstOrNull { it.name == name }

    // ---------------------------------------------------------------- pomocnicze operacji długich

    /** Stan bieżącej operacji (aktualizacje postępu najwyżej co [PROGRESS_MS]). */
    private class Tracker(val op: FileTransferProgress.Op, val target: String?) {
        var totalBytes = 0L; var totalFiles = 0; var bytes = 0L; var files = 0; var name = ""
        private val started = System.nanoTime(); private var last = 0L

        suspend fun count(nodes: List<FileNode>) {
            for (n in nodes) {
                if (!n.isDir) { totalFiles++; totalBytes += n.size.coerceAtLeast(0); continue }
                val q = ArrayDeque<String>().apply { add(n.path) }
                while (q.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    for (c in children(q.removeFirst())) if (c.isDir) q.add(c.path) else { totalFiles++; totalBytes += c.size.coerceAtLeast(0) }
                }
            }
            publish(force = true)
        }

        suspend fun countFiles(nodes: List<FileNode>) = count(nodes)

        fun tick() { val now = System.nanoTime() / 1_000_000; if (now - last >= PROGRESS_MS) { last = now; publish(false) } }

        fun publish(force: Boolean, done: Boolean = false, cancelled: Boolean = false, error: String? = null) {
            val secs = (System.nanoTime() - started) / 1e9
            val pct = when {
                done && error == null && !cancelled -> 100
                op == FileTransferProgress.Op.DELETE -> if (totalFiles > 0) files * 100 / totalFiles else 0
                totalBytes > 0 -> (bytes * 100 / totalBytes).toInt()
                totalFiles > 0 -> files * 100 / totalFiles
                else -> 0
            }.coerceIn(0, 100)
            _progress.value = FileTransferProgress(op, active = !done, fileName = name, percent = pct,
                speedMBs = if (secs > 0.2) (bytes / secs / (1024 * 1024)).toFloat() else 0f,
                doneBytes = bytes, totalBytes = totalBytes, doneFiles = files, totalFiles = totalFiles,
                finished = done, cancelled = cancelled, error = error, target = target)
        }
    }

    private fun start(op: FileTransferProgress.Op, target: String?, work: suspend (Tracker) -> Unit): Job {
        if (busy) throw IllegalStateException("Trwa inna operacja na plikach")
        val t = Tracker(op, target)
        t.publish(force = true)
        // ATOMIC – przerwanie tuż po starcie też kończy się stanem „przerwano” (bez wiszącego paska postępu)
        val j = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                currentCoroutineContext().ensureActive()
                work(t)
                t.publish(force = true, done = true)
            } catch (e: CancellationException) {
                t.publish(force = true, done = true, cancelled = true)
            } catch (e: Throwable) {
                Log.w(TAG, "${op.label}: $e")
                t.publish(force = true, done = true, error = e.message ?: e.javaClass.simpleName)
            }
        }
        job = j
        return j
    }

    private suspend fun copyTree(s: FileNode, destDir: String, t: Tracker) {
        currentCoroutineContext().ensureActive()
        val name = uniqueName(destDir, s.name)
        if (s.isDir) {
            val d = mkdir(destDir, name)
            for (c in children(s.path)) copyTree(c, d, t)
            return
        }
        t.name = s.name
        val (outPath, os) = createOut(destDir, name)
        var ok = false
        try {
            openIn(s.path).use { i -> os.use { o -> pump(i, o, t) } }
            if (!s.isDoc && !FsPath.isDoc(outPath) && s.modified > 0) File(outPath).setLastModified(s.modified)
            ok = true
        } finally { if (!ok) removeOne(outPath, false) }
        t.files++; t.tick()
    }

    /** Strumieniowe kopiowanie przez bufor 64 KB z możliwością przerwania po każdym bloku. */
    private suspend fun pump(i: InputStream, o: OutputStream, t: Tracker) {
        val buf = ByteArray(BUFFER)
        val ctx = currentCoroutineContext()
        while (true) {
            val r = i.read(buf)
            if (r < 0) break
            ctx.ensureActive()
            o.write(buf, 0, r)
            t.bytes += r; t.tick()
        }
        if (o is FileOutputStream) runCatching { o.fd.sync() }
    }

    private suspend fun deleteTree(n: FileNode, t: Tracker?) {
        currentCoroutineContext().ensureActive()
        if (n.isDoc) {   // dostawca dokumentów usuwa całe drzewo sam
            if (!removeOne(n.path, n.isDir)) throw IOException("Nie można usunąć „${n.name}”")
            t?.let { it.files++; it.name = n.name; it.tick() }
            return
        }
        if (n.isDir) for (c in children(n.path)) deleteTree(c, t)
        t?.name = n.name
        if (!removeOne(n.path, n.isDir)) throw IOException("Nie można usunąć „${n.name}” (brak uprawnień?)")
        if (!n.isDir) t?.let { it.files++; it.tick() }
    }

    private suspend fun zipNode(z: ZipOutputStream, n: FileNode, rel: String, t: Tracker) {
        currentCoroutineContext().ensureActive()
        if (n.isDir) {
            z.putNextEntry(ZipEntry("$rel/").apply { if (n.modified > 0) time = n.modified }); z.closeEntry()
            for (c in children(n.path)) zipNode(z, c, "$rel/${c.name}", t)
            return
        }
        t.name = n.name
        z.putNextEntry(ZipEntry(rel).apply { if (n.modified > 0) time = n.modified })
        openIn(n.path).use { i -> pump(i, z, t) }
        z.closeEntry()
        t.files++; t.tick()
    }

    /** Korzenie nośników, skróty i „/” – nie do usunięcia. */
    fun isProtected(path: String): Boolean {
        val p = path.trimEnd('/')
        if (p.isEmpty() || p == "/storage" || p == "/sdcard" || p == "/storage/emulated" || p == "/storage/emulated/0") return true
        return StorageVolumeProvider.volumes.value.any { it.path.trimEnd('/') == p }
    }

    /** Liczy bajty odczytane ze źródła (postęp rozpakowywania wg rozmiaru archiwum). */
    private class CountingInput(private val inner: InputStream) : InputStream() {
        @Volatile var count = 0L
        override fun read(): Int = inner.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) count += it }
        override fun close() = inner.close()
    }

    // ================================================================ (etap 3) podglądy i odbiór plików

    /** Wpis archiwum ZIP (podgląd zawartości). */
    data class ZipItem(val name: String, val size: Long, val isDir: Boolean)

    /** Zawartość archiwum (bez rozpakowania; najwyżej [limit] wpisów – [ZipListing.more] gdy jest więcej). */
    data class ZipListing(val items: List<ZipItem>, val total: Int, val bytes: Long, val more: Boolean)

    suspend fun zipEntries(n: FileNode, limit: Int = 1000): ZipListing = withContext(Dispatchers.IO) {
        val out = ArrayList<ZipItem>(); var total = 0; var bytes = 0L
        ZipInputStream(openIn(n.path).buffered(BUFFER)).use { z ->
            while (true) {
                ensureActive()
                val e = z.nextEntry ?: break
                val name = safeEntry(e.name) ?: continue
                total++
                if (!e.isDirectory) bytes += e.size.coerceAtLeast(0)
                if (out.size < limit) out += ZipItem(name, e.size, e.isDirectory)
            }
        }
        ZipListing(out, total, bytes, total > out.size)
    }

    /** Porcja tekstu pliku od bajtu [offset]: tekst, kolejne przesunięcie, koniec pliku, kodowanie. */
    data class TextChunk(val text: String, val next: Long, val eof: Boolean, val charset: String, val fileSize: Long)

    /** Domyślna porcja podglądu tekstu (duże logi czytane kawałkami – bez zawieszania interfejsu). */
    const val TEXT_CHUNK = 256 * 1024

    /**
     * Czyta porcję tekstu (granica porcji nie przecina znaku UTF-8). [charset] null – rozpoznanie: BOM / poprawne UTF-8,
     * inaczej Windows-1250 (polskie napisy .srt i listy z Windows).
     */
    suspend fun readTextChunk(path: String, offset: Long = 0, max: Int = TEXT_CHUNK, charset: String? = null): TextChunk = withContext(Dispatchers.IO) {
        val size = if (FsPath.isDoc(path)) nodeNow(path)?.size ?: -1 else File(path).length()
        openIn(path).use { i ->
            var skip = offset
            while (skip > 0) { val k = i.skip(skip); if (k <= 0) break; skip -= k }
            val buf = ByteArray(max + 4)
            var len = 0
            while (len < max) { val r = i.read(buf, len, max - len); if (r < 0) break; len += r }
            val eofHere = len < max || i.read().also { if (it >= 0) { buf[len] = it.toByte(); len++ } } < 0
            var cut = len
            if (!eofHere) cut = utf8Cut(buf, len)
            var start = 0
            if (offset == 0L && cut >= 3 && buf[0] == 0xEF.toByte() && buf[1] == 0xBB.toByte() && buf[2] == 0xBF.toByte()) start = 3
            val cs = charset ?: if (validUtf8(buf, start, cut)) "UTF-8" else "windows-1250"
            TextChunk(String(buf, start, cut - start, charset(cs)), offset + cut, eofHere && cut == len, cs, size)
        }
    }

    /** Długość porcji bez niepełnego znaku UTF-8 na końcu. */
    internal fun utf8Cut(b: ByteArray, len: Int): Int {
        var i = len - 1; var back = 0
        while (i >= 0 && back < 4 && (b[i].toInt() and 0xC0) == 0x80) { i--; back++ }
        if (i < 0) return len
        val lead = b[i].toInt() and 0xFF
        val need = when { lead < 0x80 -> 1; lead >= 0xF0 -> 4; lead >= 0xE0 -> 3; lead >= 0xC0 -> 2; else -> 1 }
        return if (i + need > len) i else len
    }

    internal fun validUtf8(b: ByteArray, from: Int, to: Int): Boolean = runCatching {
        java.nio.charset.StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(b, from, to - from)); true
    }.getOrDefault(false)

    /** Zapis tekstu (edytor): plik – przez plik tymczasowy i zmianę nazwy (awaria w trakcie nie niszczy oryginału); SAF – „wt”. */
    suspend fun writeText(path: String, text: String, charset: String = "UTF-8") = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(charset(charset))
        if (FsPath.isDoc(path)) {
            (cr.openOutputStream(Uri.parse(path), "wt") ?: throw IOException("Nie można zapisać pliku")).use { it.write(bytes) }
            return@withContext
        }
        val f = File(path)
        val tmp = File(f.parentFile, ".${f.name}.tmp")
        FileOutputStream(tmp).use { it.write(bytes); runCatching { it.fd.sync() } }
        if (!tmp.renameTo(f)) { f.writeBytes(bytes); tmp.delete() }
    }

    /**
     * Zapis pliku przychodzącego strumieniem (telefon → telewizor) do [dir] pod wolną nazwą; bufor 64 KB, nic w pamięci.
     * Zwraca ścieżkę pliku. Przerwany / niepełny plik jest usuwany.
     */
    fun receiveStream(dir: String, name: String, input: InputStream, length: Long, onBytes: ((Long) -> Unit)? = null): String {
        val clean = validName(name.substringAfterLast('/').substringAfterLast('\\'))
        if (!FsPath.isDoc(dir) && length > 0) {
            val free = runCatching { android.os.StatFs(dir).availableBytes }.getOrDefault(Long.MAX_VALUE)
            if (length > free) throw IOException("Za mało miejsca na nośniku")
        }
        val (path, os) = createOut(dir, uniqueName(dir, clean))
        var done = 0L; var ok = false
        try {
            os.use { o ->
                val buf = ByteArray(BUFFER)
                while (length < 0 || done < length) {
                    val want = if (length < 0) BUFFER.toLong() else minOf(BUFFER.toLong(), length - done)
                    val r = input.read(buf, 0, want.toInt())
                    if (r < 0) break
                    o.write(buf, 0, r); done += r; onBytes?.invoke(done)
                }
                if (o is FileOutputStream) runCatching { o.fd.sync() }
            }
            if (length >= 0 && done < length) throw IOException("Przerwane przesyłanie (${done} z ${length} B)")
            ok = true
        } finally { if (!ok) removeOne(path, false) }
        return path
    }

    /** Testy: czeka na koniec bieżącej operacji. */
    internal suspend fun joinForTest() { job?.join() }
}
