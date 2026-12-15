package com.nova.files.cloudui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.files.AppContainer
import com.nova.files.cloud.core.ConflictPolicy
import com.nova.files.cloud.core.ProviderId
import com.nova.files.cloud.db.AuthStatus
import com.nova.files.cloud.db.TransferKind
import com.nova.files.cloud.transfer.Endpoint
import com.nova.files.core.fmtSize
import com.nova.files.ui.AppState
import com.nova.files.ui.Tab
import com.nova.files.ui.components.Muted
import com.nova.files.ui.components.NovaButton
import com.nova.files.ui.components.NovaCard
import com.nova.files.ui.theme.Spectrum
import com.nova.files.ui.theme.Nova
import kotlinx.coroutines.launch
import java.io.File

/** Upload selected local files to a cloud account – into the folder last opened for that account, or its root. */
@Composable
fun UploadToCloudDialog(c: AppContainer, state: AppState, files: List<File>, onDone: () -> Unit) {
    val accounts by c.cloud.accounts.observe().collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val regular = files.filter { it.isFile }
    val dirs = files.filter { it.isDirectory }
    // Everything inside the chosen folders (sub-folders included).
    val inside = remember(files) { dirs.flatMap { d -> d.walkTopDown().filter { it.isFile }.toList() } }
    val total = regular.size + inside.size
    var busy by remember { mutableStateOf<String?>(null) }
    Dialog(onDismissRequest = onDone) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (dirs.isEmpty()) "Upload ${regular.size} file(s)" else "Upload ${dirs.size} folder(s)" + (if (regular.isNotEmpty()) " and ${regular.size} file(s)" else ""),
                    style = MaterialTheme.typography.titleLarge)
                Muted(fmtSize(regular.sumOf { it.length() } + inside.sumOf { it.length() }) +
                    if (dirs.isNotEmpty()) " · $total file(s) in total – folders are uploaded with everything inside them" else "", maxLines = 3)
                busy?.let { b -> Text(b, style = MaterialTheme.typography.bodyMedium, color = Spectrum.Cloud) }
                val usable = accounts.filter { it.authStatus == AuthStatus.OK && c.cloud.accounts.provider(ProviderId.valueOf(it.providerId)) != null }
                if (usable.isEmpty()) Muted("No connected cloud accounts. Add one in the Cloud tab.")
                usable.forEach { a ->
                    val pid = ProviderId.valueOf(a.providerId)
                    val (folderId, folderName) = state.cloudFolders[a.id] ?: (null to if (pid == ProviderId.GOOGLE_DRIVE) "My Drive" else pid.label)
                    // Each account shows its email address, so accounts with the same name can be told apart.
                    NovaCard(Modifier.fillMaxWidth(), onClick = if (total == 0 && dirs.isEmpty() || busy != null) null else ({
                        scope.launch {
                            // Folders: recreate the same folder tree in the cloud, then queue every file into its folder.
                            // A folder whose name already exists there gets a new name ("Photos (1)"), so nothing is mixed or overwritten.
                            if (dirs.isNotEmpty()) {
                                val adapter = c.cloud.accounts.provider(pid)!!
                                val ok = runCatching {
                                    val s = c.cloud.accounts.session(a.id)
                                    dirs.forEach { d ->
                                        FolderUpload.upload(adapter, s, d, folderId, folderName, onFolder = { busy = "Creating folders in ${pid.label}… $it" }) { f, id, label ->
                                            c.cloud.queue.enqueue(TransferKind.COPY, Endpoint.Local(f.path), Endpoint.Cloud(a.id, pid.name, parentId = id, parentName = label),
                                                f.name, f.length(), ConflictPolicy.KEEP_BOTH)
                                        }
                                    }
                                }
                                busy = null
                                ok.exceptionOrNull()?.let { e ->
                                    c.transfers.toast("Couldn't create the folders in ${pid.label}: " + ((e as? com.nova.files.cloud.core.CloudException)?.userMessage ?: e.message ?: "error") +
                                        ". Files queued so far will still upload.")
                                }
                            }
                            regular.forEach { f ->
                                c.cloud.queue.enqueue(TransferKind.COPY, Endpoint.Local(f.path), Endpoint.Cloud(a.id, pid.name, parentId = folderId, parentName = folderName),
                                    f.name, f.length(), ConflictPolicy.KEEP_BOTH)
                            }
                            c.cloud.startQueued(ctx)
                            c.transfers.toast("Uploading $total file(s) to ${a.email ?: a.displayName} · ${pid.label} › $folderName")
                            state.cloudAccount = null; state.tab = Tab.CLOUD
                            onDone()
                        }
                    }), padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp), accent = Spectrum.Cloud) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(providerIcon(pid), null, tint = Spectrum.Cloud)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text("${a.displayName} · ${pid.label}", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                a.email?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Spectrum.Cloud, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                Muted("Into: $folderName", maxLines = 1)
                            }
                        }
                    }
                }
                Muted("To pick another destination folder, open it in the Cloud tab first.", maxLines = 2)
                NovaButton("Cancel", null, Modifier.fillMaxWidth(), onClick = onDone)
            }
        }
    }
}
