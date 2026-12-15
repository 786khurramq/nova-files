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
            val target = File(bdir, i.toString())
            if (f.exists() && f.renameTo(target)) { items += Item(target.name, f.absolutePath, size, target.isDirectory); moved += f } else failed += f
        }
        if (items.isEmpty()) { bdir.deleteRecursively(); return MoveResult(moved, failed, null) }
        // Index: first line is the time, then one line per item (original path URL-encoded, so any name is safe).
        File(bdir, INDEX).writeText(buildString {
            append(now()).append('\n')
            items.forEach { append(it.stored).append('\t').append(it.size).append('\t').append(it.isDir).append('\t').append(URLEncoder.encode(it.original, "UTF-8")).append('\n') }
        })
        return MoveResult(moved, failed, Batch(id, now(), items))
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
        for (it in b.items) {
            val src = File(File(dir, b.id), it.stored)
            var dest = File(it.original)
            if (dest.exists()) dest = File(dest.parentFile, dest.nameWithoutExtension + " (restored)" + (if (dest.extension.isNotEmpty() && !it.isDir) "." + dest.extension else ""))
            dest.parentFile?.mkdirs()
            if (src.renameTo(dest)) back += dest
        }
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
