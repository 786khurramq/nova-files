package com.nova.files

import com.nova.files.apk.ApkArchive
import com.nova.files.apk.ApkArchive.Relation
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class ApkArchiveTest {
    private val dir = Files.createTempDirectory("apk").toFile()
    private fun blob(name: String, size: Int, seed: Int) = File(dir, name).apply { writeBytes(Random(seed).nextBytes(size)) }
    private fun zip(name: String, vararg entries: Pair<String, ByteArray>) = File(dir, name).apply {
        ZipOutputStream(outputStream()).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }

    @Test fun splitBackupKeepsEveryPartUnchanged() {
        val base = blob("base-src.apk", 300_000, 1)
        val abi = blob("cfg1.apk", 120_000, 2); val dpi = blob("cfg2.apk", 5_000, 3)
        val out = File(dir, ApkArchive.backupName("My App: Pro", "2.1 beta", 42, split = true))
        assertEquals("My App_ Pro_2.1_beta(42).apks", out.name)
        var bytes = 0L
        ApkArchive.writeApks(out, base, listOf("config.arm64_v8a" to abi, "config.xxhdpi" to dpi)) { bytes += it }
        assertEquals(base.length() + abi.length() + dpi.length(), bytes)
        assertFalse("no temp file left", File(dir, ".${out.name}.part").exists())
        ZipFile(out).use { z ->
            assertArrayEquals(base.readBytes(), z.getInputStream(z.getEntry("base.apk")).readBytes())
            assertArrayEquals(abi.readBytes(), z.getInputStream(z.getEntry("split_config.arm64_v8a.apk")).readBytes())
            assertArrayEquals(dpi.readBytes(), z.getInputStream(z.getEntry("split_config.xxhdpi.apk")).readBytes())
        }
        val c = ApkArchive.inspect(out)
        assertEquals("base.apk", c.apkEntries.first()); assertEquals(3, c.apkEntries.size)
        assertEquals(setOf("arm64-v8a"), c.abis)
        // Single APK copy is byte-identical.
        val single = File(dir, "single.apk"); ApkArchive.copyApk(base, single)
        assertArrayEquals(base.readBytes(), single.readBytes())
    }

    @Test fun xapkInstallPicksBaseAndOnlyMatchingProcessor() {
        val x = zip("game.xapk",
            "manifest.json" to "{}".toByteArray(), "icon.png" to ByteArray(10),
            "com.game.apk" to ByteArray(100), "config.arm64_v8a.apk" to ByteArray(50), "config.armeabi_v7a.apk" to ByteArray(50),
            "config.x86_64.apk" to ByteArray(50), "config.en.apk" to ByteArray(20), "Android/obb/com.game/main.1.com.game.obb" to ByteArray(30))
        val c = ApkArchive.inspect(x)
        assertEquals("com.game.apk", c.apkEntries.first())
        assertTrue(c.hasObb)
        assertEquals(setOf("arm64-v8a", "armeabi-v7a", "x86_64"), c.abis)
        // A 64-bit ARM phone (S24 Ultra, Shield, MINIX) gets base + arm64 + language; other processors left out.
        assertEquals(listOf("com.game.apk", "config.arm64_v8a.apk", "config.en.apk"),
            ApkArchive.selectForInstall(c, listOf("arm64-v8a", "armeabi-v7a", "armeabi")))
        // A 32-bit-only device falls back to armeabi-v7a.
        assertEquals(listOf("com.game.apk", "config.armeabi_v7a.apk", "config.en.apk"), ApkArchive.selectForInstall(c, listOf("armeabi-v7a", "armeabi")))
    }

    @Test fun plainApkProcessorCheckAndRelations() {
        val apk = zip("app.apk", "AndroidManifest.xml" to ByteArray(5), "classes.dex" to ByteArray(5), "lib/x86_64/libgame.so" to ByteArray(5))
        val c = ApkArchive.inspect(apk)
        assertFalse(c.isSet); assertEquals(setOf("x86_64"), c.abis)
        assertFalse(ApkArchive.abiCompatible(c.abis, listOf("arm64-v8a", "armeabi-v7a")))
        assertTrue(ApkArchive.abiCompatible(emptySet(), listOf("arm64-v8a")))      // no native code runs anywhere
        assertTrue(ApkArchive.inspect(File(dir, "x.apkm").apply { writeBytes(ByteArray(10)) }).encrypted)
        assertEquals(Relation.NOT_INSTALLED, ApkArchive.relation(null, 5))
        assertEquals(Relation.NEWER, ApkArchive.relation(4, 5))
        assertEquals(Relation.SAME, ApkArchive.relation(5, 5))
        assertEquals(Relation.OLDER, ApkArchive.relation(6, 5))
        assertTrue(ApkArchive.isApkFile(apk)); assertFalse(ApkArchive.isApkFile(File(dir, "notes.txt").apply { writeText("x") }))
        // Damaged file is reported, not crashed on.
        assertTrue(runCatching { ApkArchive.inspect(File(dir, "bad.apks").apply { writeText("not a zip") }) }.isFailure)
    }
}
