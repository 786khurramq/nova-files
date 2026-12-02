package com.nova.files

import com.nova.files.core.ZipExtractor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipExtractorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zipBytes(entries: List<Pair<String, String?>>, cs: Charset = Charsets.UTF_8): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo, cs).use { z -> entries.forEach { (n, body) -> z.putNextEntry(ZipEntry(n)); body?.let { z.write(it.toByteArray()) }; z.closeEntry() } }
        return bo.toByteArray()
    }
    private fun zipFile(name: String, entries: List<Pair<String, String?>>, cs: Charset = Charsets.UTF_8) =
        File(tmp.root, name).apply { writeBytes(zipBytes(entries, cs)) }

    @Test fun extractsIntoNewFolderAndNeverMerges() = runBlocking {
        val z = zipFile("Photos 2024.zip", listOf("a.txt" to "A", "sub/" to null, "sub/deep/b.txt" to "B", "empty/" to null))
        val r = ZipExtractor.extract(z, tmp.root, intoNewFolder = true)
        assertEquals("Photos 2024", r.target.name); assertEquals(2, r.files); assertEquals(0, r.skipped)
        assertEquals("A", File(r.target, "a.txt").readText()); assertEquals("B", File(r.target, "sub/deep/b.txt").readText())
        assertTrue(File(r.target, "empty").isDirectory)
        val again = ZipExtractor.extract(z, tmp.root, intoNewFolder = true)
        assertEquals("Photos 2024 (1)", again.target.name)
        assertEquals("A", File(r.target, "a.txt").readText())
    }

    @Test fun extractHereKeepsExistingFiles() = runBlocking {
        val dest = tmp.newFolder("dest"); File(dest, "a.txt").writeText("ORIGINAL")
        val z = zipFile("x.zip", listOf("a.txt" to "NEW"))
        val r = ZipExtractor.extract(z, dest, intoNewFolder = false)
        assertEquals(dest, r.target)
        assertEquals("ORIGINAL", File(dest, "a.txt").readText()); assertEquals("NEW", File(dest, "a (1).txt").readText())
    }

    @Test fun skipsEntriesThatEscapeTheFolder() = runBlocking {
        val z = zipFile("evil.zip", listOf("../evil.txt" to "x", "/abs.txt" to "x", "C:/win.txt" to "x", "ok/../../up.txt" to "x", "fine.txt" to "ok"))
        val r = ZipExtractor.extract(z, tmp.root, intoNewFolder = true)
        assertEquals(1, r.files); assertEquals(4, r.skipped)
        assertFalse(File(tmp.root, "evil.txt").exists()); assertFalse(File(tmp.root, "up.txt").exists())
        assertEquals(setOf("fine.txt"), r.target.list()!!.toSet())
        assertNull(ZipExtractor.safeSegments("a/../../b")); assertEquals(listOf("a", "b_c"), ZipExtractor.safeSegments("./a\\b:c"))
    }

    @Test fun readsOldDosEncodedNames() = runBlocking {
        val z = zipFile("dos.zip", listOf("Café.txt" to "x"), Charset.forName("IBM437"))
        val r = ZipExtractor.extract(z, tmp.root, intoNewFolder = true)
        assertTrue(r.target.list()!!.toList().toString(), File(r.target, "Café.txt").exists())
    }

    @Test fun damagedZipLeavesNothingBehind() = runBlocking {
        val bad = File(tmp.root, "bad.zip").apply { writeText("not a zip at all") }
        val e = runCatching { ZipExtractor.extract(bad, tmp.root, intoNewFolder = true) }.exceptionOrNull()
        assertTrue("$e", e is ZipExtractor.ZipError)
        assertFalse(File(tmp.root, "bad").exists())
        // A stream that breaks part-way: the new folder is removed again.
        val rnd = java.util.Random(7)
        fun noise() = (1..20000).map { "0123456789abcdefghijklmnopqrstuvwxyz"[rnd.nextInt(36)] }.joinToString("")
        val good = zipBytes(listOf("one.txt" to noise(), "two.txt" to noise()))
        val cut = good.copyOf(good.size / 2 + 40)
        val e2 = runCatching { ZipExtractor.extract({ cut.inputStream() }, "cut.zip", cut.size.toLong(), tmp.root) }.exceptionOrNull()
        assertNotNull(e2); assertFalse(File(tmp.root, "cut").exists())
    }

    @Test fun extractsFromStream() = runBlocking {
        val bytes = zipBytes(listOf("docs/readme.md" to "hello"))
        var progress = 0L
        val r = ZipExtractor.extract({ bytes.inputStream() }, "Shared.zip", bytes.size.toLong(), tmp.root) { d, _ -> progress = d }
        assertEquals("Shared", r.target.name); assertEquals("hello", File(r.target, "docs/readme.md").readText())
        assertTrue(progress >= 0)
    }

    @Test fun naming() {
        val d = tmp.newFolder("n"); File(d, "a.txt").writeText(""); File(d, "a (1).txt").writeText(""); File(d, "Pics").mkdir()
        assertEquals("a (2).txt", ZipExtractor.uniqueChild(d, "a.txt", false).name)
        assertEquals("Pics (1)", ZipExtractor.uniqueChild(d, "Pics", true).name)
        assertEquals("archive.tar", ZipExtractor.folderNameFor("archive.tar.zip"))
        assertEquals("noext", ZipExtractor.folderNameFor("noext"))
    }
}
