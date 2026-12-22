package com.nova.files.ui.screens

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.files.AppContainer
import com.nova.files.core.FileCategory
import com.nova.files.core.StorageVolumeInfo
import com.nova.files.core.cleaner.Candidate
import com.nova.files.core.cleaner.CleanGroup
import com.nova.files.core.cleaner.CleanerRuntime
import com.nova.files.core.cleaner.ScanReport
import com.nova.files.core.fmtSize
import com.nova.files.ui.AppState
import com.nova.files.ui.components.*
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Cleaner & storage analyser. Scans read only; anything removed goes to Nova Trash after confirmation. */
@Composable
fun CleanerScreen(c: AppContainer, state: AppState, activity: Activity) {
    val cl = c.cleaner
    val s by cl.state.collectAsStateWithLifecycle()
    val days = c.settings.settings.collectAsStateWithLifecycle().value.trashDays
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf(c.files.hasAllFilesAccess()) }
    var volumes by remember { mutableStateOf<List<StorageVolumeInfo>>(emptyList()) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        access = c.files.hasAllFilesAccess(); volumes = c.files.volumes()
    }
    val root = s.root ?: volumes.firstOrNull()?.path
    LaunchedEffect(root) { root?.let { cl.refreshTrash(it) } }
    var open by remember { mutableStateOf<CleanGroup?>(null) }
    var confirmSafe by remember { mutableStateOf(false) }
    var confirmEmpty by remember { mutableStateOf<String?>(null) }   // batch id, or "all"
    val report = s.report

    fun cleanNow(group: CleanGroup?, files: List<File>) = scope.launch {
        val r = cl.clean(group, files)
        c.transfers.toast(when {
            r.count == 0 -> "Nothing was removed" + if (r.failed > 0) " – ${r.failed} item(s) couldn't be moved" else ""
            r.permanent -> "Cleared ${r.count} item(s) · ${fmtSize(r.bytes)}"
            else -> "Moved ${r.count} item(s) · ${fmtSize(r.bytes)} to Nova Trash" + if (r.failed > 0) " · ${r.failed} couldn't be moved" else ""
        })
    }

    open?.let { g ->
        if (report != null) { GroupDetail(c, state, report, g, onBack = { open = null }) { files -> cleanNow(g, files) }; return }
        open = null
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            SectionTitle("Cleaner", trailing = {
                if (access && root != null && !s.scanning) NovaButton(if (report == null) "Scan" else "Scan again", Icons.Rounded.Search, primary = true, color = Spectrum.Cleaner) { cl.scan(root) }
            })
        }
        if (!access) item {
            NovaCard(accent = Spectrum.Downloads, onClick = { c.files.requestAllFilesAccess(activity) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Lock, null, tint = Spectrum.Downloads)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Storage access needed", style = MaterialTheme.typography.titleSmall)
                        Muted("The Cleaner needs All files access to look through your storage. It only reads until you choose what to remove.", maxLines = 3)
                    }
                    Text("Grant", color = Spectrum.Downloads, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (volumes.size > 1 && !s.scanning) item {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                volumes.forEach { v ->
                    NovaButton(v.label, if (v.removable) Icons.Rounded.Usb else Icons.Rounded.PhoneAndroid, primary = v.path == root, color = Spectrum.Cleaner) {
                        if (v.path != root) cl.scan(v.path)
                    }
                }
            }
        }
        volumes.firstOrNull { it.path == root }?.let { v ->
            item {
                NovaCard(accent = Spectrum.Cleaner) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CategoryBadge(Icons.Rounded.Storage, Spectrum.Cleaner, 44.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(v.label, style = MaterialTheme.typography.titleMedium)
                            Muted("${fmtSize(v.used)} used of ${fmtSize(v.total)} · ${fmtSize(v.free)} free")
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    GradientProgress(if (v.total > 0) v.used.toFloat() / v.total else 0f)
                }
            }
        }
        if (s.scanning) item {
            NovaCard(accent = Spectrum.Cleaner) {
                Text("Scanning…", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Cleaner)
                Spacer(Modifier.height(8.dp))
                Muted("${s.files} files checked · ${s.where}", maxLines = 1)
                Spacer(Modifier.height(10.dp))
                NovaButton("Cancel", Icons.Rounded.Close, onClick = { cl.cancel() })
            }
        }
        if (report == null && !s.scanning && access) item {
            NovaCard {
                Text("Free up space safely", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Muted("A scan finds junk files, empty folders, exact duplicates, large files, old downloads and app installation files, and shows what fills your storage.\n\n" +
                    "Nothing is removed until you choose it and confirm. Removed items go to Nova Trash, where you can restore them ${if (days > 0) "for $days days" else "until you empty it"}.", maxLines = 8)
                Spacer(Modifier.height(12.dp))
                if (root != null) NovaButton("Scan now", Icons.Rounded.Search, primary = true, color = Spectrum.Cleaner) { cl.scan(root) }
            }
        }
        s.lastCleanup?.let { l ->
            if (l.batchId != null) item {
                NovaCard(accent = Spectrum.Success) {
                    Text("Moved ${l.count} item(s) · ${fmtSize(l.bytes)} to Nova Trash", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NovaButton("Undo", Icons.Rounded.Undo, primary = true, color = Spectrum.Success) {
                            scope.launch { val n = cl.restore(l.batchId); c.transfers.toast("Restored $n item(s). Scan again to see them in the results.") }
                        }
                        NovaButton("OK", null) { cl.dismissCleanup() }
                    }
                }
            }
        }
        if (report != null && !s.scanning) {
            item {
                NovaCard(accent = Spectrum.Cleaner) {
                    Text("Scan results", style = MaterialTheme.typography.titleMedium)
                    Muted("${report.files} files · ${fmtSize(report.bytes)} checked in ${"%.1f".format(report.tookMs / 1000.0)} s" +
                        if (report.unreadable > 0) " · ${report.unreadable} folder(s) couldn't be read" else "", maxLines = 2)
                    Spacer(Modifier.height(10.dp))
                    Row {
                        Column(Modifier.weight(1f)) {
                            Text(fmtSize(report.safeBytes), style = MaterialTheme.typography.headlineSmall, color = Spectrum.Success)
                            Muted("safe to clean")
                        }
                        Column(Modifier.weight(1f)) {
                            Text(fmtSize(report.reviewBytes), style = MaterialTheme.typography.headlineSmall, color = Spectrum.Downloads)
                            Muted("worth reviewing")
                        }
                    }
                    val safeFiles = CleanGroup.entries.filter { it.safe }.flatMap { report.defaultSelection(it) }
                    if (safeFiles.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        NovaButton("Clean safe items (${fmtSize(report.safeBytes)})", Icons.Rounded.CleaningServices, primary = true, color = Spectrum.Cleaner) { confirmSafe = true }
                    }
                }
            }
            item { SectionTitle("Safe to clean") }
            CleanGroup.entries.filter { it.safe }.forEach { g -> item { GroupCard(report, g) { open = g } } }
            item { SectionTitle("Review before removing") }
            CleanGroup.entries.filter { !it.safe && it != CleanGroup.SIMILAR_PHOTOS }.forEach { g -> item { GroupCard(report, g) { open = g } } }
            item {
                if (s.similarChecked && !s.similarRunning) GroupCard(report, CleanGroup.SIMILAR_PHOTOS) { open = CleanGroup.SIMILAR_PHOTOS }
                else NovaCard(accent = Spectrum.Photos) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CategoryBadge(Icons.Rounded.Collections, Spectrum.Photos, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Similar photos", style = MaterialTheme.typography.titleSmall)
                            Muted(if (s.similarRunning) "Comparing ${s.similarDone} of ${s.similarTotal} photos…"
                                  else "Look for near-identical photos among your ${report.photos.size} most recent pictures. Takes a little longer.", maxLines = 3)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    if (s.similarRunning) {
                        LinearProgressIndicator({ if (s.similarTotal > 0) s.similarDone.toFloat() / s.similarTotal else 0f }, Modifier.fillMaxWidth(), color = Spectrum.Photos)
                        Spacer(Modifier.height(8.dp))
                        NovaButton("Stop", Icons.Rounded.Close, onClick = { cl.cancel() })
                    } else if (report.photos.size >= 2) NovaButton("Find similar photos", Icons.Rounded.Search, color = Spectrum.Photos, onClick = { cl.findSimilar() })
                }
            }
            item { SectionTitle("What's using space") }
            item { CategoryBreakdown(report) }
            if (report.largestFolders.isNotEmpty()) item {
                NovaCard {
                    Text("Largest folders", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    val max = report.largestFolders.first().second.coerceAtLeast(1)
                    report.largestFolders.forEach { (dir, size) ->
                        NovaCard(Modifier.fillMaxWidth().padding(vertical = 3.dp), onClick = { state.openFolder(dir) }, padding = PaddingValues(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Folder, null, tint = Spectrum.Folder, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(dir.relativeTo(report.root).path, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(fmtSize(size), style = MaterialTheme.typography.labelLarge)
                            }
                            Spacer(Modifier.height(4.dp))
                            GradientProgress(size.toFloat() / max, height = 4.dp)
                        }
                    }
                }
            }
        }
        if (access) item {
            NovaCard {
                Text("Other apps' caches", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(4.dp))
                Muted("Android keeps each app's cache private, so no file manager can clear it for you. Open storage settings to clear an app's cache yourself.", maxLines = 4)
                Spacer(Modifier.height(10.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NovaButton("Storage settings", Icons.Rounded.Settings) { openSettings(activity, Settings.ACTION_INTERNAL_STORAGE_SETTINGS) }
                    NovaButton("Apps", Icons.Rounded.Apps) { openSettings(activity, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS) }
                }
            }
        }
        if (s.trash.isNotEmpty()) {
            item {
                SectionTitle("Nova Trash", trailing = { NovaButton("Empty", Icons.Rounded.DeleteForever, color = Spectrum.Danger) { confirmEmpty = "all" } })
            }
            item { Muted("${s.trash.sumOf { it.items.size }} item(s) · ${fmtSize(s.trash.sumOf { it.bytes })}." + if (days > 0) " Removed for good after $days days." else " Kept until you empty it.") }
            items(s.trash, key = { it.id }) { b ->
                NovaCard(padding = PaddingValues(14.dp)) {
                    Text("${b.items.size} item(s) · ${fmtSize(b.bytes)}", style = MaterialTheme.typography.titleSmall)
                    Muted("Cleaned " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(b.created)) + " · " +
                        b.items.take(3).joinToString(", ") { File(it.original).name } + if (b.items.size > 3) "…" else "", maxLines = 2)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NovaButton("Restore", Icons.Rounded.Restore) { scope.launch { val n = cl.restore(b.id); c.transfers.toast("Restored $n item(s)") } }
                        NovaButton("Delete now", Icons.Rounded.DeleteForever, color = Spectrum.Danger) { confirmEmpty = b.id }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }

    if (confirmSafe && report != null) {
        val files = CleanGroup.entries.filter { it.safe }.flatMap { report.defaultSelection(it) }
        ConfirmDialog("Clean safe items?",
            "${files.size} item(s), ${fmtSize(report.safeBytes)}: junk files, empty folders and Nova Files' own cache.\n\n" +
                "Junk files and empty folders move to Nova Trash (restorable ${if (days > 0) "for $days days" else "until you empty it"}). Nova Files' cache is cleared and rebuilt automatically. Your photos, videos and documents are not included.",
            "Clean", { confirmSafe = false }) { confirmSafe = false; cleanNow(null, files) }
    }
    confirmEmpty?.let { id ->
        ConfirmDialog(if (id == "all") "Empty Nova Trash?" else "Delete these items now?",
            "This permanently deletes ${if (id == "all") "everything in Nova Trash" else "these items"}. It can't be undone.", "Delete",
            { confirmEmpty = null }) {
            confirmEmpty = null
            scope.launch { cl.emptyTrash(if (id == "all") null else id); c.transfers.toast("Deleted permanently") }
        }
    }
}

private fun openSettings(a: Activity, action: String) {
    runCatching { a.startActivity(Intent(action)) }.onFailure { runCatching { a.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
}

private fun groupIcon(g: CleanGroup): Pair<ImageVector, Color> = when (g) {
    CleanGroup.JUNK -> Icons.Rounded.DeleteSweep to Spectrum.Cleaner
    CleanGroup.EMPTY_FOLDERS -> Icons.Rounded.FolderOff to Spectrum.Folder
    CleanGroup.NOVA_CACHE -> Icons.Rounded.Cached to Spectrum.Transfer
    CleanGroup.DUPLICATES -> Icons.Rounded.ContentCopy to Spectrum.Documents
    CleanGroup.LARGE_FILES -> Icons.Rounded.SdStorage to Spectrum.Video
    CleanGroup.OLD_DOWNLOADS -> Icons.Rounded.Download to Spectrum.Downloads
    CleanGroup.APK_FILES -> Icons.Rounded.Android to Spectrum.Apps
    CleanGroup.SIMILAR_PHOTOS -> Icons.Rounded.Collections to Spectrum.Photos
}

@Composable
private fun GroupCard(r: ScanReport, g: CleanGroup, onOpen: () -> Unit) {
    val list = r.groups[g].orEmpty()
    val (icon, color) = groupIcon(g)
    val sets = if (g == CleanGroup.DUPLICATES || g == CleanGroup.SIMILAR_PHOTOS) list.map { it.setKey }.distinct().size else 0
    NovaCard(accent = color, onClick = if (list.isNotEmpty()) onOpen else null, padding = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CategoryBadge(icon, color, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(g.title, style = MaterialTheme.typography.titleSmall)
                Muted(when {
                    list.isEmpty() -> "Nothing found"
                    sets > 0 -> "$sets set(s) · ${list.size} files · ${fmtSize(if (g == CleanGroup.DUPLICATES) r.groups[g].orEmpty().groupBy { it.setKey }.values.sumOf { s -> s.drop(1).sumOf { it.size } } else r.total(g))}" +
                        if (g == CleanGroup.DUPLICATES) " can be freed" else ""
                    g == CleanGroup.EMPTY_FOLDERS -> "${list.size} folder(s)"
                    else -> "${list.size} item(s) · ${fmtSize(r.total(g))}"
                }, maxLines = 1)
            }
            Pill(if (g.safe) "Safe" else "Review", if (g.safe) Spectrum.Success else Spectrum.Downloads)
        }
    }
}

@Composable
private fun CategoryBreakdown(r: ScanReport) {
    val names = listOf(FileCategory.IMAGE to ("Images" to Spectrum.Photos), FileCategory.VIDEO to ("Videos" to Spectrum.Video),
        FileCategory.AUDIO to ("Audio" to Spectrum.Audio), FileCategory.DOCUMENT to ("Documents" to Spectrum.Documents),
        FileCategory.ARCHIVE to ("Archives" to Spectrum.Archive), FileCategory.APK to ("APKs" to Spectrum.Apps), FileCategory.OTHER to ("Other" to Spectrum.Folder))
    val max = (r.categories.values.maxOrNull() ?: 1L).coerceAtLeast(1)
    NovaCard {
        names.forEach { (cat, nc) ->
            val size = r.categories[cat] ?: 0
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(nc.first, Modifier.width(96.dp), style = MaterialTheme.typography.bodyMedium)
                Box(Modifier.weight(1f)) { GradientProgress(size.toFloat() / max, brush = androidx.compose.ui.graphics.SolidColor(nc.second), height = 6.dp) }
                Spacer(Modifier.width(10.dp))
                Text(fmtSize(size), Modifier.width(76.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

/** Items of one group with preview, selection and a confirmed move to Nova Trash. */
@Composable
private fun GroupDetail(c: AppContainer, state: AppState, r: ScanReport, g: CleanGroup, onBack: () -> Unit, onClean: (List<File>) -> Unit) {
    BackHandler(onBack = onBack)
    val list = r.groups[g].orEmpty()
    var sel by remember(g) { mutableStateOf(r.defaultSelection(g).filter { f -> list.any { it.file == f } }.toSet()) }
    LaunchedEffect(list) { sel = sel.filter { f -> list.any { it.file == f } }.toSet() }
    var confirm by remember { mutableStateOf(false) }
    val sets = g == CleanGroup.DUPLICATES || g == CleanGroup.SIMILAR_PHOTOS
    val selBytes = list.filter { it.file in sel }.sumOf { it.size }
    val (icon, color) = groupIcon(g)
    val days = c.settings.settings.collectAsStateWithLifecycle().value.trashDays

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            NovaIconButton(Icons.Rounded.ArrowBack, "Back") { onBack() }
            Spacer(Modifier.width(6.dp))
            CategoryBadge(icon, color, 36.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(g.title, style = MaterialTheme.typography.titleMedium)
                Muted("${sel.size} of ${list.size} selected · ${fmtSize(selBytes)}", maxLines = 1)
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { val st by c.settings.settings.collectAsStateWithLifecycle()
                Muted(g.explain.replace("{large}", fmtSize(st.largeFileMb * 1024L * 1024)).replace("{days}", st.oldDownloadDays.toString()), maxLines = 4) }
            item {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NovaButton("Select all", Icons.Rounded.DoneAll) { sel = list.map { it.file }.toSet() }
                    if (sets) NovaButton("Keep one of each", Icons.Rounded.FilterNone) { sel = list.groupBy { it.setKey }.values.flatMap { it.drop(1) }.map { it.file }.toSet() }
                    NovaButton("Select none", Icons.Rounded.Clear) { sel = emptySet() }
                }
            }
            if (sets) {
                list.groupBy { it.setKey }.values.forEachIndexed { n, set ->
                    item(key = "h$n") {
                        Text("Set ${n + 1} · ${set.size} ${if (g == CleanGroup.DUPLICATES) "identical copies" else "similar photos"} · ${fmtSize(set.first().size)} each".let { if (g == CleanGroup.SIMILAR_PHOTOS) it.substringBefore(" · ${fmtSize(set.first().size)}") else it },
                            style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                    }
                    items(set, key = { it.file.absolutePath }) { item ->
                        ItemRow(c, r, item, item.file in sel, note = if (g == CleanGroup.DUPLICATES && item == set.first()) "oldest copy" else null) {
                            sel = if (item.file in sel) sel - item.file else sel + item.file
                        }
                    }
                }
            } else items(list, key = { it.file.absolutePath }) { item ->
                ItemRow(c, r, item, item.file in sel, note = null) { sel = if (item.file in sel) sel - item.file else sel + item.file }
            }
        }
        Surface(color = Nova.colors.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                if (sets && list.groupBy { it.setKey }.values.any { set -> set.all { it.file in sel } })
                    Muted("Every copy in at least one set is selected – none of those would be kept.", maxLines = 2)
                NovaButton(if (g == CleanGroup.NOVA_CACHE) "Clear ${sel.size} file(s) · ${fmtSize(selBytes)}" else "Move ${sel.size} to Nova Trash · ${fmtSize(selBytes)}",
                    Icons.Rounded.Delete, Modifier.fillMaxWidth(), primary = true, color = Spectrum.Danger, enabled = sel.isNotEmpty()) { confirm = true }
            }
        }
    }
    if (confirm) ConfirmDialog(
        if (g == CleanGroup.NOVA_CACHE) "Clear Nova Files' cache?" else "Move ${sel.size} item(s) to Nova Trash?",
        if (g == CleanGroup.NOVA_CACHE) "Thumbnails are rebuilt automatically when needed."
        else "${fmtSize(selBytes)} will be moved to Nova Trash on this drive. You can restore them from the Cleaner " + if (days > 0) "for $days days; after that they're deleted for good." else "until you empty Nova Trash.",
        if (g == CleanGroup.NOVA_CACHE) "Clear" else "Move to Trash", { confirm = false }) {
        confirm = false; onClean(list.filter { it.file in sel }.map { it.file })
    }
}

@Composable
private fun ItemRow(c: AppContainer, r: ScanReport, item: Candidate, selected: Boolean, note: String?, onToggle: () -> Unit) {
    val thumb by rememberThumb(c.thumbs, item.file, item.isDir, item.modified, item.size, 44.dp)
    NovaCard(Modifier.fillMaxWidth(), onClick = onToggle, selected = selected, padding = PaddingValues(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, if (selected) "Selected" else "Not selected",
                tint = if (selected) Spectrum.Danger else Nova.colors.muted)
            Spacer(Modifier.width(10.dp))
            FileThumb(item.file, item.isDir, thumb, 44.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(item.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Muted((item.file.parentFile?.relativeToOrNull(r.root)?.path?.ifEmpty { "/" } ?: item.file.parent ?: "") + " · " +
                    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(item.modified)), maxLines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                if (!item.isDir) Text(fmtSize(item.size), style = MaterialTheme.typography.labelLarge)
                note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Spectrum.Success) }
            }
            if (!item.isDir) NovaIconButton(Icons.Rounded.OpenInNew, "Open") { c.files.open(item.file)?.let { c.transfers.toast(it) } }
        }
    }
}
