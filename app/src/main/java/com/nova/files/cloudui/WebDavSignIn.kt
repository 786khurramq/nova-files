package com.nova.files.cloudui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.nova.files.AppContainer
import com.nova.files.cloud.auth.Credentials
import com.nova.files.cloud.core.CloudException
import com.nova.files.cloud.core.ProviderId
import com.nova.files.cloud.db.AccountEntity
import com.nova.files.cloud.net.CertInfo
import com.nova.files.cloud.providers.webdav.WebDavConnect
import com.nova.files.ui.components.Muted
import com.nova.files.ui.components.NovaButton
import com.nova.files.ui.theme.Nova
import com.nova.files.ui.theme.Spectrum
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Connect (or reconnect) a WebDAV server: address, username, password. The server is checked before
 * anything is saved; the password is stored encrypted and only ever sent to this exact server.
 */
@Composable
fun WebDavSignInDialog(c: AppContainer, reconnect: AccountEntity?, onDismiss: () -> Unit, onConnected: (String) -> Unit) {
    val prior = remember(reconnect?.id) { reconnect?.configJson?.let { runCatching { JSONObject(it) }.getOrNull() } }
    var url by remember { mutableStateOf(prior?.optString("url").orEmpty()) }
    var user by remember { mutableStateOf(prior?.optString("user").orEmpty()) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var acceptHttp by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf(prior?.optString("pin")?.ifEmpty { null }) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var trust by remember { mutableStateOf<CertInfo?>(null) }
    val scope = rememberCoroutineScope()
    val http = WebDavConnect.isUnencrypted(url)

    fun connect() {
        busy = true; error = null
        scope.launch {
            try {
                when (val r = WebDavConnect.probe(c.cloud.http, url, user, password, pin)) {
                    is WebDavConnect.Result.Connected -> {
                        val acct = c.cloud.accounts.connect(ProviderId.WEBDAV, r.profile, Credentials.Password(user.trim(), password), r.config, expectAccountId = reconnect?.id)
                        r.quota?.let { q -> c.cloud.accounts.updateQuota(acct.id, q.usedBytes, q.totalBytes) }
                        c.transfers.toast("Connected to ${r.profile.email ?: r.profile.displayName}")
                        onConnected(acct.id)
                    }
                    is WebDavConnect.Result.NeedsTrust -> trust = r.cert
                    is WebDavConnect.Result.Failed -> error = r.message
                }
            } catch (e: CloudException) { error = e.userMessage }
            catch (e: Exception) { error = "Couldn't connect (${e.javaClass.simpleName})" }
            busy = false
        }
    }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface, modifier = Modifier.padding(16.dp).widthIn(max = 560.dp)) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(providerIcon(ProviderId.WEBDAV), null, tint = Spectrum.Cloud)
                    Spacer(Modifier.width(10.dp))
                    Text(if (reconnect != null) "Reconnect WebDAV" else "Connect a WebDAV server", style = MaterialTheme.typography.titleLarge)
                }
                Muted("Works with Nextcloud, ownCloud, many home NAS drives and other WebDAV servers.", maxLines = 3)
                OutlinedTextField(url, { url = it; error = null; acceptHttp = false }, Modifier.fillMaxWidth(), enabled = !busy && reconnect == null, singleLine = true,
                    label = { Text("Server address") }, placeholder = { Text("https://cloud.example.com") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(user, { user = it; error = null }, Modifier.fillMaxWidth(), enabled = !busy && reconnect == null, singleLine = true, label = { Text("Username") })
                OutlinedTextField(password, { password = it; error = null }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = { Text("Password or app password") },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { IconButton(onClick = { showPassword = !showPassword }) { Icon(if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, if (showPassword) "Hide password" else "Show password") } })
                if (http) Surface(shape = RoundedCornerShape(16.dp), color = Spectrum.Danger.copy(alpha = 0.12f)) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.LockOpen, null, tint = Spectrum.Danger); Spacer(Modifier.width(8.dp))
                            Text("Unencrypted connection", style = MaterialTheme.typography.titleSmall, color = Spectrum.Danger)
                        }
                        Muted("This address uses http://, so your password and files travel without encryption. Only use it on your own home network. Use https:// if your server supports it.", maxLines = 5)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(acceptHttp, { acceptHttp = it }, enabled = !busy)
                            Text("I understand – connect without encryption", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (pin != null) Muted("Using the server certificate you approved (${pin!!.take(8).uppercase()}…).", maxLines = 2)
                Muted("Your password is stored encrypted on this device and only sent to this server. If your server offers app passwords (Nextcloud does), use one. Uploads restart from the beginning if interrupted – WebDAV has no resumable uploads.", maxLines = 6)
                error?.let { Text(it, color = Spectrum.Danger, style = MaterialTheme.typography.bodyMedium) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Spectrum.Cloud)
                NovaButton(if (busy) "Checking server…" else "Connect", Icons.Rounded.Login, Modifier.fillMaxWidth(), primary = true,
                    enabled = !busy && url.isNotBlank() && user.isNotBlank() && password.isNotEmpty() && (!http || acceptHttp)) { connect() }
                NovaButton("Cancel", null, Modifier.fillMaxWidth(), enabled = !busy) { onDismiss() }
            }
        }
    }

    trust?.let { cert ->
        Dialog(onDismissRequest = { trust = null }) {
            Surface(shape = RoundedCornerShape(28.dp), color = Nova.colors.surface) {
                Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.GppMaybe, null, tint = Spectrum.Downloads); Spacer(Modifier.width(10.dp))
                        Text("Trust this certificate?", style = MaterialTheme.typography.titleLarge)
                    }
                    Muted("No authority Android trusts vouches for this server's certificate" + (if (cert.selfSigned) " (it's self-signed, as is common for home NAS drives)." else "."), maxLines = 4)
                    Muted("Only trust it if this is your own server and the fingerprint below matches the one your server shows. Nova Files will then trust exactly this certificate for this account, and still checks the server name every time.", maxLines = 6)
                    val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
                    CertLine("Issued to", cert.subject)
                    CertLine("Issued by", cert.issuer)
                    CertLine("Valid", "${df.format(Date(cert.validFrom))} – ${df.format(Date(cert.validUntil))}")
                    Text("SHA-256 fingerprint", style = MaterialTheme.typography.labelLarge)
                    Text(cert.fingerprint, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    NovaButton("Trust and connect", Icons.Rounded.VerifiedUser, Modifier.fillMaxWidth(), primary = true) { pin = cert.sha256; trust = null; connect() }
                    NovaButton("Don't trust", null, Modifier.fillMaxWidth()) { trust = null; error = "Not connected: the certificate wasn't trusted." }
                }
            }
        }
    }
}

@Composable
private fun CertLine(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(value, style = MaterialTheme.typography.bodySmall, color = Nova.colors.muted)
    }
}
