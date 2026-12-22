package com.nova.files.ui.screens

import android.media.MediaScannerConnection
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.files.AppContainer
import com.nova.files.core.cleaner.Trash
import com.nova.files.core.fmtSize
import com.nova.files.ui.components.*
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** One item in the bin, on whichever drive it was deleted from. */
private data class BinEntry(val root: File, val batchId: String, val deleted: Long, val item: Trash.Item, val stored: File) {
    val key get() = "$batchId/${item.stored}@${root.path}"
    val name get() = File(item.original).name
}

/** Recycle bin: deleted files wait here until restored, deleted for good, or the keep period ends. */
@Composable
fun RecycleBinScreen(c: AppContainer, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val keepDays = c.settings.settings.collectAsStateWithLifecycle().value.trashDays
    var entries by remember { mutableStateOf<List<BinEntry>?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var open by remember { mutableStateOf<BinEntry?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }    // "empty" | "delete"
    var busy by remember { mutableStateOf(false) }

    suspend fun reload() {
        entries = withContext(Dispatchers.IO) {
            c.files.volumes().flatMap { v ->
                val t = Trash(v.path)
                if (keepDays > 0) runCatching { t.purgeOld(keepDays * 24L * 3600 * 1000) }
                t.batches().flatMap { b -> b.items.map { BinEntry(v.path, b.id, b.created, it, t.storedFile(b.id, it)) } }
            }.sortedByDescending { it.deleted }
        }
        selected = selected.filter { k -> entries.orEmpty().any { it.key == k } }.toSet()
    }
    LaunchedEffect(Unit) { reload() }

    fun restore(list: List<BinEntry>) = scope.launch {
        busy = true
        val back = withContext(Dispatchers.IO) { list.mapNotNull { e -> Trash(e.root).restoreItem(e.batchId, e.item.stored) } }
        runCatching { MediaScannerConnection.scanFile(ctx, back.filter { it.isFile }.map { it.absolutePath }.toTypedArray(), null, null) }
        busy = false; selected = emptySet(); reload()
        c.transfers.toast(when {
            back.isEmpty() -> "Couldn't restore – the original drive may be missing or full"
            back.size == 1 -> "Restored to ${back[0].parentFile?.name ?: "its folder"}" + if (back[0].name != list[0].name) " as ${back[0].name}" else ""
            else -> "Restored ${back.size} item(s) to their original folders" + if (back.size < list.size) " · ${list.size - back.size} couldn't be restored" else ""
        })
    }
    fun deleteForGood(list: List<BinEntry>) = scope.launch {
        busy = true
        val n = withContext(Dispatchers.IO) { list.count { e -> Trash(e.root).deleteItem(e.batchId, e.item.stored) } }
        busy = false; selected = emptySet(); reload()
        c.transfers.toast("Deleted $n item(s) for good")
    }

    val all = entries
    val sel = all.orEmpty().filter { it.key in selected }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            NovaIconButton(Icons.Rounded.ArrowBack, "Back") { onClose() }
            Spacer(Modifier.width(6.dp))
            CategoryBadge(Icons.Rounded.DeleteOutline, Spectrum.Danger, 36.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Recycle bin", style = MaterialTheme.typography.titleMedium)
                Muted(if (all == null) "Loading…" else if (all.isEmpty()) "Empty" else "${all.size} item(s) · ${fmtSize(all.sumOf { it.item.size })}", maxLines = 1)
            }
            if (!all.isNullOrEmpty()) NovaIconButton(Icons.Rounded.DeleteForever, "Empty recycle bin", tint = Spectrum.Danger) { confirm = "empty" }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Danger)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Muted((if (keepDays > 0) "Deleted files and folders stay here for $keepDays days, then they're removed for good (change this in Settings). "
                    else "Deleted files and folders stay here until you empty the bin or delete them yourself. ") +
                    "Items the Cleaner moved to Nova Trash are here too.", maxLines = 4)
            }
            if (all != null && all.isEmpty()) item { EmptyState(Icons.Rounded.DeleteOutline, "Recycle bin is empty", "Files you delete in Nova Files will wait here, so you can restore them.") }
            if (sel.isNotEmpty()) item {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NovaButton("Restore ${sel.size}", Icons.Rounded.Restore, primary = true, color = Spectrum.Success, enabled = !busy) { restore(sel) }
                    NovaButton("Delete for good", Icons.Rounded.DeleteForever, color = Spectrum.Danger, enabled = !busy) { confirm = "delete" }
                    NovaButton("Select all", Icons.Rounded.DoneAll) { selected = all.orEmpty().map { it.key }.toSet() }
                    NovaButton("Clear", Icons.Rounded.Close) { selected = emptySet() }
                }
            } else if (!all.isNullOrEmpty()) item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NovaButton("Restore all", Icons.Rounded.Restore, color = Spectrum.Success, enabled = !busy) { restore(all) }
                    Muted("Long-press to select items", Modifier.align(Alignment.CenterVertically), 1)
                }
            }
            items(all.orEmpty(), key = { it.key }) { e ->
                val isSel = e.key in selected
                val thumb by rememberThumb(c.thumbs, e.stored, e.item.isDir, e.deleted, e.item.size, 44.dp)
                val daysLeft = if (keepDays > 0) (keepDays - ((System.currentTimeMillis() - e.deleted) / 86_400_000L)).coerceAtLeast(0) else null
                NovaCard(Modifier.fillMaxWidth(), selected = isSel, padding = PaddingValues(10.dp),
                    onClick = { if (selected.isNotEmpty()) selected = if (isSel) selected - e.key else selected + e.key else open = e },
                    onLongClick = { selected = if (isSel) selected - e.key else selected + e.key }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FileThumb(e.stored, e.item.isDir, thumb, 44.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Muted("From " + (File(e.item.original).parentFile?.relativeToOrNull(e.root)?.path?.ifEmpty { "/" } ?: File(e.item.original).parent), maxLines = 1)
                            Muted("Deleted " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.deleted)) + " " +
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(e.deleted)) + (daysLeft?.let { " · $it day(s) left" } ?: ""), maxLines = 1)
                        }
                        Text(if (e.item.isDir) "Folder" else fmtSize(e.item.size), style = MaterialTheme.typography.labelLarge)
                        if (selected.isNotEmpty()) Icon(if (isSel) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, null,
                            tint = if (isSel) Spectrum.Danger else Nova.colors.muted, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }

    open?.let { e ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { open = null }) {
            Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp), color = Nova.colors.surface) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(e.name, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Muted("Was in: ${File(e.item.original).parent}\n" + (if (e.item.isDir) "Folder · " else "") + fmtSize(e.item.size) +
                        "\nDeleted " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(e.deleted)), maxLines = 6)
                    NovaButton("Restore", Icons.Rounded.Restore, Modifier.fillMaxWidth(), primary = true, color = Spectrum.Success) { open = null; restore(listOf(e)) }
                    if (!e.item.isDir) NovaButton("Open", Icons.Rounded.OpenInNew, Modifier.fillMaxWidth()) { c.files.open(e.stored)?.let { c.transfers.toast(it) } }
                    NovaButton("Delete for good", Icons.Rounded.DeleteForever, Modifier.fillMaxWidth(), color = Spectrum.Danger) { selected = setOf(e.key); open = null; confirm = "delete" }
                    NovaButton("Close", null, Modifier.fillMaxWidth()) { open = null }
                }
            }
        }
    }
    when (confirm) {
        "empty" -> ConfirmDialog("Empty the recycle bin?", "All ${all?.size ?: 0} item(s) (${fmtSize(all.orEmpty().sumOf { it.item.size })}) will be deleted for good. This can't be undone.",
            "Delete", { confirm = null }) { confirm = null; deleteForGood(all.orEmpty()) }
        "delete" -> ConfirmDialog("Delete ${sel.size} item(s) for good?", "They'll be removed permanently. This can't be undone.", "Delete",
            { confirm = null }) { confirm = null; deleteForGood(sel) }
    }
}
