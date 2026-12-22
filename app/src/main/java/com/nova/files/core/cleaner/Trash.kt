package com.nova.files.core.cleaner

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Nova Files' own recycle bin for the Cleaner: items are moved (not copied) into a hidden folder on the
 * same drive, so moving is instant and nothing is lost until the user empties it or 30 days pass.
 * A .nomedia file keeps trashed photos and videos out of gallery apps.
 */
class Trash(private val volumeRoot: File, private val now: () -> Long = System::currentTimeMillis) {
    val dir = File(volumeRoot, DIR)

    data class Batch(val id: String, val created: Long, val items: List<Item>) {
        val bytes get() = items.sumOf { it.size }
    }
    data class Item(val stored: String, val original: String, val size: Long, val isDir: Boolean)
    data class MoveResult(val moved: List<File>, val failed: List<File>, val batch: Batch?)

    fun moveToTrash(files: List<File>): MoveResult {
        val id = now().toString() + "-" + (1000..9999).random()
        val bdir = File(dir, id)
        if (!bdir.mkdirs()) return MoveResult(emptyList(), files, null)
        runCatching { File(dir, ".nomedia").createNewFile() }
        val items = ArrayList<Item>(); val moved = ArrayList<File>(); val failed = ArrayList<File>()
        files.forEachIndexed { i, f ->
            val size = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
            // Keep the extension so the Recycle bin can show thumbnails.
            val target = File(bdir, i.toString() + if (!f.isDirectory && f.extension.isNotEmpty()) "." + f.extension.take(12) else "")
            if (f.exists() && f.renameTo(target)) { items += Item(target.name, f.absolutePath, size, target.isDirectory); moved += f } else failed += f
        }
        if (items.isEmpty()) { bdir.deleteRecursively(); return MoveResult(moved, failed, null) }
        writeIndex(bdir, now(), items)
        return MoveResult(moved, failed, Batch(id, now(), items))
    }

    /** Index: first line is the time, then one line per item (original path URL-encoded, so any name is safe). */
    private fun writeIndex(bdir: File, created: Long, items: List<Item>) {
        File(bdir, INDEX).writeText(buildString {
            append(created).append('\n')
            items.forEach { append(it.stored).append('\t').append(it.size).append('\t').append(it.isDir).append('\t').append(URLEncoder.encode(it.original, "UTF-8")).append('\n') }
        })
    }

    /** Where an item is kept while in the bin (for previews). */
    fun storedFile(batchId: String, item: Item) = File(File(dir, batchId), item.stored)

    /** Restores one item. Returns where it was put back, or null if that failed. */
    fun restoreItem(batchId: String, stored: String): File? {
        val b = batches().firstOrNull { it.id == batchId } ?: return null
        val it = b.items.firstOrNull { it.stored == stored } ?: return null
        val dest = putBack(File(File(dir, b.id), it.stored), it) ?: return null
        val rest = b.items - it
        if (rest.isEmpty()) File(dir, b.id).deleteRecursively() else writeIndex(File(dir, b.id), b.created, rest)
        return dest
    }

    /** Deletes one item for good. */
    fun deleteItem(batchId: String, stored: String): Boolean {
        val b = batches().firstOrNull { it.id == batchId } ?: return false
        val it = b.items.firstOrNull { it.stored == stored } ?: return false
        val ok = File(File(dir, b.id), it.stored).deleteRecursively()
        val rest = b.items - it
        if (rest.isEmpty()) File(dir, b.id).deleteRecursively() else writeIndex(File(dir, b.id), b.created, rest)
        return ok
    }

    private fun putBack(src: File, it: Item): File? {
        var dest = File(it.original)
        if (dest.exists()) dest = File(dest.parentFile, dest.nameWithoutExtension + " (restored)" + (if (dest.extension.isNotEmpty() && !it.isDir) "." + dest.extension else ""))
        dest.parentFile?.mkdirs()
        return if (src.renameTo(dest)) dest else null
    }

    fun batches(): List<Batch> = (dir.listFiles() ?: emptyArray()).filter { it.isDirectory }.mapNotNull { b ->
        runCatching {
            val lines = File(b, INDEX).readLines().filter { it.isNotBlank() }
            Batch(b.name, lines.first().trim().toLong(), lines.drop(1).map { l ->
                val (stored, size, isDir, orig) = l.split('\t', limit = 4)
                Item(stored, URLDecoder.decode(orig, "UTF-8"), size.toLong(), isDir.toBoolean())
            }.filter { File(b, it.stored).exists() })
        }.getOrNull()
    }.filter { it.items.isNotEmpty() }.sortedByDescending { it.created }

    /** Puts a batch back. If something new now has the original name, the restored copy gets " (restored)". */
    fun restore(batchId: String): List<File> {
        val b = batches().firstOrNull { it.id == batchId } ?: return emptyList()
        val back = ArrayList<File>()
        for (it in b.items) putBack(File(File(dir, b.id), it.stored), it)?.let { back += it }
        cleanup(b.id)
        return back
    }

    fun empty(batchId: String) = File(dir, batchId).deleteRecursively()
    fun emptyAll() { batches().forEach { empty(it.id) } }

    /** Permanently removes batches older than [maxAgeMs] (default 30 days). */
    fun purgeOld(maxAgeMs: Long = 30L * 24 * 3600 * 1000): Int {
        val old = batches().filter { now() - it.created > maxAgeMs }
        old.forEach { empty(it.id) }
        return old.size
    }

    private fun cleanup(batchId: String) {
        val bdir = File(dir, batchId)
        if (bdir.listFiles()?.all { it.name == INDEX } != false) bdir.deleteRecursively()
    }

    companion object {
        const val DIR = ".NovaTrash"
        private const val INDEX = "index.txt"
    }
}
