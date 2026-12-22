package com.nova.files.search

import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.files.AppContainer
import com.nova.files.cloud.core.*
import com.nova.files.cloud.db.AccountEntity
import com.nova.files.cloud.db.AuthStatus
import com.nova.files.cloud.transfer.Endpoint
import com.nova.files.cloud.db.TransferKind
import com.nova.files.cloudui.providerIcon
import com.nova.files.core.FileTypes
import com.nova.files.core.fmtSize
import com.nova.files.thumbs.Thumb
import com.nova.files.transfer.protocol.FileSendItem
import com.nova.files.ui.AppState
import com.nova.files.ui.CloudJump
import com.nova.files.ui.PendingSend
import com.nova.files.ui.Tab
import com.nova.files.ui.components.*
import com.nova.files.ui.screens.ConfirmDialog
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Results for one location: this device, or one cloud account. */
private class Group(val key: String, val title: String, val subtitle: String?, val icon: ImageVector, val account: AccountEntity?) {
    val hits = mutableStateListOf<SearchHit>()
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var note by mutableStateOf<String?>(null)
    var hasMore by mutableStateOf(false)
    var permission by mutableStateOf(false)
    var offset = 0
    var cursor: String? = null
}

private const val LOCAL_PAGE = 200

@Composable
fun SearchScreen(c: AppContainer, state: AppState, activity: Activity) {
    val settings by c.settings.settings.collectAsStateWithLifecycle()
    val accounts by c.cloud.accounts.observe().collectAsStateWithLifecycle(emptyList())
    val history by c.searchHistory.items.collectAsStateWithLifecycle()
    val historyOn by c.searchHistory.enabled.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current

    var text by rememberSaveableString()
    var type by remember { mutableStateOf(TypeFilter.ALL) }
    var date by remember { mutableStateOf(DateFilter.ANY) }
    var size by remember { mutableStateOf(SizeFilter.ANY) }
    var sort by remember { mutableStateOf(SearchSort.RELEVANCE) }
    var location by remember { mutableStateOf<String?>(null) }
    var content by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<String?>(null) }
    var actionsFor by remember { mutableStateOf<SearchHit?>(null) }
    var confirmDelete by remember { mutableStateOf<SearchHit?>(null) }
    var zipFor by remember { mutableStateOf<File?>(null) }
    // Multi-select: started from "Select" in the long-press menu.
    var selected by remember { mutableStateOf<Map<String, SearchHit>>(emptyMap()) }
    var confirmBulkDelete by remember { mutableStateOf(false) }
    var uploadFiles by remember { mutableStateOf<List<File>?>(null) }
    androidx.activity.compose.BackHandler(enabled = selected.isNotEmpty()) { selected = emptyMap() }
    val groups = remember { mutableStateListOf<Group>() }
    val sessions = remember { mutableStateMapOf<String, AccountSession>() }
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { field.requestFocus() } }

    // Only accounts whose provider can search (WebDAV has no standard search).
    val searchable = accounts.filter { a -> runCatching { ProviderId.valueOf(a.providerId) }.getOrNull()?.let { c.cloud.accounts.provider(it) }?.let { Operation.SEARCH in it.capabilities } == true }
    val request = SearchRequest(text, type, date, size, sort, location, content, settings.showHidden)
    val accountKey = searchable.joinToString { it.id + it.authStatus }

    suspend fun session(a: AccountEntity) = sessions[a.id] ?: c.cloud.accounts.session(a.id).also { sessions[a.id] = it }

    suspend fun loadLocal(g: Group, r: SearchRequest, first: Boolean) {
        g.loading = true
        try {
            g.permission = !c.localSearch.hasAccess()
            val page = c.localSearch.search(r, g.offset, LOCAL_PAGE)
            g.hits.addAll(page.hits.filter { h -> g.hits.none { it.key == h.key } })
            g.offset += LOCAL_PAGE; g.hasMore = page.hasMore
            if (first && !g.permission) {
                val extra = c.localSearch.unindexedVolumes()
                if (extra.isNotEmpty()) {
                    g.note = "Also searching ${extra.joinToString { it.label }} (not indexed by Android)…"
                    val more = c.localSearch.searchUnindexed(r)
                    val merged = (g.hits + more.hits.filter { h -> g.hits.none { it.key == h.key } })
                    g.hits.clear(); g.hits.addAll(LocalSearch.sortHits(merged, r.sort))
                    g.note = if (more.hasMore) "Showing the first matches from ${extra.joinToString { it.label }}. Refine your search to narrow them." else null
                }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { g.error = "Couldn't search this device" }
        finally { g.loading = false }
    }

    suspend fun loadCloud(g: Group, r: SearchRequest) {
        val a = g.account ?: return
        val pid = ProviderId.valueOf(a.providerId)
        val adapter = c.cloud.accounts.provider(pid) ?: return
        if (a.authStatus != AuthStatus.OK) { g.error = "Sign-in expired. Reconnect this account in Cloud to search it."; return }
        if (Operation.SEARCH !in adapter.capabilities) { g.error = "${pid.label} doesn't support search"; return }
        val spec = r.cloudSpec(System.currentTimeMillis())
        if (!spec.hasText && pid == ProviderId.DROPBOX) { g.note = "Type a name to search Dropbox."; return }
        g.loading = true
        try {
            val page = adapter.searchAdvanced(session(a), spec, g.cursor)
            val now = System.currentTimeMillis()
            val hits = page.items.filter { SearchMatch.accepts(it.name, it.isFolder, it.size, it.modified, r, now, contentMatch = r.content) }
                .map { f -> SearchHit("${a.id}/${f.id}", f.name, f.isFolder, f.size, f.modified, cloudWhere(f, a), cloud = f, score = SearchMatch.score(f.name, f.isFolder, f.modified, r.query, now)) }
            val merged = g.hits + hits.filter { h -> g.hits.none { it.key == h.key } }
            g.hits.clear(); g.hits.addAll(LocalSearch.sortHits(merged, r.sort))
            g.cursor = page.nextCursor; g.hasMore = page.nextCursor != null
            g.error = null
        } catch (e: CancellationException) { throw e } catch (e: CloudException) {
            if (e is CloudException.AuthRequired || e is CloudException.CredentialsUnavailable) c.cloud.accounts.markNeedsReconnect(a.id)
            g.error = if (e is CloudException.Network) "Couldn't reach ${pid.label}. Check your connection." else e.userMessage
        } catch (e: Exception) { g.error = "Couldn't reach ${pid.label}. Check your connection." }
        finally { g.loading = false }
    }

    // Debounced search; changing the query or a filter cancels the previous search.
    LaunchedEffect(request, accountKey) {
        groups.clear()
        selected = emptyMap()
        if (!request.isActive) return@LaunchedEffect
        delay(350)
        val list = buildList {
            if (request.includes(SearchRequest.DEVICE)) add(Group(SearchRequest.DEVICE, "This device", null, Icons.Rounded.PhoneAndroid, null))
            searchable.filter { request.includes(it.id) }.forEach { a ->
                val pid = ProviderId.valueOf(a.providerId)
                add(Group(a.id, pid.label, a.email ?: a.displayName, providerIcon(pid), a))
            }
        }
        groups.addAll(list)
        // Cloud searches need at least two characters, to avoid a request on every short prefix.
        val cloudOk = request.query.isEmpty || request.raw.trim().length >= 2
        coroutineScope {
            list.forEach { g ->
                if (g.account == null) launch { loadLocal(g, request, true) }
                else if (cloudOk) launch { loadCloud(g, request) } else g.note = "Keep typing to search ${g.title}."
            }
        }
    }

    fun rememberQuery(q: String) { if (q.isNotBlank()) c.searchHistory.add(q) }

    fun open(h: SearchHit) {
        rememberQuery(text)
        val f = h.file
        val cf = h.cloud
        when {
            f != null && h.isDir -> { state.showSearch = false; state.openFolder(f) }
            f != null && com.nova.files.ui.screens.isZip(f) -> zipFor = f
            f != null -> c.files.open(f)?.let { c.transfers.toast(it) }
            cf != null && cf.isFolder -> { state.cloudJump = CloudJump(cf.accountId, cf.id, cf.name); state.cloudAccount = cf.accountId; state.tab = Tab.CLOUD; state.showSearch = false }
            cf != null -> actionsFor = h
        }
    }

    fun downloadCloud(cf: CloudFile, export: ExportFormat?) = scope.launch {
        val dest = c.transfers.downloadRoot()
        val name = if (export != null) "${cf.name}.${export.extension}" else cf.name
        c.cloud.queue.enqueue(TransferKind.COPY, Endpoint.Cloud(cf.accountId, cf.providerId.name, fileId = cf.id, revision = cf.revision, exportMime = export?.mimeType),
            Endpoint.Local(dest.path), name, if (export == null) cf.size else null, ConflictPolicy.KEEP_BOTH, resumable = export == null)
        c.cloud.startQueued(ctx)
        c.transfers.toast("Downloading $name to ${dest.name} – progress in Cloud › Transfers")
    }

    fun showCloudFolder(cf: CloudFile) = scope.launch {
        val (folderId, name) = when (cf.providerId) {
            ProviderId.DROPBOX -> {
                val parent = cf.extra["path"]?.substringBeforeLast('/', "").orEmpty()
                val label = cf.extra["pathDisplay"]?.substringBeforeLast('/', "")?.substringAfterLast('/').orEmpty()
                (parent.ifEmpty { null }) to label.ifEmpty { "Dropbox" }
            }
            else -> {
                val pid = cf.parentId
                val acct = accounts.firstOrNull { it.id == cf.accountId }
                val label = if (pid == null || acct == null) null else runCatching {
                    c.cloud.accounts.provider(cf.providerId)?.metadata(session(acct), pid)?.name
                }.getOrNull()
                pid to (label ?: "Folder")
            }
        }
        state.cloudJump = CloudJump(cf.accountId, folderId, name)
        state.cloudAccount = cf.accountId; state.tab = Tab.CLOUD; state.showSearch = false
    }

    Column(Modifier.fillMaxSize()) {
        // Search field
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            placeholder = { Text("Search files, folders, .pdf, \"exact phrase\"") },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = { if (text.isNotEmpty()) IconButton(onClick = { text = "" }) { Icon(Icons.Rounded.Close, "Clear search") } },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { rememberQuery(text) }),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).focusRequester(field),
        )
        // Filters
        val locLabel = when (location) {
            null -> "Everywhere"; SearchRequest.DEVICE -> "This device"
            else -> searchable.firstOrNull { it.id == location }?.let { (it.email ?: it.displayName) } ?: "Everywhere"
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChipBtn(type.label, Icons.Rounded.Category, type != TypeFilter.ALL) { picker = "type" } }
            item { FilterChipBtn(locLabel, Icons.Rounded.Storage, location != null) { picker = "location" } }
            item { FilterChipBtn(date.label, Icons.Rounded.Event, date != DateFilter.ANY) { picker = "date" } }
            item { FilterChipBtn(size.label, Icons.Rounded.DataUsage, size != SizeFilter.ANY) { picker = "size" } }
            item { FilterChipBtn("Sort: ${sort.label}", Icons.AutoMirrored.Rounded.Sort, sort != SearchSort.RELEVANCE) { picker = "sort" } }
            item { FilterChipBtn("Search inside files", Icons.Rounded.ManageSearch, content) { content = !content } }
        }
        Spacer(Modifier.height(6.dp))
        if (selected.isNotEmpty()) {
            val hits = selected.values.toList()
            val localFiles = hits.mapNotNull { it.file }
            val localPlain = hits.filter { it.file != null && !it.isDir }.mapNotNull { it.file }
            val cloudFiles = hits.mapNotNull { it.cloud }.filter { !it.isFolder && it.kind != ItemKind.SPECIAL }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                item { Text("${selected.size} selected", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(end = 6.dp)) }
                if (localFiles.isNotEmpty()) item { NovaButton("Send", Icons.Rounded.Send, primary = true, color = Spectrum.Transfer) {
                    rememberQuery(text)
                    scope.launch(Dispatchers.IO) {
                        val items = FileSendItem.expand(localFiles)
                        state.showSearch = false
                        state.pendingSend = PendingSend(items, localFiles.map { it.absolutePath }, if (localFiles.size == 1) localFiles[0].name else "${localFiles.size} items")
                    }
                } }
                if (localPlain.isNotEmpty() && !c.profile.isTv) item { NovaButton("Share", Icons.Rounded.Share) { c.files.share(localPlain)?.let { c.transfers.toast(it) } } }
                if (localPlain.isNotEmpty()) item { NovaButton("Upload", Icons.Rounded.CloudUpload) { uploadFiles = localPlain } }
                if (cloudFiles.isNotEmpty()) item { NovaButton("Download", Icons.Rounded.Download) {
                    rememberQuery(text)
                    cloudFiles.forEach { cf -> downloadCloud(cf, if (cf.kind == ItemKind.NATIVE_DOCUMENT) cf.exportFormats.firstOrNull() else null) }
                    selected = emptyMap()
                } }
                item { NovaButton("Delete", Icons.Rounded.Delete, color = Spectrum.Danger) { confirmBulkDelete = true } }
                item { NovaButton("All", Icons.Rounded.SelectAll) { selected = groups.flatMap { it.hits }.associateBy { it.key } } }
                item { NovaIconButton(Icons.Rounded.Close, "Clear selection") { selected = emptyMap() } }
            }
            Spacer(Modifier.height(6.dp))
        }

        Box(Modifier.weight(1f)) {
            if (!request.isActive) {
                HistoryPanel(history, historyOn, onPick = { text = it }, onRemove = { c.searchHistory.remove(it) },
                    onClear = { c.searchHistory.clear() }, onToggle = { c.searchHistory.setEnabled(it) })
            } else {
                val total = groups.sumOf { it.hits.size }
                val busy = groups.any { it.loading } || groups.isEmpty()
                LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (content) item { Muted("Inside files: Google Drive searches file contents. Dropbox does on some plans. Files on this device are matched by name only.", maxLines = 3) }
                    if (!busy && total == 0 && groups.none { it.error != null || it.permission }) item {
                        EmptyState(Icons.Rounded.SearchOff, "No results", "Try fewer words, a shorter name, or different filters.")
                    }
                    groups.forEach { g ->
                        item(key = "h-" + g.key) { GroupHeader(g) }
                        if (g.permission) item(key = "p-" + g.key) {
                            NovaCard(accent = Spectrum.Downloads, onClick = { if (!c.files.requestAllFilesAccess(activity)) c.transfers.toast("Grant All files access with ADB: ${c.files.adbGrantCommand}") }) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Lock, null, tint = Spectrum.Downloads)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("Limited storage access", style = MaterialTheme.typography.titleSmall)
                                        Muted("Allow All files access so search can see all your storage. Until then only some files can be found.", maxLines = 3)
                                    }
                                    Text("Grant", color = Spectrum.Downloads, style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                        g.error?.let { e -> item(key = "e-" + g.key) { Muted(e, Modifier.padding(start = 4.dp, bottom = 4.dp), 3) } }
                        g.note?.let { n -> item(key = "n-" + g.key) { Muted(n, Modifier.padding(start = 4.dp, bottom = 4.dp), 3) } }
                        items(g.hits, key = { "r-" + g.key + it.key }) { h ->
                            fun toggle() { selected = if (h.key in selected) selected - h.key else selected + (h.key to h) }
                            ResultRow(c, h, g.account?.let { sessions[it.id] }, h.key in selected,
                                onClick = { if (selected.isNotEmpty()) toggle() else open(h) },
                                onMore = { if (selected.isNotEmpty()) toggle() else actionsFor = h })
                        }
                        if (g.hasMore) item(key = "m-" + g.key) {
                            NovaButton(if (g.loading) "Loading…" else "Show more from ${g.title}", Icons.Rounded.ExpandMore, Modifier.fillMaxWidth(), enabled = !g.loading) {
                                scope.launch { if (g.account == null) loadLocal(g, request, false) else loadCloud(g, request) }
                            }
                        }
                        if (!g.loading && g.hits.isEmpty() && g.error == null && g.note == null && !g.permission) item(key = "z-" + g.key) { Muted("No matches", Modifier.padding(start = 4.dp, bottom = 4.dp)) }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ dialogs
    when (picker) {
        "type" -> ChoiceDialog("File type", TypeFilter.entries.map { it.label }, type.ordinal, { picker = null }) { type = TypeFilter.entries[it] }
        "date" -> ChoiceDialog("Modified", DateFilter.entries.map { it.label }, date.ordinal, { picker = null }) { date = DateFilter.entries[it] }
        "size" -> ChoiceDialog("Size", SizeFilter.entries.map { it.label }, size.ordinal, { picker = null }) { size = SizeFilter.entries[it] }
        "sort" -> ChoiceDialog("Sort by", SearchSort.entries.map { it.label }, sort.ordinal, { picker = null }) { sort = SearchSort.entries[it] }
        "location" -> {
            val keys = listOf<String?>(null, SearchRequest.DEVICE) + searchable.map { it.id }
            val labels = listOf("Everywhere", "This device") + searchable.map { "${ProviderId.valueOf(it.providerId).label} · ${it.email ?: it.displayName}" }
            ChoiceDialog("Search in", labels, keys.indexOf(location).coerceAtLeast(0), { picker = null }) { location = keys[it] }
        }
    }

    actionsFor?.let { h ->
        val f = h.file; val cf = h.cloud
        Dialog(onDismissRequest = { actionsFor = null }) {
            Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
                Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(h.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Muted(h.where, maxLines = 2)
                    @Composable fun act(label: String, icon: ImageVector, primary: Boolean = false, color: androidx.compose.ui.graphics.Color? = null, block: () -> Unit) =
                        NovaButton(label, icon, Modifier.fillMaxWidth(), primary = primary, color = color) { actionsFor = null; block() }
                    act("Select", Icons.Rounded.Checklist) { selected = mapOf(h.key to h) }
                    if (f != null) {
                        act(if (h.isDir) "Open folder" else "Open", Icons.Rounded.OpenInNew, primary = true) { open(h) }
                        if (!h.isDir) act("Show in folder", Icons.Rounded.FolderOpen) { f.parentFile?.let { state.showSearch = false; state.openFolder(it) } }
                        act("Send to a device", Icons.Rounded.Send) {
                            rememberQuery(text)
                            scope.launch(Dispatchers.IO) {
                                val items = FileSendItem.expand(listOf(f))
                                state.showSearch = false
                                state.pendingSend = PendingSend(items, listOf(f.absolutePath), f.name)
                            }
                        }
                        if (!h.isDir && !c.profile.isTv) act("Share", Icons.Rounded.Share) { c.files.share(listOf(f))?.let { c.transfers.toast(it) } }
                        if (!h.isDir) act("Upload to cloud", Icons.Rounded.CloudUpload) { picker = "upload:" + f.absolutePath }
                        act("Delete", Icons.Rounded.Delete, color = Spectrum.Danger) { confirmDelete = h }
                    } else if (cf != null) {
                        if (cf.isFolder) act("Open folder", Icons.Rounded.FolderOpen, primary = true) { open(h) }
                        else when (cf.kind) {
                            ItemKind.NATIVE_DOCUMENT -> cf.exportFormats.forEachIndexed { i, fmt -> act("Download as ${fmt.label}", Icons.Rounded.Download, primary = i == 0) { rememberQuery(text); downloadCloud(cf, fmt) } }
                            ItemKind.SPECIAL -> Muted(cf.extra["note"] ?: "This item can't be downloaded", maxLines = 3)
                            else -> act("Download to this device", Icons.Rounded.Download, primary = true) { rememberQuery(text); downloadCloud(cf, null) }
                        }
                        act("Show in folder", Icons.Rounded.FolderOpen) { rememberQuery(text); showCloudFolder(cf) }
                    }
                    NovaButton("Close", null, Modifier.fillMaxWidth()) { actionsFor = null }
                }
            }
        }
    }

    picker?.takeIf { it.startsWith("upload:") }?.let { p ->
        com.nova.files.cloudui.UploadToCloudDialog(c, state, listOf(File(p.removePrefix("upload:")))) { picker = null }
    }

    zipFor?.let { z ->
        com.nova.files.ui.screens.ZipExtractDialog(c, com.nova.files.ui.screens.ZipSource.Local(z), onDismiss = { zipFor = null },
            onOpenFolder = { d -> zipFor = null; state.openFolder(d) },
            onOpenElsewhere = { c.files.open(z)?.let { c.transfers.toast(it) } })
    }

    uploadFiles?.let { files ->
        com.nova.files.cloudui.UploadToCloudDialog(c, state, files) { uploadFiles = null; selected = emptyMap() }
    }

    if (confirmBulkDelete) {
        val hits = selected.values.toList()
        val cloudCount = hits.count { it.cloud != null }
        ConfirmDialog("Delete ${hits.size} item${if (hits.size == 1) "" else "s"}?",
            (if (hits.any { it.file != null }) "Files and folders on this device go to the Recycle bin, where you can restore them. " else "") +
                (if (cloudCount > 0) "$cloudCount cloud item${if (cloudCount == 1) "" else "s"} will be deleted from the cloud (Google Drive moves them to its bin). " else "") +
                "",
            "Delete", { confirmBulkDelete = false }) {
            confirmBulkDelete = false
            scope.launch {
                val gone = HashSet<String>()
                val local = hits.filter { it.file != null }
                if (local.isNotEmpty()) c.files.recycle(local.map { it.file!! })
                local.forEach { h -> if (h.file?.exists() == false) gone += h.key }
                for (h in hits) {
                    val cf = h.cloud ?: continue
                    val acct = accounts.firstOrNull { it.id == cf.accountId }
                    val adapter = c.cloud.accounts.provider(cf.providerId)
                    if (acct != null && adapter != null && runCatching { adapter.delete(session(acct), cf) }.isSuccess) gone += h.key
                }
                val ok = gone.size; val failed = hits.size - ok
                groups.forEach { g -> g.hits.removeAll { it.key in gone } }
                selected = emptyMap()
                c.transfers.toast("Deleted $ok item${if (ok == 1) "" else "s"}" + if (failed > 0) " · $failed couldn't be deleted" else "")
            }
        }
    }

    confirmDelete?.let { h ->
        val f = h.file ?: return@let
        ConfirmDialog("Delete ${h.name}?", (if (h.isDir) "The folder and everything inside it go to the Recycle bin." else "This file goes to the Recycle bin.") + " You can restore it from there.",
            "Delete", { confirmDelete = null }) {
            confirmDelete = null
            scope.launch {
                c.files.recycle(listOf(f)).onSuccess { r ->
                    if (r.moved > 0) {
                        groups.forEach { g -> g.hits.removeAll { it.key == h.key } }
                        c.transfers.toast("Moved ${h.name} to the Recycle bin")
                    } else c.transfers.toast("Couldn't move ${h.name} to the Recycle bin – delete it from Files instead")
                }.onFailure { c.transfers.toast(it.message ?: "Couldn't delete") }
            }
        }
    }
}

private fun cloudWhere(f: CloudFile, a: AccountEntity): String {
    val acct = a.email ?: a.displayName
    val parent = f.extra["pathDisplay"]?.substringBeforeLast('/', "")?.trim('/')
    return if (!parent.isNullOrEmpty()) "${f.providerId.label} › ${parent.replace("/", " › ")} · $acct" else "${f.providerId.label} · $acct"
}

@Composable
private fun rememberSaveableString(): MutableState<String> = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

@Composable
private fun GroupHeader(g: Group) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(g.icon, null, tint = if (g.account != null) Spectrum.Cloud else Nova.colors.accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(g.title, style = MaterialTheme.typography.titleSmall)
            g.subtitle?.let { Muted(it, maxLines = 1) }
        }
        if (g.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Nova.colors.accent)
        else Muted("${g.hits.size}${if (g.hasMore) "+" else ""}")
    }
}

@Composable
private fun ResultRow(c: AppContainer, h: SearchHit, session: AccountSession?, isSelected: Boolean, onClick: () -> Unit, onMore: () -> Unit) {
    val asFile = h.file ?: File(h.name)
    val thumb: Thumb? = if (h.file != null) {
        val t by rememberThumb(c.thumbs, h.file, h.isDir, h.modified ?: 0, h.size ?: 0, 40.dp); t
    } else h.cloud?.let { cloudThumb(c, it, session) }
    val category = FileTypes.category(h.name, h.isDir)
    NovaCard(onClick = onClick, onLongClick = onMore, selected = isSelected, padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp), shape = RoundedCornerShape(16.dp),
        accent = if (h.cloud != null) Spectrum.Cloud else Spectrum.forCategory(category)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileThumb(asFile, h.isDir, thumb, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(h.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                val meta = listOfNotNull(
                    if (h.isDir) "Folder" else (h.name.substringAfterLast('.', "").uppercase().takeIf { it.isNotEmpty() && it.length <= 6 } ?: "File"),
                    h.size?.takeIf { !h.isDir }?.let { fmtSize(it) },
                    h.modified?.takeIf { it > 0 }?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) },
                )
                Muted(meta.joinToString(" · "), maxLines = 1)
                Muted(h.where, maxLines = 1)
            }
            if (isSelected) Icon(Icons.Rounded.CheckCircle, "Selected", tint = Nova.colors.accent)
            else if (Nova.isTv || h.cloud != null) NovaIconButton(Icons.Rounded.MoreVert, "More actions", onClick = onMore)
        }
    }
}

@Composable
private fun cloudThumb(c: AppContainer, f: CloudFile, session: AccountSession?): Thumb? {
    val adapter = remember(f.providerId) { c.cloud.accounts.provider(f.providerId) } ?: return null
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }.coerceIn(48, 256)
    val canThumb = adapter.canExecute(f, Operation.THUMBNAIL).allowed
    val key = remember(f.accountId, f.id, f.revision, px) { c.thumbs.cloudKey(f.accountId, f.id, f.revision, px) }
    val t by produceState<Thumb?>(c.thumbs.peekCloud(key), key, session) {
        if (canThumb && value == null && session != null) value = c.thumbs.loadCloud(key, px, fill = true) { adapter.thumbnail(session, f, px) }
    }
    return t
}

@Composable
private fun FilterChipBtn(label: String, icon: ImageVector, active: Boolean, onClick: () -> Unit) =
    NovaButton(label, icon, primary = active, onClick = onClick)

@Composable
private fun ChoiceDialog(title: String, options: List<String>, selected: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                options.forEachIndexed { i, o -> NovaButton(o, null, Modifier.fillMaxWidth(), primary = i == selected) { onPick(i); onDismiss() } }
            }
        }
    }
}

@Composable
private fun HistoryPanel(history: List<String>, enabled: Boolean, onPick: (String) -> Unit, onRemove: (String) -> Unit, onClear: () -> Unit, onToggle: (Boolean) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
        Muted("Search this device and your connected Google Drive and Dropbox accounts. Use quotes for an exact phrase, or .pdf for a file type.", maxLines = 4)
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recent searches", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (history.isNotEmpty()) TextButton(onClick = onClear) { Text("Clear history") }
        }
        if (!enabled) Muted("Search history is off.")
        else if (history.isEmpty()) Muted("Nothing yet.")
        history.forEach { q ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onPick(q) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.History, null, Modifier.size(18.dp)); Spacer(Modifier.width(10.dp))
                    Text(q, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
                NovaIconButton(Icons.Rounded.Close, "Remove $q") { onRemove(q) }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Save search history", style = MaterialTheme.typography.bodyLarge)
                Muted("Kept on this device only.")
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}
