package com.nova.files

import com.nova.files.core.ZipCreator
import com.nova.files.core.ZipExtractor
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ZipCreatorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tree(): File {
        val root = tmp.newFolder("Holiday Photos")
        File(root, "notes ü 日本.txt").writeText("hello ".repeat(5000))
        File(root, "sub/deeper").mkdirs(); File(root, "sub/deeper/a.txt").writeText("deep")
        File(root, "empty").mkdirs()
        File(root, "photo.jpg").writeBytes(ByteArray(200_000) { (it * 7).toByte() })
        return root
    }

    @Test fun zipsFoldersAndRoundTrips() = runBlocking {
        val root = tree()
        val r = ZipCreator.create(listOf(root), tmp.root, ZipCreator.defaultName(listOf(root)))
        assertEquals("Holiday Photos.zip", r.zip.name); assertEquals(3, r.files); assertEquals(0, r.skipped)
        ZipFile(r.zip, Charsets.UTF_8).use { z ->
            val names = z.entries().asSequence().map { it.name }.toSet()
            assertTrue(names.toString(), names.containsAll(listOf("Holiday Photos/notes ü 日本.txt", "Holiday Photos/sub/deeper/a.txt", "Holiday Photos/empty/", "Holiday Photos/photo.jpg")))
            // Text compresses; the JPEG is stored as-is (no wasted effort).
            val txt = z.getEntry("Holiday Photos/notes ü 日本.txt"); assertTrue(txt.compressedSize < txt.size / 5)
            val jpg = z.getEntry("Holiday Photos/photo.jpg"); assertTrue(jpg.compressedSize >= jpg.size)
        }
        // Nova's own Extract gets back exactly the same files.
        val out = tmp.newFolder("out")
        val x = ZipExtractor.extract(r.zip, out, intoNewFolder = false)
        assertEquals("deep", File(x.target, "Holiday Photos/sub/deeper/a.txt").readText())
        assertArrayEquals(File(root, "photo.jpg").readBytes(), File(x.target, "Holiday Photos/photo.jpg").readBytes())
        assertTrue(File(x.target, "Holiday Photos/empty").isDirectory)
        // The system unzip tool reads it too, if present.
        if (File("/usr/bin/unzip").exists()) {
            val p = ProcessBuilder("/usr/bin/unzip", "-tq", r.zip.path).redirectErrorStream(true).start()
            assertEquals(p.inputStream.bufferedReader().readText(), 0, p.waitFor())
        }
    }

    @Test fun severalItemsNamesAndSelfExclusion() = runBlocking {
        val dir = tmp.newFolder("Docs")
        val a = File(dir, "a.txt").apply { writeText("A") }; val b = File(dir, "sub").apply { mkdirs(); File(this, "a.txt").writeText("B") }
        File(dir, "Archive.zip").writeText("existing")
        val r = ZipCreator.create(listOf(a, b), dir, "Archive")
        assertEquals("Archive (1).zip", r.zip.name)                      // never overwrites
        assertEquals("Archive", ZipCreator.defaultName(listOf(a, b))); assertEquals("a", ZipCreator.defaultName(listOf(a)))
        // Zipping the whole folder into itself must not include the new zip.
        val self = ZipCreator.create(listOf(dir), dir, "self")
        ZipFile(self.zip).use { z -> assertTrue(z.entries().asSequence().none { it.name.endsWith("self.zip") }) }
        assertEquals("bad_name", ZipCreator.create(listOf(a), tmp.root, "bad/name").zip.nameWithoutExtension)
    }

    @Test fun cancelRemovesUnfinishedZip() = runBlocking {
        val big = tmp.newFolder("big"); repeat(40) { File(big, "f$it.bin").writeBytes(ByteArray(1_000_000) { b -> (b * 31 + it).toByte() }) }
        val job = launch(Dispatchers.IO) { ZipCreator.create(listOf(big), tmp.root, "big") { d, _ -> if (d > 3_000_000) Thread.sleep(50) } }
        delay(300); job.cancelAndJoin()
        assertFalse(File(tmp.root, "big.zip").exists())
    }
}
