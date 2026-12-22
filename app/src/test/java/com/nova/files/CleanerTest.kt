package com.nova.files

import com.nova.files.core.FileCategory
import com.nova.files.core.cleaner.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class CleanerTest {
    private val day = 24L * 3600 * 1000
    private val now = 1_800_000_000_000L
    private fun root() = Files.createTempDirectory("vol").toFile()
    private fun file(root: File, rel: String, size: Int = 2048, seed: Int = rel.hashCode(), ageDays: Long = 1): File =
        File(root, rel).apply { parentFile.mkdirs(); writeBytes(Random(seed).nextBytes(size)); setLastModified(now - ageDays * day) }

    private fun scanner() = StorageScanner(now = { now }, largeMin = 1_000_000)

    @Test fun findsEachGroupAndNeverPersonalFilesAsSafe() {
        val r = root()
        val photo = file(r, "DCIM/Camera/IMG_1.jpg", 50_000, seed = 7, ageDays = 400)
        val copy = file(r, "Pictures/IMG_1 copy.jpg", 50_000, seed = 7, ageDays = 3)          // exact duplicate
        val copy2 = file(r, "Download/IMG_1.jpg", 50_000, seed = 7, ageDays = 200)             // third copy, also an old download
        file(r, "Pictures/other.jpg", 50_000, seed = 8)                                         // same size, different bytes
        file(r, "DCIM/.thumbnails/123.jpg", 4000)
        file(r, "Music/Thumbs.db", 100); file(r, "Documents/._notes.txt", 100); file(r, "Documents/.DS_Store", 100)
        val oldTmp = file(r, "Documents/draft.tmp", 100, ageDays = 2)
        val freshTmp = file(r, "Documents/live.tmp", 100, ageDays = 0)                           // maybe in use: not junk
        val big = file(r, "Movies/film.mkv", 1_500_000)
        val oldApk = file(r, "Download/game.apk", 3000, ageDays = 120)
        val newDl = file(r, "Download/today.pdf", 3000, ageDays = 1)
        File(r, "Old/Empty/Deeper").mkdirs(); File(r, "Movies/Empty").mkdirs()
        File(r, "Podcasts").mkdirs()                                                            // standard folder: never offered
        file(r, "Android/data/com.other/cache/x.bin", 5000)                                      // other apps' private data: skipped
        file(r, "${Trash.DIR}/1/0", 5000)                                                        // our own trash: skipped

        val rep = scanner().scan(r)
        fun g(x: CleanGroup) = rep.groups[x].orEmpty().map { it.file.relativeTo(r).path }.toSet()

        assertEquals(setOf("DCIM/.thumbnails/123.jpg", "Music/Thumbs.db", "Documents/._notes.txt", "Documents/.DS_Store", "Documents/draft.tmp"), g(CleanGroup.JUNK))
        assertFalse(freshTmp.relativeTo(r).path in g(CleanGroup.JUNK))
        assertEquals(setOf("Old", "Movies/Empty"), g(CleanGroup.EMPTY_FOLDERS))
        assertEquals(setOf(photo, copy, copy2).map { it.relativeTo(r).path }.toSet(), g(CleanGroup.DUPLICATES))
        assertEquals("oldest copy is kept by default", setOf(copy, copy2), rep.defaultSelection(CleanGroup.DUPLICATES))
        assertEquals(setOf("Movies/film.mkv"), g(CleanGroup.LARGE_FILES))
        assertEquals(setOf("Download/IMG_1.jpg", "Download/game.apk"), g(CleanGroup.OLD_DOWNLOADS))
        assertFalse(newDl.relativeTo(r).path in g(CleanGroup.OLD_DOWNLOADS))
        assertEquals(setOf("Download/game.apk"), g(CleanGroup.APK_FILES))
        assertTrue("review groups start unselected", rep.defaultSelection(CleanGroup.LARGE_FILES).isEmpty())
        assertTrue(rep.groups.values.flatten().none { it.file.path.contains("/Android/data/") || it.file.path.contains(Trash.DIR) })
        // Analyser
        assertEquals(1_500_000L, rep.categories[FileCategory.VIDEO])
        assertEquals("Movies", rep.largestFolders.first().first.name)
        assertTrue(rep.safeBytes > 0)
        assertEquals("duplicate extras + the APK, each counted once", 2 * 50_000L + 3000L, rep.reviewBytes)
        assertTrue(big.exists() && oldTmp.exists() && oldApk.exists())   // scanning never deletes
    }

    @Test fun trashMovesRestoresAndPurges() {
        val r = root(); var t = now
        val trash = Trash(r) { t }
        val a = file(r, "Download/a.pdf", 1000); val d = File(r, "Old/Empty").apply { mkdirs() }
        val res = trash.moveToTrash(listOf(a, d, File(r, "missing.txt")))
        assertEquals(2, res.moved.size); assertEquals(1, res.failed.size)
        assertFalse(a.exists()); assertFalse(d.exists())
        assertTrue(File(trash.dir, ".nomedia").exists())
        assertEquals(1000L, trash.batches().single().bytes)
        // A new file took the old name meanwhile: restore keeps both.
        file(r, "Download/a.pdf", 10, seed = 99)
        val back = trash.restore(res.batch!!.id)
        assertEquals(setOf("a (restored).pdf", "Empty"), back.map { it.name }.toSet())
        assertTrue(d.isDirectory); assertTrue(trash.batches().isEmpty())
        // Purge after 30 days.
        trash.moveToTrash(listOf(file(r, "x/y z\tq.txt", 10)))
        assertEquals("y z\tq.txt", File(trash.batches().single().items.single().original).name)
        t += 31 * day
        assertEquals(1, trash.purgeOld()); assertTrue(trash.batches().isEmpty())
    }

    @Test fun recycleBinSingleItemRestoreAndDelete() {
        val r = root(); val trash = Trash(r) { now }
        val photo = file(r, "DCIM/Camera/IMG_9.jpg", 500, seed = 1)
        val doc = file(r, "Documents/report.pdf", 300, seed = 2)
        val folder = File(r, "Music/Album").apply { mkdirs() }; file(r, "Music/Album/song.mp3", 200, seed = 3)
        val b = trash.moveToTrash(listOf(photo, doc, folder)).batch!!
        assertTrue("extension kept for previews", b.items.first { it.original == photo.absolutePath }.stored.endsWith(".jpg"))
        assertTrue(trash.storedFile(b.id, b.items[0]).exists())
        // Restore just the photo: the others stay in the bin.
        val back = trash.restoreItem(b.id, b.items.first { it.original == photo.absolutePath }.stored)
        assertEquals(photo.absolutePath, back!!.absolutePath); assertTrue(photo.exists())
        assertEquals(2, trash.batches().single().items.size)
        // Delete the document for good; the folder remains restorable with its contents.
        assertTrue(trash.deleteItem(b.id, trash.batches().single().items.first { it.original == doc.absolutePath }.stored))
        assertFalse(doc.exists())
        val left = trash.batches().single().items.single()
        assertEquals(folder.absolutePath, left.original)
        assertNotNull(trash.restoreItem(b.id, left.stored))
        assertTrue(File(folder, "song.mp3").exists())
        assertTrue("batch folder removed once empty", trash.batches().isEmpty())
        assertNull(trash.restoreItem(b.id, "nope"))
    }

    @Test fun similarPhotoHashing() {
        val base = IntArray(72) { (it * 37) % 255 }
        val nearly = base.copyOf().also { it[5] = it[6] + 1 }            // one comparison flips
        val other = IntArray(72) { 255 - base[it] }
        val h = SimilarPhotos.dHash(base); val h2 = SimilarPhotos.dHash(nearly); val h3 = SimilarPhotos.dHash(other)
        assertTrue(SimilarPhotos.distance(h, h2) <= 2)
        assertTrue(SimilarPhotos.distance(h, h3) > 20)
        fun c(n: String) = Candidate(File(n), 10, 0)
        val groups = SimilarPhotos.group(listOf(c("a") to h, c("b") to h2, c("c") to h3))
        assertEquals(setOf("a", "b"), groups.map { it.file.name }.toSet())
        assertEquals(1, groups.map { it.setKey }.distinct().size)
    }
}
