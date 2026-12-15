package com.nova.files.core.cleaner

import com.nova.files.core.FileCategory
import com.nova.files.core.FileTypes
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest

/** What a group of findings is, and whether it is safe to clean without looking at each item. */
enum class CleanGroup(val title: String, val safe: Boolean, val explain: String) {
    JUNK("Junk files", true, "Temporary files and system leftovers (thumbnail caches, .tmp, Thumbs.db, .DS_Store). Apps recreate them if needed."),
    EMPTY_FOLDERS("Empty folders", true, "Folders with nothing inside (standard folders like Download or DCIM are never listed)."),
    NOVA_CACHE("Nova Files cache", true, "Nova Files' own thumbnails and temporary files. Rebuilt automatically."),
    DUPLICATES("Duplicate files", false, "Exact copies (identical contents, checked with SHA-256). The oldest copy in each set is kept unless you choose otherwise."),
    LARGE_FILES("Large files", false, "Files of {large} or more. Personal files – review before removing."),
    OLD_DOWNLOADS("Old downloads", false, "Files in Download not changed for {days} days or more."),
    APK_FILES("App installation files", false, "APK files you downloaded or received. Installed apps keep working without them – but keep any you use as backups."),
    SIMILAR_PHOTOS("Similar photos", false, "Photos that look nearly the same (bursts, retakes). Nothing is selected for you."),
}

/** One finding. [setKey] groups duplicate or similar sets together. */
data class Candidate(val file: File, val size: Long, val modified: Long, val isDir: Boolean = false, val setKey: String? = null)

data class ScanReport(
    val root: File,
    val files: Int,
    val bytes: Long,
    val categories: Map<FileCategory, Long>,
    val largestFolders: List<Pair<File, Long>>,
    val groups: Map<CleanGroup, List<Candidate>>,
    /** Images that may be checked for similar photos later (most recent first). */
    val photos: List<Candidate>,
    val unreadable: Int,
    val tookMs: Long,
) {
    fun total(g: CleanGroup) = groups[g].orEmpty().sumOf { it.size }
    /** Default selection: everything in safe groups, every duplicate except the copy to keep; nothing else. */
    fun defaultSelection(g: CleanGroup): Set<File> = when {
        g.safe -> groups[g].orEmpty().map { it.file }.toSet()
        g == CleanGroup.DUPLICATES -> Duplicates.extras(groups[g].orEmpty()).map { it.file }.toSet()
        else -> emptySet()
    }
    val safeBytes get() = CleanGroup.entries.filter { it.safe }.sumOf { total(it) }
    val reviewBytes get() = Duplicates.extras(groups[CleanGroup.DUPLICATES].orEmpty()).sumOf { it.size } +
        listOf(CleanGroup.OLD_DOWNLOADS, CleanGroup.APK_FILES).flatMap { groups[it].orEmpty() }.distinctBy { it.file }
            .filter { c -> groups[CleanGroup.DUPLICATES].orEmpty().none { it.file == c.file } }.sumOf { it.size }
}

/**
 * Walks one storage volume once and sorts what it finds into cleanup groups. It only reads; nothing is
 * deleted here. Folders Android keeps private to other apps (Android/data, Android/obb) are not touched.
 */
class StorageScanner(
    private val now: () -> Long = System::currentTimeMillis,
    private val largeMin: Long = 100L * 1024 * 1024,
    private val oldDownloadMs: Long = 90L * 24 * 3600 * 1000,
) {
    private val junkNames = setOf("thumbs.db", ".ds_store", "desktop.ini", "ehthumbs.db")
    private val junkExt = setOf("tmp", "temp")
    private val keepTopLevel = setOf("alarms", "android", "audiobooks", "dcim", "documents", "download", "downloads", "movies", "music",
        "notifications", "pictures", "podcasts", "recordings", "ringtones", "screenshots")
    private val photoExt = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    class Progress(val files: Int, val where: String)

    fun scan(root: File, novaCache: List<File> = emptyList(), isActive: () -> Boolean = { true }, progress: (Progress) -> Unit = {}): ScanReport {
        val start = System.currentTimeMillis()
        val rootPath = root.absolutePath.trimEnd('/')
        val skip = setOf("$rootPath/Android/data", "$rootPath/Android/obb", "$rootPath/${Trash.DIR}")
        val categories = HashMap<FileCategory, Long>()
        val dirSize = HashMap<String, Long>()
        val junk = ArrayList<Candidate>(); val large = ArrayList<Candidate>(); val old = ArrayList<Candidate>()
        val apks = ArrayList<Candidate>(); val photos = ArrayList<Candidate>(); val all = ArrayList<Candidate>()
        val emptyTops = ArrayList<Candidate>()
        var files = 0; var bytes = 0L; var unreadable = 0
        val cutoff = now() - oldDownloadMs
        val downloads = setOf("$rootPath/Download", "$rootPath/Downloads")

        /** Returns true if [dir] holds no files at any depth. */
        fun walk(dir: File, depth: Int, inThumbCache: Boolean): Boolean {
            if (!isActive()) return false
            val kids = dir.listFiles() ?: run { unreadable++; return false }
            if (depth <= 2) progress(Progress(files, dir.absolutePath.removePrefix(rootPath).ifEmpty { "/" }))
            var empty = true
            val emptyKids = ArrayList<File>()
            for (f in kids) {
                val path = f.absolutePath
                if (path in skip) { empty = false; continue }
                if (Files.isSymbolicLink(f.toPath())) { empty = false; continue }
                if (f.isDirectory) {
                    val thumbs = inThumbCache || f.name.equals(".thumbnails", true)
                    val e = walk(f, depth + 1, thumbs)
                    if (e) emptyKids += f else empty = false
                } else {
                    empty = false
                    val size = f.length(); val mod = f.lastModified()
                    files++; bytes += size
                    val cat = FileTypes.category(f.name, false)
                    categories[cat] = (categories[cat] ?: 0) + size
                    var p = f.parentFile
                    while (p != null && p.absolutePath.length > rootPath.length) {
                        dirSize[p.absolutePath] = (dirSize[p.absolutePath] ?: 0) + size; p = p.parentFile
                    }
                    val c = Candidate(f, size, mod)
                    val lname = f.name.lowercase(); val ext = lname.substringAfterLast('.', "")
                    val isJunk = inThumbCache || lname in junkNames || lname.startsWith("._") ||
                        (ext in junkExt && now() - mod > 3_600_000)        // a .tmp touched in the last hour may be in use
                    if (isJunk) { junk += c; continue }
                    all += c
                    if (size >= largeMin) large += c
                    if (downloads.any { path.startsWith("$it/") } && mod < cutoff) old += c
                    if (cat == FileCategory.APK) apks += c
                    if (ext in photoExt && size >= 20 * 1024) photos += c
                }
            }
            // Report only the topmost empty folders; standard top-level folders are never offered.
            if (!empty) for (e in emptyKids) {
                val top = e.parentFile?.absolutePath == rootPath
                if (!(top && e.name.lowercase() in keepTopLevel)) emptyTops += Candidate(e, 0, e.lastModified(), isDir = true)
            }
            return empty
        }

        val rootEmpty = walk(root, 0, false)
        if (rootEmpty) root.listFiles()?.filter { it.isDirectory && it.name.lowercase() !in keepTopLevel && it.absolutePath !in skip }
            ?.forEach { emptyTops += Candidate(it, 0, it.lastModified(), isDir = true) }

        progress(Progress(files, "Checking for duplicates"))
        val dupes = Duplicates.find(all, isActive)

        val cache = novaCache.flatMap { d -> d.walkTopDown().filter { it.isFile }.map { Candidate(it, it.length(), it.lastModified()) }.toList() }
        val folders = dirSize.entries.filter { e -> e.key.removePrefix(rootPath).count { it == '/' } <= 2 }
            .sortedByDescending { it.value }.take(15).map { File(it.key) to it.value }

        return ScanReport(root, files, bytes, categories, folders, linkedMapOf(
            CleanGroup.JUNK to junk.sortedByDescending { it.size },
            CleanGroup.EMPTY_FOLDERS to emptyTops.sortedBy { it.file.absolutePath },
            CleanGroup.NOVA_CACHE to cache,
            CleanGroup.DUPLICATES to dupes,
            CleanGroup.LARGE_FILES to large.sortedByDescending { it.size }.take(300),
            CleanGroup.OLD_DOWNLOADS to old.sortedBy { it.modified },
            CleanGroup.APK_FILES to apks.sortedByDescending { it.size },
        ), photos.sortedByDescending { it.modified }.take(4000), unreadable, System.currentTimeMillis() - start)
    }
}

/** Exact duplicate detection: same size, then same first 64 KB, then same full SHA-256. */
object Duplicates {
    fun find(files: List<Candidate>, isActive: () -> Boolean = { true }): List<Candidate> {
        val out = ArrayList<Candidate>()
        for (bySize in files.filter { it.size >= 1024 }.groupBy { it.size }.values) {
            if (bySize.size < 2) continue
            for (byHead in bySize.groupBy { hash(it.file, 64 * 1024) }.filterKeys { it != null }.values) {
                if (byHead.size < 2) continue
                for ((h, set) in byHead.groupBy { if (it.size <= 64 * 1024) "head" else hash(it.file, Long.MAX_VALUE) }) {
                    if (!isActive()) return out
                    if (h == null || set.size < 2) continue
                    val key = "${set[0].size}:" + (if (h == "head") hash(set[0].file, 64 * 1024) else h)
                    out += set.sortedWith(compareBy({ it.modified }, { it.file.absolutePath.length }, { it.file.absolutePath })).map { it.copy(setKey = key) }
                }
            }
        }
        return out
    }

    /** Every duplicate except the first (oldest) copy in each set. */
    fun extras(dupes: List<Candidate>): List<Candidate> = dupes.groupBy { it.setKey }.values.flatMap { it.drop(1) }

    fun hash(f: File, limit: Long): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(256 * 1024); var left = limit
        FileInputStream(f).use { inp ->
            while (left > 0) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break
                md.update(buf, 0, n); left -= n
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}

/** Similar-photo grouping with a difference hash (dHash) of a 9×8 grey thumbnail. */
object SimilarPhotos {
    /** [grey] holds 9×8 brightness values, row by row. */
    fun dHash(grey: IntArray): Long {
        require(grey.size == 72)
        var h = 0L
        for (y in 0 until 8) for (x in 0 until 8) { h = h shl 1; if (grey[y * 9 + x] > grey[y * 9 + x + 1]) h = h or 1 }
        return h
    }

    fun distance(a: Long, b: Long) = java.lang.Long.bitCount(a xor b)

    /** Groups photos whose hashes differ by at most [maxDistance] bits; only sets of two or more are returned. */
    fun group(hashed: List<Pair<Candidate, Long>>, maxDistance: Int = 6): List<Candidate> {
        val parent = IntArray(hashed.size) { it }
        fun find(i: Int): Int { var x = i; while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }; return x }
        for (i in hashed.indices) for (j in i + 1 until hashed.size)
            if (distance(hashed[i].second, hashed[j].second) <= maxDistance) parent[find(i)] = find(j)
        return hashed.indices.groupBy { find(it) }.values.filter { it.size >= 2 }
            .sortedByDescending { set -> set.sumOf { hashed[it].first.size } }
            .flatMapIndexed { n, set -> set.map { hashed[it].first.copy(setKey = "similar-$n") }.sortedBy { it.modified } }
    }
}
