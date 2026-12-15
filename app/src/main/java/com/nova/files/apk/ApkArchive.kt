package com.nova.files.apk

import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Pure helpers for APK files and split-APK sets (.apks / .xapk). No Android classes, so they are unit-tested. */
object ApkArchive {
    val apkExtensions = setOf("apk", "apks", "xapk", "apkm")

    fun isApkFile(f: File) = f.isFile && f.extension.lowercase() in apkExtensions

    /** A safe, readable backup file name: "Label_1.2.3(45).apk" or ".apks" for split sets. */
    fun backupName(label: String, versionName: String?, versionCode: Long, split: Boolean): String {
        val clean = label.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "app" }.take(80)
        val ver = (versionName ?: "").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}\\s]"), "_").take(40)
        return "${clean}_${ver}($versionCode).${if (split) "apks" else "apk"}"
    }

    /**
     * Writes a split-APK set as one .apks file (a ZIP holding base.apk and split_*.apk, the layout used by
     * common split installers). The APKs inside are stored unchanged. Written to a temp file, then renamed.
     */
    fun writeApks(out: File, base: File, splits: List<Pair<String, File>>, onBytes: (Long) -> Unit = {}) {
        val tmp = File(out.parentFile, ".${out.name}.part")
        ZipOutputStream(tmp.outputStream().buffered(256 * 1024)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)          // APKs are already compressed
            fun add(name: String, f: File) {
                zip.putNextEntry(ZipEntry(name).apply { time = f.lastModified() })
                f.inputStream().use { inp -> val buf = ByteArray(256 * 1024); while (true) { val n = inp.read(buf); if (n < 0) break; zip.write(buf, 0, n); onBytes(n.toLong()) } }
                zip.closeEntry()
            }
            add("base.apk", base)
            splits.forEach { (name, f) -> add("split_" + name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".apk", f) }
        }
        if (out.exists()) out.delete()
        if (!tmp.renameTo(out)) { tmp.delete(); throw java.io.IOException("Couldn't save ${out.name}") }
    }

    /** Copies a single APK unchanged (temp file + rename). */
    fun copyApk(src: File, out: File, onBytes: (Long) -> Unit = {}) {
        val tmp = File(out.parentFile, ".${out.name}.part")
        src.inputStream().use { inp -> tmp.outputStream().use { o -> val buf = ByteArray(256 * 1024); while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); onBytes(n.toLong()) } } }
        if (out.exists()) out.delete()
        if (!tmp.renameTo(out)) { tmp.delete(); throw java.io.IOException("Couldn't save ${out.name}") }
    }

    data class Contents(
        /** APK entries inside a set, base first. Empty for a plain .apk. */
        val apkEntries: List<String>,
        /** Native code ABIs the package ships (from lib/<abi>/ or config.<abi> splits). Empty = no native code. */
        val abis: Set<String>,
        val hasObb: Boolean,
        val encrypted: Boolean = false,
    ) { val isSet get() = apkEntries.isNotEmpty() }

    private val knownAbis = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86", "mips", "mips64", "riscv64")
    /** Canonical ABI name: split names use underscores ("arm64_v8a"), Android uses "arm64-v8a" but keeps "x86_64". */
    fun normaliseAbi(s: String): String {
        val l = s.lowercase(); val key = l.replace('_', '-')
        return knownAbis.firstOrNull { it.replace('_', '-') == key } ?: l
    }
    private fun abiOfSplit(entry: String): String? {
        val n = entry.substringAfterLast('/').removeSuffix(".apk").lowercase()
        val tail = n.substringAfterLast("config.", "").takeIf { n.contains("config.") } ?: return null
        return knownAbis.firstOrNull { it.replace('_', '-') == tail.replace('_', '-') }
    }

    fun inspect(f: File): Contents {
        if (f.extension.lowercase() == "apkm") return Contents(emptyList(), emptySet(), false, encrypted = true)
        ZipFile(f).use { z ->
            val names = z.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            val apks = names.filter { it.lowercase().endsWith(".apk") }
            return if (f.extension.lowercase() == "apk" || apks.isEmpty()) {
                Contents(emptyList(), names.filter { it.startsWith("lib/") }.mapNotNull { it.split('/').getOrNull(1) }.map(::normaliseAbi).toSet(), false)
            } else {
                val base = apks.firstOrNull { it.substringAfterLast('/').equals("base.apk", true) }
                    ?: apks.firstOrNull { e -> val n = e.substringAfterLast('/'); !n.startsWith("split_") && !n.startsWith("config.") && abiOfSplit(e) == null }
                    ?: apks.first()
                Contents(listOf(base) + apks.filter { it != base }, apks.mapNotNull(::abiOfSplit).toSet(), names.any { it.lowercase().endsWith(".obb") })
            }
        }
    }

    /**
     * Picks the APKs of a set to install on a device supporting [supportedAbis]: the base, every
     * non-ABI split, and only the ABI splits this device can run (the best one if several fit).
     */
    fun selectForInstall(c: Contents, supportedAbis: List<String>): List<String> {
        val sup = supportedAbis.map(::normaliseAbi)
        val abiSplits = c.apkEntries.drop(1).filter { abiOfSplit(it) != null }
        val best = sup.firstOrNull { a -> abiSplits.any { abiOfSplit(it) == a } }
        return c.apkEntries.filter { e -> val a = abiOfSplit(e); a == null || e == c.apkEntries.first() || a == best }
    }

    /** True if the package has no native code, or ships code for at least one of [supportedAbis]. */
    fun abiCompatible(abis: Set<String>, supportedAbis: List<String>): Boolean =
        abis.isEmpty() || supportedAbis.map(::normaliseAbi).any { it in abis }

    enum class Relation { NOT_INSTALLED, NEWER, SAME, OLDER }
    fun relation(installedCode: Long?, fileCode: Long) = when {
        installedCode == null -> Relation.NOT_INSTALLED
        fileCode > installedCode -> Relation.NEWER
        fileCode == installedCode -> Relation.SAME
        else -> Relation.OLDER
    }
}
