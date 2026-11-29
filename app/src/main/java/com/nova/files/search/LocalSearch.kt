package com.nova.files.search

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import com.nova.files.cloud.core.CloudFile
import com.nova.files.core.FileRepository
import com.nova.files.core.StorageVolumeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/** One search result from any location. */
data class SearchHit(
    val key: String,
    val name: String,
    val isDir: Boolean,
    val size: Long?,
    val modified: Long?,
    /** Human-readable location, e.g. "Internal storage › Download". */
    val where: String,
    val file: File? = null,
    val cloud: CloudFile? = null,
    val score: Int = 0,
)

/** SQL for the MediaStore Files table. Pure so it can be unit-tested. */
object LocalSql {
    data class Sql(val selection: String, val args: List<String>, val order: String)

    fun nameColumn(sdk: Int) = if (sdk >= 29) MediaStore.MediaColumns.DISPLAY_NAME else MediaStore.MediaColumns.DATA

    private fun like(col: String) = "$col LIKE ? ESCAPE '\\'"
    private fun pattern(words: String) = "%" + words.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString("%") { SearchMatch.likeEscape(it) } + "%"

    /** Files (not folders) matching [r]. The app re-checks every row, so SQL only needs to narrow. */
    fun files(r: SearchRequest, now: Long, sdk: Int): Sql {
        val name = nameColumn(sdk)
        val where = mutableListOf("${MediaStore.MediaColumns.DATA} IS NOT NULL"); val args = mutableListOf<String>()
        r.query.terms.forEach { where += like(name); args += "%" + SearchMatch.likeEscape(it) + "%" }
        r.query.phrases.forEach { where += like(name); args += pattern(it) }
        fun anyExt(exts: Collection<String>) {
            if (exts.isEmpty()) return
            where += exts.joinToString(" OR ", "(", ")") { like(name) }; exts.forEach { args += "%." + SearchMatch.likeEscape(it) }
        }
        anyExt(r.query.extensions)
        r.type.extensions()?.let { anyExt(it) }
        r.size.min?.let { where += "${MediaStore.MediaColumns.SIZE} >= ?"; args += it.toString() }
        r.size.max?.let { where += "${MediaStore.MediaColumns.SIZE} < ?"; args += it.toString() }
        r.date.after(now)?.let { where += "${MediaStore.MediaColumns.DATE_MODIFIED} >= ?"; args += (it / 1000).toString() }
        if (!r.showHidden) { where += "${MediaStore.MediaColumns.DATA} NOT LIKE ? ESCAPE '\\'"; args += "%/.%" }
        val order = when (r.sort) {
            SearchSort.NAME -> "$name COLLATE NOCASE ASC"
            SearchSort.SIZE -> "${MediaStore.MediaColumns.SIZE} DESC"
            SearchSort.DATE, SearchSort.RELEVANCE -> "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        }
        return Sql(where.joinToString(" AND "), args, order)
    }

    /** Rows whose path contains every word; folder names are then taken from those paths. */
    fun folderPaths(r: SearchRequest): Sql {
        val where = mutableListOf("${MediaStore.MediaColumns.DATA} IS NOT NULL"); val args = mutableListOf<String>()
        (r.query.terms + r.query.phrases).forEach { where += like(MediaStore.MediaColumns.DATA); args += pattern(it) }
        if (!r.showHidden) { where += "${MediaStore.MediaColumns.DATA} NOT LIKE ? ESCAPE '\\'"; args += "%/.%" }
        return Sql(where.joinToString(" AND "), args, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
    }
}

/**
 * Searches this device. Files come from Android's MediaStore index (no rescanning of storage); volumes
 * MediaStore doesn't cover (some USB drives on TV boxes) get a one-off in-memory index that is reused
 * for 15 minutes.
 */
class LocalSearch(private val ctx: Context, private val files: FileRepository) {
    data class Result(val hits: List<SearchHit>, val hasMore: Boolean)

    private val filesUri: Uri = MediaStore.Files.getContentUri("external")
    private val proj = arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)

    @Volatile private var volumes: List<StorageVolumeInfo> = emptyList()
    private var volumesAt = 0L

    fun hasAccess() = files.hasAllFilesAccess()

    private fun vols(): List<StorageVolumeInfo> {
        if (System.currentTimeMillis() - volumesAt > 60_000) { volumes = files.volumes(); volumesAt = System.currentTimeMillis() }
        return volumes
    }

    fun whereOf(f: File): String {
        val v = vols().filter { f.absolutePath.startsWith(it.path.absolutePath) }.maxByOrNull { it.path.absolutePath.length }
        val parent = f.parentFile?.absolutePath ?: return v?.label ?: ""
        if (v == null) return parent
        val rel = parent.removePrefix(v.path.absolutePath).trim('/')
        return if (rel.isEmpty()) v.label else "${v.label} › ${rel.replace("/", " › ")}"
    }

    private fun query(sql: LocalSql.Sql, offset: Int, limit: Int): Cursor? {
        val cr = ctx.contentResolver
        return if (Build.VERSION.SDK_INT >= 30) {
            cr.query(filesUri, proj, Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sql.selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, sql.args.toTypedArray())
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sql.order)
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
            }, null)
        } else cr.query(filesUri, proj, sql.selection, sql.args.toTypedArray(), "${sql.order} LIMIT $limit OFFSET $offset")
    }

    /** One page of indexed files (and, on the first page, matching folders). */
    suspend fun search(r: SearchRequest, offset: Int, limit: Int, now: Long = System.currentTimeMillis()): Result = withContext(Dispatchers.IO) {
        val out = ArrayList<SearchHit>(); val seen = HashSet<String>()
        if (offset == 0 && folderSearchApplies(r)) for (h in folders(r, now)) if (seen.add(h.key)) out += h
        var more = false
        if (r.type != TypeFilter.FOLDERS) {
            val sql = LocalSql.files(r, now, Build.VERSION.SDK_INT)
            runCatching {
                query(sql, offset, limit + 1)?.use { c ->
                    var rows = 0
                    while (c.moveToNext()) {
                        coroutineContext.ensureActive()
                        if (++rows > limit) { more = true; break }
                        val path = c.getString(0) ?: continue
                        val f = File(path)
                        val name = c.getString(1) ?: f.name
                        val size = c.getLong(2)
                        val mod = c.getLong(3) * 1000
                        if (f.isDirectory) continue
                        if (!SearchMatch.accepts(name, false, size, mod, r, now)) continue
                        if (seen.add(path)) out += SearchHit(path, name, false, size, mod, whereOf(f), file = f, score = SearchMatch.score(name, false, mod, r.query, now))
                    }
                }
            }
        }
        Result(sortHits(out, r.sort), more)
    }

    private fun folderSearchApplies(r: SearchRequest) =
        (r.query.terms.isNotEmpty() || r.query.phrases.isNotEmpty()) && r.query.extensions.isEmpty() &&
            (r.type == TypeFilter.ALL || r.type == TypeFilter.FOLDERS) && r.size == SizeFilter.ANY

    /** Folder names taken from indexed file paths: finds every folder that contains at least one indexed file. */
    private suspend fun folders(r: SearchRequest, now: Long): List<SearchHit> {
        val roots = vols().map { it.path.absolutePath }
        val found = LinkedHashMap<String, File>()
        runCatching {
            query(LocalSql.folderPaths(r), 0, 3000)?.use { c ->
                while (c.moveToNext()) {
                    coroutineContext.ensureActive()
                    val path = c.getString(0) ?: continue
                    val root = roots.filter { path.startsWith("$it/") }.maxByOrNull { it.length } ?: continue
                    var dir = File(path).parentFile
                    while (dir != null && dir.absolutePath.length > root.length) {
                        if (dir.absolutePath !in found && SearchMatch.nameMatches(dir.name, r.query)) found[dir.absolutePath] = dir
                        dir = dir.parentFile
                    }
                    if (found.size >= 300) break
                }
            }
        }
        return found.values.filter { it.isDirectory }.mapNotNull { d ->
            val mod = d.lastModified()
            if (!SearchMatch.accepts(d.name, true, null, mod, r, now)) null
            else SearchHit(d.absolutePath, d.name, true, null, mod, whereOf(d), file = d, score = SearchMatch.score(d.name, true, mod, r.query, now))
        }
    }

    // ------------------------------------------------------------ volumes MediaStore doesn't index

    private class VolumeIndex(val builtAt: Long, val entries: List<IndexedEntry>, val truncated: Boolean)
    data class IndexedEntry(val path: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    private val indexLock = Mutex()
    private val indexes = HashMap<String, VolumeIndex>()
    private val coverage = HashMap<String, Pair<Long, Boolean>>()

    /** Volumes Android's index doesn't cover (checked once every 10 minutes). */
    suspend fun unindexedVolumes(): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        vols().filter { v ->
            val now = System.currentTimeMillis()
            coverage[v.path.absolutePath]?.takeIf { now - it.first < 600_000 }?.second?.let { return@filter !it }
            val covered = runCatching {
                val sql = LocalSql.Sql("${MediaStore.MediaColumns.DATA} LIKE ? ESCAPE '\\'", listOf(SearchMatch.likeEscape(v.path.absolutePath) + "/%"), "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
                query(sql, 0, 1)?.use { it.count > 0 } ?: false
            }.getOrDefault(false)
            coverage[v.path.absolutePath] = now to covered
            !covered && (v.path.list()?.isNotEmpty() == true)
        }
    }

    /** Searches volumes Android doesn't index, building their in-memory index on first use. */
    suspend fun searchUnindexed(r: SearchRequest, cap: Int = 500, now: Long = System.currentTimeMillis()): Result = withContext(Dispatchers.IO) {
        val out = ArrayList<SearchHit>(); var truncated = false
        for (v in unindexedVolumes()) {
            val idx = indexLock.withLock {
                indexes[v.path.absolutePath]?.takeIf { now - it.builtAt < 15 * 60_000 } ?: buildIndex(v.path).also { indexes[v.path.absolutePath] = it }
            }
            truncated = truncated || idx.truncated
            for (e in idx.entries) {
                coroutineContext.ensureActive()
                if (r.type == TypeFilter.FOLDERS && !e.isDir) continue
                if (e.isDir && !folderSearchApplies(r)) continue
                if (!SearchMatch.accepts(e.name, e.isDir, e.size, e.modified, r, now)) continue
                if (!r.showHidden && e.path.contains("/.")) continue
                val f = File(e.path)
                out += SearchHit(e.path, e.name, e.isDir, if (e.isDir) null else e.size, e.modified, whereOf(f), file = f, score = SearchMatch.score(e.name, e.isDir, e.modified, r.query, now))
                if (out.size >= cap) return@withContext Result(sortHits(out, r.sort), true)
            }
        }
        Result(sortHits(out, r.sort), false)
    }

    private suspend fun buildIndex(root: File): VolumeIndex {
        val start = System.currentTimeMillis()
        val out = ArrayList<IndexedEntry>(); val stack = ArrayDeque<File>().apply { add(root) }
        var truncated = false
        val skip = setOf("${root.absolutePath}/Android/data", "${root.absolutePath}/Android/obb")
        while (stack.isNotEmpty()) {
            coroutineContext.ensureActive()
            if (out.size >= MAX_INDEX || System.currentTimeMillis() - start > 30_000) { truncated = true; break }
            val dir = stack.removeLast()
            val kids = dir.listFiles() ?: continue
            for (k in kids) {
                val d = k.isDirectory
                out += IndexedEntry(k.absolutePath, k.name, d, if (d) 0 else k.length(), k.lastModified())
                if (d && k.absolutePath !in skip && !k.name.startsWith(".")) stack.add(k)
            }
        }
        return VolumeIndex(System.currentTimeMillis(), out, truncated)
    }

    companion object {
        const val MAX_INDEX = 300_000

        fun sortHits(h: List<SearchHit>, s: SearchSort): List<SearchHit> = when (s) {
            SearchSort.RELEVANCE -> h.sortedWith(compareByDescending<SearchHit> { it.score }.thenByDescending { it.modified ?: 0 })
            SearchSort.NAME -> h.sortedWith(compareBy<SearchHit> { !it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            SearchSort.DATE -> h.sortedByDescending { it.modified ?: 0 }
            SearchSort.SIZE -> h.sortedByDescending { it.size ?: -1 }
        }
    }
}
