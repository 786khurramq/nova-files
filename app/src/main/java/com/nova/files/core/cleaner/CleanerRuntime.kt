package com.nova.files.core.cleaner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Cleaner state that survives switching tabs. Scans run in the app scope and can be cancelled. */
class CleanerRuntime(private val ctx: Context, private val scope: CoroutineScope, private val settings: com.nova.files.core.SettingsRepository) {
    /** null = the user empties the trash manually; nothing is removed automatically. */
    private val trashMaxAge: Long? get() = settings.settings.value.trashDays.takeIf { it > 0 }?.let { it * 24L * 3600 * 1000 }
    data class State(
        val root: File? = null,
        val scanning: Boolean = false,
        val files: Int = 0,
        val where: String = "",
        val report: ScanReport? = null,
        val similarRunning: Boolean = false,
        val similarDone: Int = 0,
        val similarTotal: Int = 0,
        val similarChecked: Boolean = false,
        val lastCleanup: Cleanup? = null,
        val trash: List<Trash.Batch> = emptyList(),
    )
    data class Cleanup(val count: Int, val bytes: Long, val batchId: String?, val failed: Int, val permanent: Boolean)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null

    /** Only Nova Files' own regenerable caches (thumbnails, viewer copies) – never other apps' data. */
    private val ownCaches get() = listOf(File(ctx.cacheDir, "thumbs"), File(ctx.cacheDir, "viewer"))

    fun trashFor(root: File) = Trash(root)

    fun refreshTrash(root: File) = scope.launch(Dispatchers.IO) { trashMaxAge?.let { age -> runCatching { Trash(root).purgeOld(age) } }; _state.update { it.copy(trash = Trash(root).batches()) } }

    /** Nova Trash on every drive (for Settings): total items and bytes. */
    suspend fun trashTotals(roots: List<File>): Pair<Int, Long> = withContext(Dispatchers.IO) {
        roots.flatMap { Trash(it).batches() }.let { b -> b.sumOf { it.items.size } to b.sumOf { it.bytes } }
    }
    suspend fun emptyAllTrash(roots: List<File>) = withContext(Dispatchers.IO) {
        roots.forEach { Trash(it).emptyAll() }
        _state.update { it.copy(trash = emptyList(), lastCleanup = null) }
    }

    fun scan(root: File) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            val trash = Trash(root); trashMaxAge?.let { age -> runCatching { trash.purgeOld(age) } }
            val prefs = settings.settings.value
            _state.value = State(root = root, scanning = true, trash = trash.batches())
            val rep = runCatching {
                StorageScanner(largeMin = prefs.largeFileMb.coerceAtLeast(1) * 1024L * 1024, oldDownloadMs = prefs.oldDownloadDays.coerceAtLeast(1) * 24L * 3600 * 1000)
                    .scan(root, ownCaches, isActive = { isActive }) { p -> _state.update { it.copy(files = p.files, where = p.where) } }
            }.getOrNull()
            _state.update { it.copy(scanning = false, report = if (isActive) rep else null) }
        }
    }

    fun cancel() { job?.cancel(); _state.update { it.copy(scanning = false, similarRunning = false) } }

    fun findSimilar() {
        val rep = _state.value.report ?: return
        job?.cancel()
        job = scope.launch(Dispatchers.Default) {
            val photos = rep.photos
            _state.update { it.copy(similarRunning = true, similarDone = 0, similarTotal = photos.size) }
            val hashed = ArrayList<Pair<Candidate, Long>>()
            photos.forEachIndexed { i, p ->
                if (!isActive) return@launch
                grey9x8(p.file)?.let { hashed += p to SimilarPhotos.dHash(it) }
                if (i % 25 == 0) _state.update { it.copy(similarDone = i) }
            }
            val groups = SimilarPhotos.group(hashed)
            _state.update { s -> s.copy(similarRunning = false, similarChecked = true, similarDone = photos.size,
                report = s.report?.let { r -> r.copy(groups = r.groups + (CleanGroup.SIMILAR_PHOTOS to groups)) }) }
        }
    }

    /**
     * Cleans the chosen items: Nova Files' own cache is deleted; everything else moves to Nova Trash on the
     * same drive so it can be restored. Nothing outside [files] is touched.
     */
    suspend fun clean(group: CleanGroup?, files: List<File>): Cleanup = withContext(Dispatchers.IO) {
        val root = _state.value.root ?: return@withContext Cleanup(0, 0, null, files.size, false)
        val cachePaths = ownCaches.map { it.absolutePath + "/" }
        val (cache, rest) = files.partition { f -> cachePaths.any { f.absolutePath.startsWith(it) } }
        var bytes = 0L; val moved = ArrayList<File>(); var failed = 0
        cache.forEach { f -> val n = f.length(); if (f.delete()) { bytes += n; moved += f } else failed++ }
        var batch: String? = null
        if (rest.isNotEmpty()) {
            val sizes = rest.associateWith { if (it.isDirectory) 0L else it.length() }
            val r = Trash(root).moveToTrash(rest)
            batch = r.batch?.id; moved += r.moved; failed += r.failed.size
            bytes += r.moved.sumOf { sizes[it] ?: 0 }
            // Tell the media library the files are gone, so galleries stop showing them.
            runCatching { MediaScannerConnection.scanFile(ctx, r.moved.filter { !it.isDirectory }.map { it.absolutePath }.toTypedArray(), null, null) }
        }
        val removed = moved.map { it.absolutePath }.toSet()
        fun gone(f: File): Boolean { var p: File? = f; while (p != null) { if (p.absolutePath in removed) return true; p = p.parentFile }; return false }
        val result = Cleanup(moved.size, bytes, batch, failed, permanent = rest.isEmpty())
        _state.update { s ->
            s.copy(lastCleanup = result, trash = Trash(root).batches(), report = s.report?.let { r ->
                r.copy(photos = r.photos.filterNot { gone(it.file) }, groups = r.groups.mapValues { (g, list) ->
                    val left = list.filterNot { gone(it.file) }
                    // A duplicate or similar set with one item left is no longer a set.
                    if (g == CleanGroup.DUPLICATES || g == CleanGroup.SIMILAR_PHOTOS) left.groupBy { it.setKey }.values.filter { it.size > 1 }.flatten() else left
                })
            })
        }
        result
    }

    suspend fun restore(batchId: String): Int = withContext(Dispatchers.IO) {
        val root = _state.value.root ?: return@withContext 0
        val back = Trash(root).restore(batchId)
        runCatching { MediaScannerConnection.scanFile(ctx, back.filter { it.isFile }.map { it.absolutePath }.toTypedArray(), null, null) }
        _state.update { s -> s.copy(trash = Trash(root).batches(), lastCleanup = s.lastCleanup?.takeIf { it.batchId != batchId }) }
        back.size
    }

    suspend fun emptyTrash(batchId: String?) = withContext(Dispatchers.IO) {
        val root = _state.value.root ?: return@withContext
        val t = Trash(root)
        if (batchId == null) t.emptyAll() else t.empty(batchId)
        _state.update { s -> s.copy(trash = t.batches(), lastCleanup = if (batchId == null) null else s.lastCleanup?.takeIf { it.batchId != batchId }) }
    }

    fun dismissCleanup() = _state.update { it.copy(lastCleanup = null) }

    private fun grey9x8(f: File): IntArray? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= 64 && o.outHeight / (sample * 2) >= 64) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }) ?: return null
        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        val px = IntArray(72); small.getPixels(px, 0, 9, 0, 0, 9, 8)
        if (small !== bmp) small.recycle(); bmp.recycle()
        IntArray(72) { i -> val c = px[i]; (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000 }
    }.getOrNull()
}
