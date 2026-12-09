package com.nova.files.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.nova.files.AppContainer
import com.nova.files.core.ZipCreator
import com.nova.files.core.fmtSize
import com.nova.files.ui.components.Muted
import com.nova.files.ui.components.NovaButton
import com.nova.files.ui.components.dpadEscape
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed class ZStep {
    object Name : ZStep()
    data class Working(val done: Long, val total: Long) : ZStep()
    data class Done(val r: ZipCreator.Result) : ZStep()
    data class Failed(val message: String) : ZStep()
}

/** Compress the selected files/folders into a .zip in [destDir]. */
@Composable
fun ZipCreateDialog(c: AppContainer, sources: List<File>, destDir: File, onDismiss: (created: File?) -> Unit, onOpenFolder: (File) -> Unit) {
    val scope = rememberCoroutineScope()
    val initial = remember(sources) { ZipCreator.defaultName(sources) }
    var name by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    var step by remember { mutableStateOf<ZStep>(ZStep.Name) }
    var job by remember { mutableStateOf<Job?>(null) }
    var created by remember { mutableStateOf<File?>(null) }

    fun start() {
        step = ZStep.Working(0, 0)
        job = scope.launch {
            step = try {
                val r = withContext(Dispatchers.IO) { ZipCreator.create(sources, destDir, name.text) { d, t -> step = ZStep.Working(d, t) } }
                created = r.zip
                ZStep.Done(r)
            } catch (e: CancellationException) { ZStep.Failed("Cancelled. The unfinished ZIP was removed.") }
            catch (e: ZipCreator.ZipCreateError) { ZStep.Failed(e.message ?: "Couldn't create the ZIP") }
            catch (e: SecurityException) { ZStep.Failed("Nova Files isn't allowed to write here. Allow All files access, or choose another folder.") }
            catch (e: Exception) { ZStep.Failed("Couldn't create the ZIP: ${e.message ?: e.javaClass.simpleName}") }
            job = null
        }
    }

    val working = step is ZStep.Working
    Dialog(onDismissRequest = { if (!working) onDismiss(created) }, properties = DialogProperties(dismissOnBackPress = !working, dismissOnClickOutside = !working)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.FolderZip, null, tint = Spectrum.Archive); Spacer(Modifier.width(12.dp))
                    Text("Compress to ZIP", style = MaterialTheme.typography.titleLarge)
                }
                when (val s = step) {
                    ZStep.Name -> {
                        Muted(if (sources.size == 1) sources[0].name else "${sources.size} items", maxLines = 2)
                        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().dpadEscape { name }, singleLine = true,
                            label = { Text("ZIP name") }, suffix = { Text(".zip") })
                        Muted("Saved in ${destDir.name.ifEmpty { "this folder" }}. If the name is taken, a number is added.", maxLines = 2)
                        NovaButton("Compress", Icons.Rounded.Archive, Modifier.fillMaxWidth(), primary = true, enabled = name.text.isNotBlank()) { start() }
                        NovaButton("Cancel", null, Modifier.fillMaxWidth()) { onDismiss(null) }
                    }
                    is ZStep.Working -> {
                        Text("Compressing…", style = MaterialTheme.typography.titleSmall)
                        if (s.total > 0) LinearProgressIndicator(progress = { (s.done.toFloat() / s.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth(), color = Spectrum.Archive)
                        else LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Archive)
                        Muted(if (s.total > 0) "${fmtSize(s.done)} of ${fmtSize(s.total)}" else "Preparing…", maxLines = 1)
                        NovaButton("Cancel", Icons.Rounded.Close, Modifier.fillMaxWidth()) { job?.cancel() }
                    }
                    is ZStep.Done -> {
                        Text("Created ${s.r.zip.name}", style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Muted("${s.r.files} file${if (s.r.files == 1) "" else "s"} · ${fmtSize(s.r.bytesIn)} → ${fmtSize(s.r.zip.length())}", maxLines = 1)
                        if (s.r.skipped > 0) Muted("${s.r.skipped} item${if (s.r.skipped == 1) " was" else "s were"} skipped (links or files that couldn't be read).", maxLines = 3)
                        NovaButton("Show in folder", Icons.Rounded.FolderOpen, Modifier.fillMaxWidth(), primary = true) { onOpenFolder(s.r.zip.parentFile ?: destDir) }
                        NovaButton("Close", null, Modifier.fillMaxWidth()) { onDismiss(created) }
                    }
                    is ZStep.Failed -> {
                        Muted(s.message, maxLines = 4)
                        NovaButton("Close", null, Modifier.fillMaxWidth()) { onDismiss(null) }
                    }
                }
            }
        }
    }
}
