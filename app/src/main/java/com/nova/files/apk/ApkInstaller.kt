package com.nova.files.apk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

/**
 * Installs APKs and split sets through Android's PackageInstaller. Android always shows its own
 * confirmation screen; Nova Files never installs anything silently or without the user starting it.
 */
class ApkInstaller(private val ctx: Context) {
    data class Result(val ok: Boolean, val label: String, val message: String)

    fun canInstall(): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** The screen where the user allows Nova Files to install apps. */
    fun permissionIntent(): Intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Starts installing; the outcome arrives on [results] once Android (and the user) finish. */
    suspend fun install(info: ApkFileInfo): Unit = withContext(Dispatchers.IO) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        info.pkg?.let { params.setAppPackageName(it) }
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { s ->
                if (info.contents.isSet) {
                    ZipFile(info.file).use { z ->
                        ApkArchive.selectForInstall(info.contents, Build.SUPPORTED_ABIS.toList()).forEachIndexed { i, name ->
                            val e = z.getEntry(name)
                            s.openWrite("$i-" + name.substringAfterLast('/'), 0, e.size).use { o -> z.getInputStream(e).use { it.copyTo(o, 256 * 1024) }; s.fsync(o) }
                        }
                    }
                } else {
                    s.openWrite("base.apk", 0, info.file.length()).use { o -> info.file.inputStream().use { it.copyTo(o, 256 * 1024) }; s.fsync(o) }
                }
                labels[id] = info.label
                val intent = Intent(ctx, InstallResultReceiver::class.java).setPackage(ctx.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { pi.abandonSession(id) }
            throw e
        }
    }

    companion object {
        private val _results = MutableSharedFlow<Result>(extraBufferCapacity = 8)
        val results: SharedFlow<Result> = _results
        internal val labels = java.util.concurrent.ConcurrentHashMap<Int, String>()
        internal fun emit(r: Result) { _results.tryEmit(r) }

        /** Plain-language explanation of PackageInstaller status codes. */
        fun explain(status: Int, msg: String?): String = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Installed"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation cancelled"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked by the device (some TV boxes and work profiles block app installs)"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Conflicts with the installed app – usually a different signing key or a downgrade. Uninstall the existing app first if you're sure."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Not compatible with this device (Android version or processor type)"
            PackageInstaller.STATUS_FAILURE_INVALID -> "The APK is invalid or incomplete"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage to install"
            else -> "Installation failed" + (msg?.takeIf { it.isNotBlank() }?.let { " – $it" } ?: "")
        }
    }
}

/** Receives PackageInstaller results; asks the user to confirm when Android requires it. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
            confirm?.let { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            return
        }
        val label = ApkInstaller.labels.remove(id) ?: "App"
        ApkInstaller.emit(ApkInstaller.Result(status == PackageInstaller.STATUS_SUCCESS, label,
            ApkInstaller.explain(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))))
    }
}
