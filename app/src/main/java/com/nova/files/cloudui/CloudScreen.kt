package com.nova.files.cloudui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nova.files.AppContainer
import com.nova.files.cloud.core.ConflictPolicy
import com.nova.files.cloud.core.ProviderId
import com.nova.files.cloud.db.AccountEntity
import com.nova.files.cloud.db.AuthStatus
import com.nova.files.cloud.db.ConnectionStatus
import com.nova.files.cloud.accounts.StorageLevel
import com.nova.files.cloud.db.TransferEntity
import com.nova.files.cloud.db.TransferKind
import com.nova.files.cloud.db.TransferState
import com.nova.files.cloud.transfer.Endpoint
import com.nova.files.core.fmtSize
import com.nova.files.ui.AppState
import com.nova.files.ui.components.*
import com.nova.files.ui.screens.ConfirmDialog
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Cloud section: the single account centre plus the shared transfer queue (cloud, local and wireless).
 * Phase 1 ships no providers, so "add account" is honestly marked as coming rather than faked.
 */
@Composable
fun CloudScreen(c: AppContainer, state: AppState) {
    val accounts by c.cloud.accounts.observe().collectAsStateWithLifecycle(emptyList())
    val transfers by c.cloud.queue.observe().collectAsStateWithLifecycle(emptyList())
    val live by c.cloud.engine.live.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var removing by remember { mutableStateOf<AccountEntity?>(null) }
    var adding by remember { mutableStateOf(false) }
    var webdav by remember { mutableStateOf<Pair<Boolean, AccountEntity?>?>(null) }
    val available = c.cloud.accounts.availableProviders

    var filter by remember { mutableStateOf("all") }   // all | active | history
    var checking by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun check(a: AccountEntity, report: Boolean) {
        checking = checking + a.id
        val h = c.cloud.accounts.checkHealth(a.id)
        checking = checking - a.id
        if (report) c.transfers.toast(when (h.kind) {
            com.nova.files.cloud.accounts.AccountHealth.Kind.OK -> "${a.displayName} is working"
            else -> "${a.displayName}: ${h.message ?: "couldn't check"}"
        })
    }

    // Account health: quietly re-check signed-in accounts not checked in the last 30 minutes, one at a time.
    LaunchedEffect(Unit) {
        val due = c.cloud.accounts.dueForCheck(c.cloud.accounts.all())
        for (a in due) check(a, report = false)
    }

    state.cloudAccount?.let { id ->
        val acct = accounts.firstOrNull { it.id == id }
        if (acct != null) { key(acct.id) { CloudBrowserScreen(c, state, acct) }; return }
        if (accounts.isNotEmpty()) state.cloudAccount = null
    }

    fun signIn(p: ProviderId, reconnect: String? = null) {
        // WebDAV uses the server's own username and password, entered in Nova Files.
        if (p == ProviderId.WEBDAV) { webdav = true to accounts.firstOrNull { it.id == reconnect }; return }
        scope.launch { c.cloud.auth.begin(ctx, p, reconnect)?.let { c.transfers.toast(it) } }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { SectionTitle("Cloud accounts", trailing = { if (available.isNotEmpty()) NovaButton("Add account", Icons.Rounded.Add, primary = true, color = Spectrum.Cloud) { adding = true } }) }
        if (accounts.isEmpty()) item {
            NovaCard(accent = Spectrum.Cloud) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CategoryBadge(Icons.Rounded.CloudQueue, Spectrum.Cloud, 48.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("No cloud accounts connected", style = MaterialTheme.typography.titleMedium)
                        Muted(if (available.isEmpty()) "No cloud providers are configured in this build."
                              else "Add an account to browse, upload and download cloud files. You can connect several accounts from the same provider.", maxLines = 3)
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("Planned providers", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(6.dp))
                ProviderId.entries.forEach { p ->
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(providerIcon(p), null, tint = Nova.colors.muted, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(p.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        if (p in available) NovaButton("Connect", null) { signIn(p) } else Pill(plannedPhase(p), Nova.colors.muted)
                    }
                }
            }
        }
        val measured = accounts.filter { (it.quotaTotal ?: 0) > 0 }
        if (measured.size >= 2) item {
            val used = measured.sumOf { it.quotaUsed ?: 0 }; val total = measured.sumOf { it.quotaTotal ?: 0 }
            NovaCard(accent = Spectrum.Cloud, padding = PaddingValues(14.dp)) {
                Text("All cloud storage", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                GradientProgress(used.toFloat() / total)
                Spacer(Modifier.height(4.dp))
                Muted("${fmtSize(used)} of ${fmtSize(total)} used across ${measured.size} accounts" +
                    if (measured.size < accounts.size) " (${accounts.size - measured.size} don't report storage)" else "", maxLines = 2)
            }
        }
        items(accounts, key = { it.id }) { a ->
            AccountCard(a, checking = a.id in checking,
                onOpen = { state.cloudAccount = a.id },
                onReconnect = { signIn(ProviderId.valueOf(a.providerId), a.id) },
                onRefresh = { scope.launch { check(a, report = true) } },
                onRemove = { removing = a })
        }

        item {
            SectionTitle("Transfers", trailing = {
                if (transfers.any { it.state.finished }) NovaButton("Clear finished", null) { scope.launch { c.cloud.queue.clearFinished() } }
            })
        }
        if (transfers.isEmpty()) item { Muted("Transfers to and from this device appear here and survive app restarts.") }
        else item {
            val active = transfers.count { !it.state.finished }; val done = transfers.size - active
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NovaButton("All (${transfers.size})", null, primary = filter == "all", color = Spectrum.Transfer) { filter = "all" }
                NovaButton("Active ($active)", null, primary = filter == "active", color = Spectrum.Transfer) { filter = "active" }
                NovaButton("History ($done)", Icons.Rounded.History, primary = filter == "history", color = Spectrum.Transfer) { filter = "history" }
            }
        }
        val shown = when (filter) { "active" -> transfers.filter { !it.state.finished }; "history" -> transfers.filter { it.state.finished }; else -> transfers }
        if (transfers.isNotEmpty() && shown.isEmpty()) item { Muted(if (filter == "active") "Nothing in progress." else "No finished transfers yet.") }
        items(shown, key = { it.id }) { t ->
            TransferRow(t, live[t.id]?.bytes ?: t.bytesDone, live[t.id]?.bytesPerSecond ?: 0L, accounts,
                onPause = { c.cloud.engine.pause(t.id) },
                onResume = { scope.launch { c.cloud.queue.setState(t.id, TransferState.QUEUED, null); c.cloud.startQueued(ctx) } },
                onCancel = { scope.launch { c.cloud.engine.cancel(t.id); if (t.state != TransferState.RUNNING) c.cloud.queue.setState(t.id, TransferState.CANCELLED, "Cancelled") } },
                onResolve = { policy -> scope.launch { c.cloud.queue.update(t.copy(conflictPolicy = policy.name, state = TransferState.QUEUED, error = null)); c.cloud.startQueued(ctx) } },
                onOpen = { path -> state.openFolder(File(path)) })
        }
        item { Spacer(Modifier.height(40.dp)) }
    }

    if (adding) androidx.compose.ui.window.Dialog(onDismissRequest = { adding = false }) {
        Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp), color = Nova.colors.surface) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Add a cloud account", style = MaterialTheme.typography.titleLarge)
                Muted("Google Drive and Dropbox: you sign in on their own page, so Nova Files never sees your password. WebDAV: you enter your server's address and password, stored encrypted on this device.", maxLines = 5)
                available.forEach { p ->
                    NovaButton(p.label, providerIcon(p), Modifier.fillMaxWidth()) { adding = false; signIn(p) }
                }
                ProviderId.entries.filter { it !in available }.forEach { p -> Muted("${p.label} – ${plannedPhase(p).lowercase()}") }
                NovaButton("Cancel", null, Modifier.fillMaxWidth()) { adding = false }
            }
        }
    }

    webdav?.let { (_, re) ->
        WebDavSignInDialog(c, re, onDismiss = { webdav = null }, onConnected = { id -> webdav = null; state.cloudAccount = id })
    }

    removing?.let { a ->
        ConfirmDialog("Disconnect ${a.displayName}?",
            "Nova Files will forget this ${providerLabel(a)} account on this device: its stored sign-in and cached folder listings are deleted, and its unfinished transfers are cancelled.\n\nFiles you already downloaded stay on this device. Files in the cloud are not touched. Other accounts are not affected.",
            "Disconnect", { removing = null }) {
            scope.launch {
                val r = c.cloud.accounts.remove(a.id)
                c.transfers.toast("Disconnected ${a.displayName}" + if (r.cancelledTransfers > 0) " · ${r.cancelledTransfers} transfer(s) cancelled" else "")
                removing = null
            }
        }
    }
}

private fun plannedPhase(p: ProviderId) = when (p) {
    ProviderId.GOOGLE_DRIVE, ProviderId.DROPBOX -> "Not configured"
    ProviderId.ONEDRIVE -> "Coming next"
    ProviderId.WEBDAV -> "Available"
    ProviderId.MEGA -> "Under review"
}

internal fun providerIcon(p: ProviderId): ImageVector = when (p) {
    ProviderId.GOOGLE_DRIVE -> Icons.Rounded.AddToDrive
    ProviderId.DROPBOX -> Icons.Rounded.Inventory2
    ProviderId.ONEDRIVE -> Icons.Rounded.Cloud
    ProviderId.MEGA -> Icons.Rounded.Lock
    ProviderId.WEBDAV -> Icons.Rounded.Dns
}

private fun providerLabel(a: AccountEntity) = runCatching { ProviderId.valueOf(a.providerId).label }.getOrDefault(a.providerId)

@Composable
private fun AccountCard(a: AccountEntity, checking: Boolean, onOpen: () -> Unit, onReconnect: () -> Unit, onRefresh: () -> Unit, onRemove: () -> Unit) {
    val p = runCatching { ProviderId.valueOf(a.providerId) }.getOrNull()
    val ok = a.authStatus == AuthStatus.OK
    NovaCard(accent = Spectrum.Cloud, onClick = if (ok) onOpen else onReconnect) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CategoryBadge(p?.let { providerIcon(it) } ?: Icons.Rounded.Cloud, Spectrum.Cloud, 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(a.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Muted(listOfNotNull(providerLabel(a), a.email).joinToString(" · "), maxLines = 1)
            }
            when {
                a.authStatus != AuthStatus.OK -> Pill("Reconnect needed", Spectrum.Downloads)
                checking -> Pill("Checking…", Nova.colors.muted)
                a.connectionStatus == ConnectionStatus.OFFLINE -> Pill("Can't reach", Spectrum.Downloads)
                a.connectionStatus == ConnectionStatus.ERROR -> Pill("Problem", Spectrum.Danger)
                else -> Pill("Connected", Spectrum.Success)
            }
        }
        val total = a.quotaTotal
        if (total != null && total > 0) {
            Spacer(Modifier.height(10.dp))
            GradientProgress((a.quotaUsed ?: 0).toFloat() / total)
            Spacer(Modifier.height(4.dp))
            Muted("${fmtSize(a.quotaUsed ?: 0)} of ${fmtSize(total)} used")
            when (StorageLevel.of(a.quotaUsed, total)) {
                StorageLevel.FULL -> Muted("Storage is full – uploads to this account will fail until space is freed.", maxLines = 2)
                StorageLevel.ALMOST_FULL -> Muted("Almost full – ${fmtSize((total - (a.quotaUsed ?: 0)).coerceAtLeast(0))} left.", maxLines = 2)
                else -> {}
            }
        }
        a.lastSyncAt?.let { Muted("Last synced " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it))) }
        if (!ok) { Spacer(Modifier.height(6.dp)); Muted("Sign-in expired or was revoked. Reconnect to continue – your transfers wait until then.", maxLines = 3) }
        else if (!checking && a.connectionStatus == ConnectionStatus.OFFLINE) { Spacer(Modifier.height(6.dp)); Muted("Couldn't reach ${providerLabel(a)} at the last check – check your connection, then tap Refresh.", maxLines = 3) }
        else if (!checking && a.connectionStatus == ConnectionStatus.ERROR) { Spacer(Modifier.height(6.dp)); Muted("The last check failed. Tap Refresh to try again; if it keeps failing, reconnect the account.", maxLines = 3) }
        Spacer(Modifier.height(10.dp))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ok) NovaButton("Open", Icons.Rounded.FolderOpen, primary = true, color = Spectrum.Cloud, onClick = onOpen)
            else NovaButton("Reconnect", Icons.Rounded.Login, primary = true, color = Spectrum.Downloads, onClick = onReconnect)
            if (ok) NovaButton(if (checking) "Checking…" else "Refresh", Icons.Rounded.Refresh, onClick = { if (!checking) onRefresh() })
            NovaButton("Disconnect", Icons.Rounded.LinkOff, color = Spectrum.Danger, onClick = onRemove)
        }
    }
}

private fun describe(e: Endpoint, accounts: List<AccountEntity>): String = when (e) {
    is Endpoint.Local -> if (e.path.isBlank()) "This device" else "This device · ${File(e.path).name.ifBlank { e.path }}"
    is Endpoint.ContentUri -> "Shared from another app"
    is Endpoint.SafTree -> "Selected folder"
    is Endpoint.Cloud -> accounts.firstOrNull { it.id == e.accountId }?.let { "${providerLabel(it)} · ${it.displayName}" } ?: "Disconnected account"
    is Endpoint.Wireless -> e.deviceName
}

@Composable
private fun TransferRow(
    t: TransferEntity, bytes: Long, rate: Long, accounts: List<AccountEntity>,
    onPause: () -> Unit, onResume: () -> Unit, onCancel: () -> Unit, onResolve: (ConflictPolicy) -> Unit, onOpen: (String) -> Unit,
) {
    val src = runCatching { Endpoint.decode(t.sourceJson) }.getOrNull()
    val dst = runCatching { Endpoint.decode(t.destJson) }.getOrNull()
    val color = when (t.state) {
        TransferState.COMPLETED -> Spectrum.Success
        TransferState.FAILED -> Spectrum.Danger
        TransferState.CANCELLED -> Nova.colors.muted
        TransferState.WAITING_AUTH, TransferState.WAITING_NETWORK, TransferState.PAUSED -> Spectrum.Downloads
        else -> Spectrum.Transfer
    }
    val icon = when (t.kind) {
        TransferKind.WIRELESS_SEND -> Icons.Rounded.Upload
        TransferKind.WIRELESS_RECEIVE -> Icons.Rounded.Download
        else -> if (dst is Endpoint.Cloud) Icons.Rounded.CloudUpload else if (src is Endpoint.Cloud) Icons.Rounded.CloudDownload else Icons.Rounded.SaveAlt
    }
    NovaCard(accent = color, padding = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CategoryBadge(icon, color, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Muted("${src?.let { describe(it, accounts) } ?: "?"}  →  ${dst?.let { describe(it, accounts) } ?: "?"}", maxLines = 1)
            }
            Pill(t.state.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, color)
        }
        val total = t.expectedSize
        if (!t.state.finished && total != null && total > 0) {
            Spacer(Modifier.height(10.dp))
            GradientProgress(bytes.toFloat() / total)
            Spacer(Modifier.height(4.dp))
            Muted("${fmtSize(bytes)} of ${fmtSize(total)}" + if (rate > 0 && t.state == TransferState.RUNNING) " · ${fmtSize(rate)}/s" else "")
        } else if (!t.state.finished && t.state == TransferState.RUNNING) {
            Spacer(Modifier.height(6.dp)); Muted("${fmtSize(bytes)} transferred (total size unknown)")
        }
        t.error?.takeIf { it.isNotBlank() }?.let { Spacer(Modifier.height(6.dp)); Muted(it, maxLines = 3) }
        val copy = t.kind == TransferKind.COPY || t.kind == TransferKind.MOVE
        val conflict = t.state == TransferState.FAILED && t.error?.contains("already exists") == true
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                conflict -> {
                    NovaButton("Keep both", null) { onResolve(ConflictPolicy.KEEP_BOTH) }
                    NovaButton("Replace", null, color = Spectrum.Danger) { onResolve(ConflictPolicy.REPLACE) }
                    NovaButton("Skip", null) { onResolve(ConflictPolicy.SKIP) }
                }
                copy && t.state == TransferState.RUNNING && t.resumable -> {
                    NovaButton("Pause", Icons.Rounded.Pause, onClick = onPause)
                    NovaButton("Cancel", Icons.Rounded.Close, color = Spectrum.Danger, onClick = onCancel)
                }
                copy && t.state in setOf(TransferState.PAUSED, TransferState.WAITING_NETWORK, TransferState.WAITING_AUTH, TransferState.QUEUED) -> {
                    if (t.state != TransferState.QUEUED) NovaButton("Resume", Icons.Rounded.PlayArrow, onClick = onResume)
                    NovaButton("Cancel", Icons.Rounded.Close, color = Spectrum.Danger, onClick = onCancel)
                }
                copy && t.state == TransferState.FAILED -> NovaButton("Retry", Icons.Rounded.Replay, onClick = onResume)
                t.state == TransferState.COMPLETED && dst is Endpoint.Local && dst.path.isNotBlank() -> NovaButton("Open folder", Icons.Rounded.FolderOpen) { onOpen(dst.path) }
                else -> {}
            }
        }
    }
}
