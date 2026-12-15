package com.nova.files.apk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

data class InstalledApp(
    val pkg: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    val size: Long,
    val system: Boolean,
    val updated: Long,
    val base: File,
    val splits: List<Pair<String, File>>,
) { val isSplit get() = splits.isNotEmpty() }

/** What an APK file (or split set) contains, compared with this device. */
data class ApkFileInfo(
    val file: File,
    val pkg: String?,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    val minSdk: Int?,
    val size: Long,
    val contents: ApkArchive.Contents,
    val relation: ApkArchive.Relation,
    val installedVersion: String?,
    /** null = unknown; false = signed by someone else than the installed app (Android will refuse to update). */
    val sameSigner: Boolean?,
    val problem: String?,
) {
    val warnings: List<String> get() = buildList {
        if (minSdk != null && minSdk > Build.VERSION.SDK_INT) add("Needs Android API $minSdk – this device has ${Build.VERSION.SDK_INT}.")
        if (!ApkArchive.abiCompatible(contents.abis, Build.SUPPORTED_ABIS.toList()))
            add("Built for ${contents.abis.joinToString()} only – this device runs ${Build.SUPPORTED_ABIS.joinToString()}.")
        if (sameSigner == false) add("Signed by a different developer key than the installed app – Android won't update it; the installed app would have to be uninstalled first (its data is lost).")
        if (relation == ApkArchive.Relation.OLDER) add("Older than the installed version ($installedVersion) – Android normally refuses downgrades.")
        if (contents.hasObb) add("Contains extra game data (OBB). Nova Files installs the app; Android doesn't let apps place OBB data, so copy it manually if the game asks.")
    }
    val installable get() = problem == null && !contents.encrypted
}

/** Installed apps, backups and APK file inspection. Reading only – installation is in [ApkInstaller]. */
class ApkManager(private val ctx: Context) {
    private val pm = ctx.packageManager
    private val icons = LruCache<String, Bitmap>(300)

    suspend fun installed(): List<InstalledApp> = withContext(Dispatchers.IO) {
        pm.getInstalledPackages(0).mapNotNull { p -> runCatching { toApp(p) }.getOrNull() }
    }

    private fun toApp(p: PackageInfo): InstalledApp? {
        val ai = p.applicationInfo ?: return null
        val base = File(ai.sourceDir ?: return null)
        val names = ai.splitNames?.toList().orEmpty()
        val splits = ai.splitSourceDirs?.mapIndexed { i, d -> (names.getOrNull(i) ?: "split$i") to File(d) }.orEmpty()
        return InstalledApp(p.packageName, ai.loadLabel(pm).toString(), p.versionName, versionCode(p),
            base.length() + splits.sumOf { it.second.length() },
            (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 && (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0,
            p.lastUpdateTime, base, splits)
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    fun installedInfo(pkg: String): PackageInfo? = runCatching {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 28) pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES) else pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
    }.getOrNull()

    fun icon(pkg: String): Bitmap? = icons.get(pkg) ?: runCatching { pm.getApplicationIcon(pkg).toBitmap() }.getOrNull()?.also { icons.put(pkg, it) }

    /** Default backup folder: "Nova Files/APK Backups" on the chosen drive (internal storage if none). */
    fun backupDir(volumeRoot: File?): File = File(volumeRoot ?: Environment.getExternalStorageDirectory(), "Nova Files/APK Backups")

    /** Exports an installed app exactly as installed: a single .apk, or an .apks set with every split. */
    suspend fun backup(app: InstalledApp, dir: File, onBytes: (Long) -> Unit = {}): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) throw java.io.IOException("Can't write to ${dir.path}")
        val out = File(dir, ApkArchive.backupName(app.label, app.versionName, app.versionCode, app.isSplit))
        if (!app.base.canRead()) throw java.io.IOException("Android doesn't allow reading ${app.label}'s installation files")
        if (app.isSplit) ApkArchive.writeApks(out, app.base, app.splits, onBytes) else ApkArchive.copyApk(app.base, out, onBytes)
        out
    }

    /** APK files in the given folders (not recursive beyond [depth]). */
    suspend fun findApkFiles(dirs: List<File>, depth: Int = 3): List<File> = withContext(Dispatchers.IO) {
        dirs.filter { it.isDirectory }.flatMap { d -> d.walkTopDown().maxDepth(depth).onEnter { !it.name.startsWith(".") }.filter { ApkArchive.isApkFile(it) && !it.name.startsWith(".") }.toList() }
            .distinctBy { it.absolutePath }
    }

    /** Reads an APK or split set and compares it with what is installed. */
    suspend fun inspect(f: File): ApkFileInfo = withContext(Dispatchers.IO) {
        val contents = runCatching { ApkArchive.inspect(f) }.getOrElse {
            return@withContext ApkFileInfo(f, null, f.nameWithoutExtension, null, 0, null, f.length(), ApkArchive.Contents(emptyList(), emptySet(), false),
                ApkArchive.Relation.NOT_INSTALLED, null, null, "Not a valid APK file (damaged or incomplete)")
        }
        if (contents.encrypted) return@withContext ApkFileInfo(f, null, f.nameWithoutExtension, null, 0, null, f.length(), contents,
            ApkArchive.Relation.NOT_INSTALLED, null, null, ".apkm files are encrypted by APKMirror and need their own installer")
        var tmp: File? = null
        try {
            val apkPath = if (contents.isSet) {
                tmp = File(ctx.cacheDir, "apk-inspect-${System.nanoTime()}.apk")
                ZipFile(f).use { z -> z.getInputStream(z.getEntry(contents.apkEntries.first())).use { i -> tmp!!.outputStream().use { i.copyTo(it) } } }
                tmp!!.path
            } else f.path
            @Suppress("DEPRECATION")
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val p = pm.getPackageArchiveInfo(apkPath, flags)
                ?: return@withContext ApkFileInfo(f, null, f.nameWithoutExtension, null, 0, null, f.length(), contents,
                    ApkArchive.Relation.NOT_INSTALLED, null, null, "Android couldn't read this APK (damaged, or made for a newer Android)")
            val ai = p.applicationInfo
            ai?.sourceDir = apkPath; ai?.publicSourceDir = apkPath
            val label = runCatching { ai?.loadLabel(pm)?.toString() }.getOrNull() ?: p.packageName
            if (ai != null) runCatching { ai.loadIcon(pm).toBitmap() }.getOrNull()?.let { icons.put("file:" + f.absolutePath, it) }
            val inst = installedInfo(p.packageName)
            val sameSigner = inst?.let { signers(it) }?.takeIf { it.isNotEmpty() }?.let { a -> signers(p).takeIf { it.isNotEmpty() }?.let { b -> a.intersect(b).isNotEmpty() } }
            ApkFileInfo(f, p.packageName, label, p.versionName, versionCode(p), ai?.minSdkVersion, f.length(), contents,
                ApkArchive.relation(inst?.let { versionCode(it) }, versionCode(p)), inst?.versionName, sameSigner, null)
        } finally { tmp?.delete() }
    }

    fun fileIcon(f: File): Bitmap? = icons.get("file:" + f.absolutePath)

    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } else p.signatures
        return sigs.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    private fun Drawable.toBitmap(): Bitmap {
        if (this is BitmapDrawable && bitmap != null) return Bitmap.createScaledBitmap(bitmap, 96, 96, true)
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); setBounds(0, 0, 96, 96); draw(c); return b
    }
}
