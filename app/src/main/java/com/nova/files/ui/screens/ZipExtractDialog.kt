package com.nova.files.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.nova.files.AppContainer
import com.nova.files.core.ZipExtractor
import com.nova.files.core.fmtSize
import com.nova.files.ui.components.Muted
import com.nova.files.ui.components.NovaButton
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** What to extract: a zip on this device, or one opened from another app. */
sealed class ZipSource {
    abstract val name: String
    data class Local(val file: File) : ZipSource() { override val name: String get() = file.name }
    class External(override val name: String, val size: Long, val dest: File, val open: () -> InputStream) : ZipSource()
}

fun isZip(f: File) = f.isFile && f.name.endsWith(".zip", ignoreCase = true)

private sealed class Step {
    object Choose : Step()
    data class Working(val done: Long, val total: Long) : Step()
    data class Done(val result: ZipExtractor.Result) : Step()
    data class Failed(val message: String) : Step()
}

@Composable
fun ZipExtractDialog(
    c: AppContainer,
    source: ZipSource,
    onDismiss: () -> Unit,
    onOpenFolder: (File) -> Unit,
    onOpenElsewhere: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(Step.Choose) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun start(intoNewFolder: Boolean) {
        step = Step.Working(0, 0)
        job = scope.launch {
            step = try {
                val r = withContext(Dispatchers.IO) {
                    when (source) {
                        is ZipSource.Local -> ZipExtractor.extract(source.file, source.file.parentFile!!, intoNewFolder) { d, t -> step = Step.Working(d, t) }
                        is ZipSource.External -> ZipExtractor.extract(source.open, source.name, source.size, source.dest) { d, _ -> step = Step.Working(d, 0) }
                    }
                }
                Step.Done(r)
            } catch (e: CancellationException) { Step.Failed("Extraction cancelled. Nothing was left behind.") }
            catch (e: ZipExtractor.ZipError) { Step.Failed(e.message ?: "Couldn't extract") }
            catch (e: SecurityException) { Step.Failed("Nova Files isn't allowed to write here. Allow All files access, or extract somewhere else.") }
            catch (e: Exception) { Step.Failed("Couldn't extract: ${e.message ?: "unknown error"}") }
            job = null
        }
    }

    val working = step is Step.Working
    Dialog(onDismissRequest = { if (!working) onDismiss() }, properties = DialogProperties(dismissOnBackPress = !working, dismissOnClickOutside = !working)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.FolderZip, null, tint = Spectrum.Archive)
                    Spacer(Modifier.width(12.dp))
                    Text(source.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                when (val s = step) {
                    Step.Choose -> {
                        val folder = ZipExtractor.folderNameFor(source.name)
                        when (source) {
                            is ZipSource.Local -> {
                                Muted("${fmtSize(source.file.length())} ZIP archive", maxLines = 1)
                                NovaButton("Extract to “$folder” folder", Icons.Rounded.Unarchive, Modifier.fillMaxWidth(), primary = true) { start(true) }
                                NovaButton("Extract here", Icons.Rounded.DriveFileMove, Modifier.fillMaxWidth()) { start(false) }
                            }
                            is ZipSource.External -> {
                                Muted("Files will be extracted to a new “$folder” folder in ${source.dest.name}.", maxLines = 3)
                                NovaButton("Extract", Icons.Rounded.Unarchive, Modifier.fillMaxWidth(), primary = true) { start(true) }
                            }
                        }
                        onOpenElsewhere?.let { NovaButton("Open with another app", Icons.AutoMirrored.Rounded.OpenInNew, Modifier.fillMaxWidth()) { onDismiss(); it() } }
                        NovaButton("Cancel", null, Modifier.fillMaxWidth()) { onDismiss() }
                    }
                    is Step.Working -> {
                        Text("Extracting…", style = MaterialTheme.typography.titleSmall)
                        if (s.total > 0) LinearProgressIndicator(progress = { (s.done.toFloat() / s.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth(), color = Spectrum.Archive)
                        else LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Archive)
                        Muted(if (s.total > 0) "${fmtSize(s.done)} of ${fmtSize(s.total)}" else "${fmtSize(s.done)} extracted", maxLines = 1)
                        NovaButton("Cancel", Icons.Rounded.Close, Modifier.fillMaxWidth()) { job?.cancel() }
                    }
                    is Step.Done -> {
                        val r = s.result
                        Text("Extracted ${r.files} file${if (r.files == 1) "" else "s"} to “${r.target.name}”", style = MaterialTheme.typography.titleSmall)
                        if (r.skipped > 0) Muted("${r.skipped} item${if (r.skipped == 1) " was" else "s were"} skipped because ${if (r.skipped == 1) "its path was" else "their paths were"} unsafe.", maxLines = 3)
                        NovaButton("Open folder", Icons.Rounded.FolderOpen, Modifier.fillMaxWidth(), primary = true) { onOpenFolder(r.target) }
                        NovaButton("Close", null, Modifier.fillMaxWidth()) { onDismiss() }
                    }
                    is Step.Failed -> {
                        Muted(s.message, maxLines = 4)
                        NovaButton("Close", null, Modifier.fillMaxWidth()) { onDismiss() }
                    }
                }
            }
        }
    }
}
