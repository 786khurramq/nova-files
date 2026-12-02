package com.nova.files.core

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/**
 * Extracts .zip archives safely:
 * - entries that would escape the destination ("zip slip", absolute paths, "..") are skipped;
 * - names written in old DOS encoding are read correctly (UTF-8 first, then CP437);
 * - existing files are never overwritten (a " (1)" copy is made instead);
 * - on failure or cancel, everything this extraction created is removed again.
 */
object ZipExtractor {

    data class Result(val target: File, val files: Int, val skipped: Int)

    class ZipError(message: String) : IOException(message)

    /** Folder name used for "Extract to folder": the archive name without .zip. */
    fun folderNameFor(zipName: String): String =
        zipName.substringBeforeLast('.', zipName).trim().ifEmpty { "Extracted" }

    /** First free name in [dir]: "name", "name (1)", "name (2)"… keeping the extension for files. */
    fun uniqueChild(dir: File, name: String, isDir: Boolean): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = if (isDir) name else name.substringBeforeLast('.', name)
        val ext = if (isDir || !name.contains('.') || name.startsWith('.')) "" else "." + name.substringAfterLast('.')
        var i = 1
        while (f.exists()) { f = File(dir, "$base ($i)$ext"); i++ }
        return f
    }

    /** Cleans an entry name into safe relative path segments, or null if it must be skipped. */
    fun safeSegments(entryName: String): List<String>? {
        val segs = entryName.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.isEmpty() || segs.any { it == ".." }) return null
        if (entryName.startsWith("/") || entryName.matches(Regex("^[A-Za-z]:.*"))) return null
        return segs.map { s -> s.map { ch -> if (ch.code < 32 || ch in "<>:\"|?*") '_' else ch }.joinToString("").trimEnd('.', ' ').ifEmpty { "_" } }
    }

    /**
     * Extracts a zip file into [destDir]. With [intoNewFolder] a new folder named after the archive is
     * created (never merged into an existing one); otherwise files go straight into [destDir].
     */
    suspend fun extract(zip: File, destDir: File, intoNewFolder: Boolean, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): Result {
        val total = try { openZip(zip).use { z -> z.entries().asSequence().filter { !it.isDirectory }.sumOf { it.size.coerceAtLeast(0) } } }
        catch (e: ZipException) { throw ZipError(message(e)) }
        checkSpace(destDir, total)
        return run(destDir, folderNameFor(zip.name), intoNewFolder, total, onProgress) { w ->
            openZip(zip).use { z ->
                for (e in z.entries()) {
                    coroutineContext.ensureActive()
                    w.entry(e.name, e.isDirectory, e.time) { try { z.getInputStream(e) } catch (x: ZipException) { throw ZipError(message(x)) } }
                    onProgress(w.bytes, total)
                }
            }
        }
    }

    /** Extracts from a stream (e.g. a zip opened from another app) into a new folder in [destDir]. */
    suspend fun extract(open: () -> InputStream, zipName: String, sizeHint: Long, destDir: File, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): Result {
        checkSpace(destDir, sizeHint)
        suspend fun pass(cs: Charset) = run(destDir, folderNameFor(zipName), true, sizeHint, onProgress) { w ->
            ZipInputStream(open().buffered(), cs).use { z ->
                var any = false
                while (true) {
                    val e = try { z.nextEntry } catch (x: ZipException) { throw ZipError(message(x)) } ?: break
                    any = true
                    coroutineContext.ensureActive()
                    w.entry(e.name, e.isDirectory, e.time) { object : java.io.FilterInputStream(z) { override fun close() { z.closeEntry() } } }
                    onProgress(w.bytes, sizeHint)
                }
                if (!any) throw ZipError("This ZIP file is empty or damaged")
            }
        }
        return try { pass(Charsets.UTF_8) } catch (e: IllegalArgumentException) { pass(Charset.forName("IBM437")) }
    }

    // ---------------------------------------------------------------- internals

    private fun openZip(f: File): ZipFile {
        val first = try {
            return ZipFile(f, Charsets.UTF_8).also { z -> z.entries().asSequence().forEach { it.name } }
        } catch (e: IllegalArgumentException) { e } catch (e: ZipException) { e }
        // Names that aren't valid UTF-8 (older Windows zips) are read as DOS code page 437.
        return try { ZipFile(f, Charset.forName("IBM437")) }
        catch (e: ZipException) { throw ZipError(message(first as? ZipException ?: e)) }
    }

    private fun message(e: ZipException): String {
        val m = e.message.orEmpty().lowercase()
        return when {
            "encrypt" in m -> "This ZIP is password-protected. Password-protected ZIPs can't be extracted yet."
            "zip64" in m || "unsupported" in m || "compression method" in m -> "This ZIP uses a format that isn't supported"
            else -> "This ZIP file is damaged or not a ZIP file"
        }
    }

    private fun checkSpace(dir: File, needed: Long) {
        if (!dir.isDirectory && !dir.mkdirs()) throw ZipError("Can't write to ${dir.name}")
        val free = dir.usableSpace
        if (needed > 0 && free in 1 until needed + (16L shl 20)) throw ZipError("Not enough free space: needs ${fmtSize(needed)}, ${fmtSize(free)} free")
    }

    private class Writer(val root: File, val tick: (Long) -> Unit) {
        val created = ArrayList<File>(); var files = 0; var skipped = 0; var bytes = 0L
        private val rootPath = root.canonicalPath
        private val rootCanon = rootPath + File.separator
        private val buf = ByteArray(64 * 1024)

        fun entry(name: String, isDir: Boolean, time: Long, stream: () -> InputStream) {
            val segs = safeSegments(name) ?: run { skipped++; return }
            var parent = root
            for (s in segs.dropLast(1)) parent = mkdir(File(parent, s))
            val last = segs.last()
            if (isDir) { mkdir(File(parent, last)); return }
            val out = ZipExtractor.uniqueChild(parent, last, false)
            if (!out.canonicalPath.startsWith(rootCanon)) { skipped++; return }
            created += out
            stream().use { input -> out.outputStream().use { o ->
                while (true) { val n = input.read(buf); if (n < 0) break; o.write(buf, 0, n); bytes += n; tick(bytes) }
            } }
            if (time > 0) out.setLastModified(time)
            files++
        }

        private fun mkdir(d: File): File {
            val cp = d.canonicalPath
            if (cp != rootPath && !cp.startsWith(rootCanon)) throw ZipError("Unsafe folder in ZIP")
            if (d.isDirectory) return d
            if (d.exists()) return mkdir(ZipExtractor.uniqueChild(d.parentFile!!, d.name, true))
            if (!d.mkdirs()) throw ZipError("Can't create folder ${d.name}")
            created += d
            return d
        }
    }

    private suspend fun run(destDir: File, folderName: String, intoNewFolder: Boolean, total: Long, onProgress: (Long, Long) -> Unit, body: suspend (Writer) -> Unit): Result {
        val target = if (intoNewFolder) uniqueChild(destDir, folderName, true) else destDir
        val newFolder = intoNewFolder && !target.exists()
        if (newFolder && !target.mkdirs()) throw ZipError("Can't create folder ${target.name}")
        val ctx = coroutineContext
        var last = 0L
        val w = Writer(target) { b -> ctx.ensureActive(); if (b - last >= 256 * 1024) { last = b; onProgress(b, total) } }
        try {
            body(w)
        } catch (t: Throwable) {
            // Undo: remove only what this extraction created.
            if (newFolder) target.deleteRecursively()
            else w.created.asReversed().forEach { it.delete() }
            throw t
        }
        return Result(target, w.files, w.skipped)
    }
}
