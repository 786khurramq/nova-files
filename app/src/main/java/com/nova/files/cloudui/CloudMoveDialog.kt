package com.nova.files.cloudui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.nova.files.cloud.core.AccountSession
import com.nova.files.cloud.core.CloudException
import com.nova.files.cloud.core.CloudFile
import com.nova.files.cloud.core.CloudProviderAdapter
import com.nova.files.cloud.core.ConflictPolicy
import com.nova.files.ui.components.*
import com.nova.files.ui.screens.TextInputDialog
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.launch

/**
 * Picks a destination folder in the same cloud account. Folders being moved (and so everything inside
 * them) can't be opened or chosen, so a folder can never be moved into itself.
 */
@Composable
fun CloudMoveDialog(
    adapter: CloudProviderAdapter,
    session: suspend () -> AccountSession,
    rootName: String,
    moving: List<CloudFile>,
    currentFolderId: String?,
    onDismiss: () -> Unit,
    onMove: (folderId: String?, folderName: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val path = remember { mutableStateListOf<Pair<String?, String>>(null to rootName) }
    var folders by remember { mutableStateOf<List<CloudFile>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var note by remember { mutableStateOf<String?>(null) }
    val here = path.last()
    val movingIds = moving.map { it.id }.toSet()

    LaunchedEffect(here.first, reload) {
        folders = null; error = null
        try {
            val s = session(); val out = ArrayList<CloudFile>(); var cursor: String? = null
            do {
                val p = adapter.list(s, here.first, cursor)
                out += p.items.filter { it.isFolder }; cursor = p.nextCursor
            } while (cursor != null && out.size < 2000)
            folders = out.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        } catch (e: Exception) { error = (e as? CloudException)?.userMessage ?: "Couldn't load folders"; folders = emptyList() }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).heightIn(max = 620.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Move ${moving.size} item(s)", style = MaterialTheme.typography.titleLarge)
                Muted(moving.take(3).joinToString(", ") { it.name } + if (moving.size > 3) " and ${moving.size - 3} more" else "", maxLines = 2)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (path.size > 1) NovaIconButton(Icons.Rounded.ArrowUpward, "Up one folder") { path.removeAt(path.size - 1) }
                    Text(path.joinToString(" › ") { it.second }, Modifier.weight(1f).padding(start = 6.dp), maxLines = 2,
                        overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.titleSmall, color = Spectrum.Cloud)
                    NovaIconButton(Icons.Rounded.CreateNewFolder, "New folder here") { newFolder = true }
                }
                Box(Modifier.weight(1f, fill = false).heightIn(min = 120.dp)) {
                    val list = folders
                    when {
                        list == null -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Cloud)
                        error != null -> Muted(error!!, maxLines = 3)
                        list.isEmpty() -> Muted("No folders here. You can move the items here, or create a new folder.", maxLines = 3)
                        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(list, key = { it.id }) { f ->
                                val blocked = f.id in movingIds
                                NovaCard(Modifier.fillMaxWidth(), onClick = if (blocked) null else ({ path.add(f.id to f.name) }),
                                    padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp), shape = RoundedCornerShape(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.Folder, null, tint = if (blocked) Nova.colors.muted else Spectrum.Folder)
                                        Spacer(Modifier.width(10.dp))
                                        Text(f.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            color = if (blocked) Nova.colors.muted else Nova.colors.text)
                                        if (blocked) Muted("being moved", maxLines = 1) else Icon(Icons.Rounded.ChevronRight, null, tint = Nova.colors.muted)
                                    }
                                }
                            }
                        }
                    }
                }
                note?.let { Text(it, color = Spectrum.Danger, style = MaterialTheme.typography.bodySmall) }
                val already = here.first == currentFolderId
                NovaButton(if (already) "Already in this folder" else "Move here", Icons.Rounded.DriveFileMove, Modifier.fillMaxWidth(),
                    primary = true, color = Spectrum.Cloud, enabled = !already && error == null) { onMove(here.first, here.second) }
                NovaButton("Cancel", null, Modifier.fillMaxWidth(), onClick = onDismiss)
            }
        }
    }
    if (newFolder) TextInputDialog("New folder", "Folder name", "", "Create", { newFolder = false }) { name ->
        newFolder = false
        scope.launch {
            runCatching { adapter.createFolder(session(), here.first, name, ConflictPolicy.ASK) }
                .onSuccess { path.add(it.id to it.name) }
                .onFailure { note = (it as? CloudException)?.userMessage ?: "Couldn't create the folder"; reload++ }
        }
    }
}
