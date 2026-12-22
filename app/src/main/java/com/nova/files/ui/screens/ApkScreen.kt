package com.nova.files.ui.screens

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.nova.files.AppContainer
import com.nova.files.apk.ApkArchive
import com.nova.files.apk.ApkFileInfo
import com.nova.files.apk.ApkInstaller
import com.nova.files.apk.InstalledApp
import com.nova.files.core.StorageVolumeInfo
import com.nova.files.core.fmtSize
import com.nova.files.transfer.protocol.FileSendItem
import com.nova.files.ui.AppState
import com.nova.files.ui.PendingSend
import com.nova.files.ui.components.*
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

private enum class AppSort(val label: String) { NAME("Name"), SIZE("Size"), UPDATED("Updated") }

/** APK backup, extraction and installer. Installs always go through Android's own confirmation. */
@Composable
fun ApkScreen(c: AppContainer, state: AppState, activity: Activity) {
    val scope = rememberCoroutineScope()
    val prefs = remember { activity.getSharedPreferences("nova_apk", 0) }
    var tab by remember { mutableStateOf("apps") }
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var files by remember { mutableStateOf<List<ApkFileInfo>?>(null) }
    var showSystem by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(AppSort.NAME) }
    var query by remember { mutableStateOf(TextFieldValue("")) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var volumes by remember { mutableStateOf<List<StorageVolumeInfo>>(emptyList()) }
    var destPath by remember { mutableStateOf(prefs.getString("dest", null)) }
    var busy by remember { mutableStateOf<String?>(null) }
    var openApp by remember { mutableStateOf<InstalledApp?>(null) }
    var openFile by remember { mutableStateOf<ApkFileInfo?>(null) }
    var upload by remember { mutableStateOf<List<File>?>(null) }
    var deleting by remember { mutableStateOf<ApkFileInfo?>(null) }
    var fileFilter by remember { mutableStateOf("all") }   // all | backups | other | orphan
    var access by remember { mutableStateOf(c.files.hasAllFilesAccess()) }

    val dest = volumes.firstOrNull { it.path.absolutePath == destPath } ?: volumes.firstOrNull()
    val backupDir = c.apks.backupDir(dest?.path)

    suspend fun reloadApps() { apps = c.apks.installed() }
    suspend fun reloadFiles() {
        val dirs = listOf(backupDir, File(android.os.Environment.getExternalStorageDirectory(), "Download"), c.transfers.receiveRoot())
        files = c.apks.findApkFiles(dirs).map { c.apks.inspect(it) }.sortedWith(compareBy({ it.label.lowercase() }, { -it.versionCode }))
    }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        access = c.files.hasAllFilesAccess()
        scope.launch { volumes = c.files.volumes(); reloadApps(); reloadFiles() }
    }
    LaunchedEffect(Unit) {
        ApkInstaller.results.collect { r ->
            c.transfers.toast(if (r.ok) "${r.label} installed" else "${r.label}: ${r.message}")
            reloadApps(); reloadFiles()
        }
    }

    /** Backs up apps (reusing an existing backup of the same version), returning the files. */
    suspend fun backupAll(list: List<InstalledApp>): List<File> {
        val out = ArrayList<File>(); var failed = 0
        list.forEachIndexed { i, a ->
            busy = "Backing up ${a.label} (${i + 1} of ${list.size})…"
            val existing = File(backupDir, ApkArchive.backupName(a.label, a.versionName, a.versionCode, a.isSplit))
            if (existing.isFile && existing.length() > 0) out += existing
            else runCatching { c.apks.backup(a, backupDir) }.onSuccess { out += it }.onFailure { failed++; c.transfers.toast("${a.label}: ${it.message}") }
        }
        busy = null
        reloadFiles()
        if (failed == 0) c.transfers.toast("Saved ${out.size} backup${if (out.size == 1) "" else "s"} to ${backupDir.path.substringAfter("/0/")}")
        return out
    }
    fun share(fs: List<File>) { if (fs.isNotEmpty()) c.files.share(fs)?.let { c.transfers.toast(it) } }
    fun send(fs: List<File>) { if (fs.isNotEmpty()) state.pendingSend = PendingSend(FileSendItem.expand(fs), fs.map { it.path }, if (fs.size == 1) fs[0].name else "${fs.size} APK backups") }

    val backedUp = remember(files) { files.orEmpty().filter { it.file.absolutePath.startsWith(backupDir.absolutePath) && it.pkg != null }.groupBy { it.pkg!! }.mapValues { e -> e.value.maxOf { it.versionCode } } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { SectionTitle("APK manager") }
        if (!access) item {
            NovaCard(accent = Spectrum.Downloads, onClick = { c.files.requestAllFilesAccess(activity) }) {
                Text("Storage access needed", style = MaterialTheme.typography.titleSmall)
                Muted("All files access lets Nova Files save backups and find APK files. Tap to grant.", maxLines = 3)
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NovaButton("Installed apps", Icons.Rounded.Apps, primary = tab == "apps", color = Spectrum.Apps) { tab = "apps" }
                NovaButton("Backups & APK files", Icons.Rounded.Inventory2, primary = tab == "files", color = Spectrum.Apps) { tab = "files" }
            }
        }
        busy?.let { b -> item { NovaCard(accent = Spectrum.Apps) { Text(b, style = MaterialTheme.typography.titleSmall); Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Apps) } } }

        if (tab == "apps") {
            item {
                if (volumes.size > 1) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Muted("Save backups to:", maxLines = 1)
                        volumes.forEach { v ->
                            NovaButton(v.label, if (v.removable) Icons.Rounded.Usb else Icons.Rounded.PhoneAndroid, primary = v == dest, color = Spectrum.Apps) {
                                destPath = v.path.absolutePath; prefs.edit().putString("dest", destPath).apply(); scope.launch { reloadFiles() }
                            }
                        }
                    }
                } else Muted("Backups are saved to ${backupDir.path.substringAfter("/0/")}", maxLines = 2)
            }
            item {
                OutlinedTextField(query, { query = it }, label = { Text("Search apps") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, null) }, modifier = Modifier.fillMaxWidth().dpadEscape { query })
            }
            item {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppSort.entries.forEach { s -> NovaButton(s.label, null, primary = sort == s, color = Spectrum.Apps) { sort = s } }
                    NovaButton(if (showSystem) "System apps shown" else "Show system apps", Icons.Rounded.Settings, primary = showSystem, color = Spectrum.Apps) { showSystem = !showSystem }
                }
            }
            val list = apps
            if (list == null) item { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Apps) }
            else {
                val q = query.text.trim().lowercase()
                val shown = list.filter { (showSystem || !it.system) && (q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.contains(q)) }.let { l ->
                    when (sort) { AppSort.NAME -> l.sortedBy { it.label.lowercase() }; AppSort.SIZE -> l.sortedByDescending { it.size }; AppSort.UPDATED -> l.sortedByDescending { it.updated } }
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Muted("${shown.size} apps" + if (selected.isNotEmpty()) " · ${selected.size} selected" else " · long-press or tick to select several", Modifier.weight(1f), 2)
                        if (selected.isNotEmpty()) NovaIconButton(Icons.Rounded.Close, "Clear selection") { selected = emptySet() }
                    }
                }
                if (selected.isNotEmpty()) item {
                    val sel = list.filter { it.pkg in selected }
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NovaButton("Back up ${sel.size}", Icons.Rounded.Backup, primary = true, color = Spectrum.Apps, enabled = busy == null) { scope.launch { backupAll(sel); selected = emptySet() } }
                        NovaButton("Share", Icons.Rounded.Share, enabled = busy == null) { scope.launch { share(backupAll(sel)); selected = emptySet() } }
                        NovaButton("Send to device", Icons.Rounded.Send, enabled = busy == null) { scope.launch { send(backupAll(sel)); selected = emptySet() } }
                        NovaButton("Upload to cloud", Icons.Rounded.CloudUpload, enabled = busy == null) { scope.launch { upload = backupAll(sel); selected = emptySet() } }
                        NovaButton("Select all shown", Icons.Rounded.DoneAll) { selected = selected + shown.map { it.pkg } }
                    }
                }
                items(shown, key = { it.pkg }) { a ->
                    val isSel = a.pkg in selected
                    NovaCard(Modifier.fillMaxWidth(), onClick = { if (selected.isNotEmpty()) selected = if (isSel) selected - a.pkg else selected + a.pkg else openApp = a },
                        onLongClick = { selected = if (isSel) selected - a.pkg else selected + a.pkg }, selected = isSel, padding = PaddingValues(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AppIcon(c.apks.icon(a.pkg), 44.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(a.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                Muted("${a.versionName ?: "?"} · ${fmtSize(a.size)}" + if (a.isSplit) " · ${a.splits.size + 1} parts" else "", maxLines = 1)
                                Muted(a.pkg, maxLines = 1)
                            }
                            val b = backedUp[a.pkg]
                            when {
                                b == null -> {}
                                b >= a.versionCode -> Pill("Backed up", Spectrum.Success)
                                else -> Pill("Older backup", Spectrum.Downloads)
                            }
                            NovaIconButton(if (isSel) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, if (isSel) "Unselect" else "Select",
                                tint = if (isSel) Spectrum.Apps else Nova.colors.muted) { selected = if (isSel) selected - a.pkg else selected + a.pkg }
                        }
                    }
                }
            }
        } else {
            item {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "All", "backups" to "My backups", "other" to "Downloads & received", "orphan" to "Not installed").forEach { (k, l) ->
                        NovaButton(l, null, primary = fileFilter == k, color = Spectrum.Apps) { fileFilter = k }
                    }
                    NovaButton("Refresh", Icons.Rounded.Refresh) { scope.launch { files = null; reloadFiles() } }
                }
            }
            item { Muted("Looks in ${backupDir.path.substringAfter("/0/")}, Download and Nova Files' received folder. To install any other APK, open it from Files.", maxLines = 3) }
            val list = files
            if (list == null) item { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Apps) }
            else {
                val shown = list.filter { f ->
                    when (fileFilter) {
                        "backups" -> f.file.absolutePath.startsWith(backupDir.absolutePath)
                        "other" -> !f.file.absolutePath.startsWith(backupDir.absolutePath)
                        "orphan" -> f.relation == ApkArchive.Relation.NOT_INSTALLED && f.pkg != null
                        else -> true
                    }
                }
                if (shown.isEmpty()) item { EmptyState(Icons.Rounded.Android, "No APK files here", "Back up an app from Installed apps, or receive APKs from another device.") }
                items(shown, key = { it.file.absolutePath }) { f -> ApkFileRow(c, f) { openFile = f } }
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }

    openApp?.let { a ->
        AppDialog(c, a, backedUp[a.pkg], busy == null, onDismiss = { openApp = null },
            onBackup = { openApp = null; scope.launch { backupAll(listOf(a)) } },
            onShare = { openApp = null; scope.launch { share(backupAll(listOf(a))) } },
            onSend = { openApp = null; scope.launch { send(backupAll(listOf(a))) } },
            onUpload = { openApp = null; scope.launch { upload = backupAll(listOf(a)) } },
            onInfo = { openApp = null; runCatching { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.pkg}"))) } })
    }
    openFile?.let { f ->
        FileDialog(c, f, onDismiss = { openFile = null },
            onInstall = {
                openFile = null
                if (!c.installer.canInstall()) { c.transfers.toast("Allow Nova Files to install apps, then come back and tap Install again"); runCatching { activity.startActivity(c.installer.permissionIntent()) } }
                else scope.launch {
                    c.transfers.toast("Preparing ${f.label}… Android will ask you to confirm")
                    runCatching { c.installer.install(f) }.onFailure { c.transfers.toast("${f.label}: couldn't start installing – ${it.message}") }
                }
            },
            onShare = { openFile = null; share(listOf(f.file)) },
            onSend = { openFile = null; send(listOf(f.file)) },
            onUpload = { openFile = null; upload = listOf(f.file) },
            onDelete = { openFile = null; deleting = f })
    }
    deleting?.let { f ->
        ConfirmDialog("Delete ${f.file.name}?", "The APK file goes to the Recycle bin, where you can restore it. Installed apps are not affected.", "Delete", { deleting = null }) {
            deleting = null
            scope.launch {
                c.files.recycle(listOf(f.file)).onSuccess { r ->
                    c.transfers.toast(if (r.moved > 0) "Moved ${f.file.name} to the Recycle bin" else "Couldn't move ${f.file.name} to the Recycle bin – delete it from Files instead")
                }
                reloadFiles()
            }
        }
    }
    upload?.let { fs -> if (fs.isEmpty()) upload = null else com.nova.files.cloudui.UploadToCloudDialog(c, state, fs) { upload = null } }
}

@Composable
private fun AppIcon(bmp: android.graphics.Bitmap?, size: Dp) {
    if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.size(size).clip(RoundedCornerShape(12.dp)))
    else CategoryBadge(Icons.Rounded.Android, Spectrum.Apps, size)
}

@Composable
private fun ApkFileRow(c: AppContainer, f: ApkFileInfo, onOpen: () -> Unit) {
    NovaCard(Modifier.fillMaxWidth(), onClick = onOpen, padding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(c.apks.fileIcon(f.file) ?: f.pkg?.let { c.apks.icon(it) }, 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(f.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Muted(listOfNotNull(f.versionName, fmtSize(f.size), if (f.contents.isSet) "split set" else null).joinToString(" · "), maxLines = 1)
                Muted(f.file.parentFile?.name + "/" + f.file.name, maxLines = 1)
            }
            RelationPill(f)
        }
    }
}

@Composable
private fun RelationPill(f: ApkFileInfo) = when {
    !f.installable -> Pill("Can't install", Spectrum.Danger)
    f.warnings.any { it.startsWith("Needs Android") || it.startsWith("Built for") } -> Pill("Incompatible", Spectrum.Danger)
    f.relation == ApkArchive.Relation.NOT_INSTALLED -> Pill("Not installed", Spectrum.Documents)
    f.relation == ApkArchive.Relation.NEWER -> Pill("Update", Spectrum.Success)
    f.relation == ApkArchive.Relation.SAME -> Pill("Installed", Nova.colors.muted)
    else -> Pill("Older", Spectrum.Downloads)
}

@Composable
private fun SheetDialog(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
private fun AppDialog(c: AppContainer, a: InstalledApp, backedUpCode: Long?, enabled: Boolean, onDismiss: () -> Unit,
                      onBackup: () -> Unit, onShare: () -> Unit, onSend: () -> Unit, onUpload: () -> Unit, onInfo: () -> Unit) = SheetDialog(onDismiss) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppIcon(c.apks.icon(a.pkg), 52.dp)
        Spacer(Modifier.width(14.dp))
        Column { Text(a.label, style = MaterialTheme.typography.titleLarge); Muted(a.pkg, maxLines = 2) }
    }
    Muted("Version ${a.versionName ?: "?"} (${a.versionCode}) · ${fmtSize(a.size)}" +
        "\nUpdated " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(a.updated)) +
        (if (a.isSplit) "\nInstalled as ${a.splits.size + 1} parts – the backup keeps them together as one .apks file." else "") +
        (if (a.system) "\nSystem app" else "") +
        when { backedUpCode == null -> "\nNot backed up yet"; backedUpCode >= a.versionCode -> "\nThis version is backed up"; else -> "\nOnly an older version is backed up" }, maxLines = 8)
    NovaButton("Back up", Icons.Rounded.Backup, Modifier.fillMaxWidth(), primary = true, color = Spectrum.Apps, enabled = enabled, onClick = onBackup)
    NovaButton("Share", Icons.Rounded.Share, Modifier.fillMaxWidth(), enabled = enabled, onClick = onShare)
    NovaButton("Send to device (MINIX, Shield…)", Icons.Rounded.Send, Modifier.fillMaxWidth(), enabled = enabled, onClick = onSend)
    NovaButton("Upload to cloud", Icons.Rounded.CloudUpload, Modifier.fillMaxWidth(), enabled = enabled, onClick = onUpload)
    NovaButton("App info", Icons.Rounded.Info, Modifier.fillMaxWidth(), onClick = onInfo)
    NovaButton("Close", null, Modifier.fillMaxWidth(), onClick = onDismiss)
}

@Composable
private fun FileDialog(c: AppContainer, f: ApkFileInfo, onDismiss: () -> Unit, onInstall: () -> Unit, onShare: () -> Unit, onSend: () -> Unit, onUpload: () -> Unit, onDelete: () -> Unit) = SheetDialog(onDismiss) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppIcon(c.apks.fileIcon(f.file) ?: f.pkg?.let { c.apks.icon(it) }, 52.dp)
        Spacer(Modifier.width(14.dp))
        Column { Text(f.label, style = MaterialTheme.typography.titleLarge); Muted(f.pkg ?: f.file.name, maxLines = 2) }
    }
    f.problem?.let { Text(it, color = Spectrum.Danger, style = MaterialTheme.typography.bodyMedium) }
    if (f.problem == null) Muted(buildString {
        append("Version ${f.versionName ?: "?"} (${f.versionCode}) · ${fmtSize(f.size)}")
        if (f.contents.isSet) append("\nSplit set: ${f.contents.apkEntries.size} parts")
        f.minSdk?.let { append("\nNeeds Android API $it or newer") }
        if (f.contents.abis.isNotEmpty()) append("\nProcessor: ${f.contents.abis.joinToString()}")
        append("\n" + when (f.relation) {
            ApkArchive.Relation.NOT_INSTALLED -> "Not installed on this device"
            ApkArchive.Relation.NEWER -> "Update – installed version is ${f.installedVersion}"
            ApkArchive.Relation.SAME -> "Same version as installed – installing reinstalls it"
            ApkArchive.Relation.OLDER -> "Older than installed (${f.installedVersion})"
        })
        append("\n${f.file.path.substringAfter("/0/")}")
    }, maxLines = 12)
    f.warnings.forEach { Text("⚠ $it", color = Spectrum.Downloads, style = MaterialTheme.typography.bodySmall) }
    if (f.installable) NovaButton(if (f.relation == ApkArchive.Relation.NEWER) "Update" else "Install", Icons.Rounded.InstallMobile, Modifier.fillMaxWidth(), primary = true, color = Spectrum.Apps, onClick = onInstall)
    if (f.installable) Muted("Android shows its own confirmation before anything is installed.", maxLines = 2)
    NovaButton("Share", Icons.Rounded.Share, Modifier.fillMaxWidth(), onClick = onShare)
    NovaButton("Send to device", Icons.Rounded.Send, Modifier.fillMaxWidth(), onClick = onSend)
    NovaButton("Upload to cloud", Icons.Rounded.CloudUpload, Modifier.fillMaxWidth(), onClick = onUpload)
    NovaButton("Delete file", Icons.Rounded.Delete, Modifier.fillMaxWidth(), color = Spectrum.Danger, onClick = onDelete)
    NovaButton("Close", null, Modifier.fillMaxWidth(), onClick = onDismiss)
}
