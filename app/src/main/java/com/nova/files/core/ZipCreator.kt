package com.nova.files.core

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * Creates a .zip from files and folders:
 * - names are stored as UTF-8 so any language works when extracted on phones, PCs and Macs;
 * - already-compressed files (photos, videos, music, archives, APKs) are stored without re-compressing,
 *   which is much faster and loses nothing;
 * - empty folders and file dates are kept; links and unreadable files are skipped and counted;
 * - a cancelled or failed zip is deleted, never left half-written.
 */
object ZipCreator {

    data class Result(val zip: File, val files: Int, val skipped: Int, val bytesIn: Long)

    class ZipCreateError(message: String) : IOException(message)

    private val STORED_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts",
        "mp3", "m4a", "aac", "ogg", "opus", "flac", "wma", "zip", "rar", "7z", "gz", "bz2", "xz", "zst", "apk", "apks", "xapk", "jar", "docx", "xlsx", "pptx", "epub")

    /** "Holiday.zip" for one item; "Archive.zip" for several. */
    fun defaultName(sources: List<File>): String =
        if (sources.size == 1) sources[0].name.let { if (sources[0].isDirectory) it else it.substringBeforeLast('.', it) }.ifBlank { "Archive" } else "Archive"

    /** Total size of regular files under [sources] (for the progress bar and space check). */
    fun totalSize(sources: List<File>): Long = sources.sumOf { s -> s.walkTopDown().filter { it.isFile }.sumOf { it.length() } }

    suspend fun create(sources: List<File>, destDir: File, name: String, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): Result {
        require(sources.isNotEmpty()) { "Nothing selected" }
        val clean = name.trim().removeSuffix(".zip").removeSuffix(".ZIP").replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Archive" }
        val out = ZipExtractor.uniqueChild(destDir, "$clean.zip", false)
        val total = totalSize(sources)
        val free = destDir.usableSpace
        // Worst case the zip is about as big as its contents.
        if (free in 1 until total + (16L shl 20)) throw ZipCreateError("Not enough free space: needs up to ${fmtSize(total)}, ${fmtSize(free)} free")
        val outCanon = out.canonicalPath
        var files = 0; var skipped = 0; var done = 0L; var lastEmit = 0L
        val buf = ByteArray(256 * 1024)
        try {
            ZipOutputStream(out.outputStream().buffered(512 * 1024), Charsets.UTF_8).use { zip ->
                val names = HashSet<String>()
                fun unique(path: String): String {
                    if (names.add(path)) return path
                    val stem = path.substringBeforeLast('.', path); val ext = path.substringAfterLast('.', "").let { if (it.isEmpty() || it.contains('/')) "" else ".$it" }
                    var i = 1; while (!names.add("$stem ($i)$ext")) i++; return "$stem ($i)$ext"
                }
                for (src in sources) {
                    val base = src.parentFile ?: src
                    for (f in src.walkTopDown().onEnter { d -> !java.nio.file.Files.isSymbolicLink(d.toPath()) || d == src }) {
                        coroutineContext.ensureActive()
                        if (f.canonicalPath == outCanon) continue                       // never zip the zip itself
                        if (java.nio.file.Files.isSymbolicLink(f.toPath())) { skipped++; continue }
                        val rel = f.relativeTo(base).invariantSeparatorsPath
                        if (f.isDirectory) {
                            if (f.list().isNullOrEmpty()) zip.putNextEntry(ZipEntry(unique("$rel/")).apply { time = f.lastModified() }).also { zip.closeEntry() }
                            continue
                        }
                        if (!f.canRead()) { skipped++; continue }
                        val ext = f.name.substringAfterLast('.', "").lowercase()
                        zip.setLevel(if (ext in STORED_EXT) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                        zip.putNextEntry(ZipEntry(unique(rel)).apply { time = f.lastModified() })
                        try {
                            f.inputStream().use { input ->
                                while (true) {
                                    val n = input.read(buf); if (n < 0) break
                                    zip.write(buf, 0, n); done += n
                                    if (done - lastEmit >= 512 * 1024) { lastEmit = done; coroutineContext.ensureActive(); onProgress(done, total) }
                                }
                            }
                        } catch (e: IOException) {
                            if (e is ZipCreateError) throw e
                            throw ZipCreateError("Couldn't read ${f.name}: ${e.message ?: "read error"}")
                        }
                        zip.closeEntry(); files++
                    }
                }
                if (files == 0 && names.isEmpty()) throw ZipCreateError("Nothing could be added to the ZIP")
            }
        } catch (t: Throwable) {
            out.delete()
            if (t is IOException && t !is ZipCreateError && t.message?.contains("ENOSPC") == true) throw ZipCreateError("The storage is full")
            throw t
        }
        onProgress(total, total)
        return Result(out, files, skipped, done)
    }
}
