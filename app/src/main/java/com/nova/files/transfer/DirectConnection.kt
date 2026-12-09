package com.nova.files.transfer

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.PatternMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.SecureRandom
import kotlin.coroutines.resume

/**
 * Direct device-to-device connection with no router, using Wi-Fi Direct.
 *
 * One device HOSTS: it creates a small private Wi-Fi network (Wi-Fi Direct group) named
 * "DIRECT-NV-xxxx" with an 8-digit password, and shows both plus a QR code. The other device JOINS
 * that network (phone: scan the QR code; TV: type the 8 digits). Nova Files then pairs the two over it,
 * and the normal encrypted transfer works in both directions. Nothing else about transfers changes.
 */
class DirectConnection(private val ctx: Context, private val scope: CoroutineScope, private val transfers: TransferManager) {

    sealed class State {
        object Idle : State()
        data class Working(val message: String) : State()
        data class Hosting(val ssid: String, val password: String, val ownerIp: String, val link: String) : State()
        data class Joined(val ssid: String, val peerName: String?) : State()
        data class Failed(val message: String) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val p2p: WifiP2pManager? by lazy { ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager }
    private var channel: WifiP2pManager.Channel? = null
    private var joinCallback: ConnectivityManager.NetworkCallback? = null
    private val cm get() = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** Hosting needs Wi-Fi Direct; joining needs Android 10+ (or joining the network in Settings). */
    fun canHost() = p2p != null && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
    fun canJoinInApp() = Build.VERSION.SDK_INT >= 29

    /** Runtime permission needed before hosting: "Nearby devices" on Android 13+, location before that. */
    fun hostPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.NEARBY_WIFI_DEVICES else android.Manifest.permission.ACCESS_FINE_LOCATION

    private fun wifiOn() = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled

    // ------------------------------------------------------------------ host

    @SuppressLint("MissingPermission")
    fun host() {
        val mgr = p2p
        if (mgr == null || !canHost()) { _state.value = State.Failed("This device doesn't support Wi-Fi Direct. Let the other device host instead."); return }
        if (!wifiOn()) { _state.value = State.Failed("Turn Wi-Fi on first (it doesn't need to be connected to a router)."); return }
        _state.value = State.Working("Creating the direct network…")
        scope.launch {
            try {
                val ch = channel ?: mgr.initialize(ctx, Looper.getMainLooper(), null).also { channel = it }
                // Leave any earlier group first, so the new name and password apply.
                p2pCall { l -> mgr.removeGroup(ch, l) }
                val ssid = "DIRECT-NV-" + randomCode(4, ALNUM)
                val password = randomCode(8, DIGITS)
                val created = if (Build.VERSION.SDK_INT >= 29) {
                    val cfg = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(password)
                        .enablePersistentMode(false).setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO).build()
                    p2pCall { l -> mgr.createGroup(ch, cfg, l) }
                } else p2pCall { l -> mgr.createGroup(ch, l) }
                if (created != null) { _state.value = State.Failed(reasonText(created)); return@launch }
                // The group needs a moment before its details are available.
                var group: WifiP2pGroup? = null
                repeat(20) { if (group == null) { group = groupInfo(mgr, ch); if (group == null) delay(500) } }
                val g = group ?: run { _state.value = State.Failed("The direct network didn't start. Turn Wi-Fi off and on, then try again."); return@launch }
                val ownerIp = ownerAddress(mgr, ch) ?: "192.168.49.1"
                val name = g.networkName ?: ssid
                val pass = g.passphrase ?: password
                _state.value = State.Hosting(name, pass, ownerIp, link(name, pass, ownerIp))
            } catch (e: SecurityException) {
                _state.value = State.Failed(permissionText())
            } catch (e: Exception) {
                _state.value = State.Failed("Couldn't start the direct network (${e.javaClass.simpleName}).")
            }
        }
    }

    /** QR contents: the network to join plus the usual Nova pairing details (address, port, fingerprint). */
    private fun link(ssid: String, pass: String, ip: String): String {
        val pair = transfers.pairingLink()?.let { Uri.parse(it) }
        val b = Uri.Builder().scheme("nova").authority("direct")
            .appendQueryParameter("s", ssid).appendQueryParameter("k", pass).appendQueryParameter("h", ip)
        pair?.let { u -> listOf("p", "id", "fp", "t", "n").forEach { k -> u.getQueryParameter(k)?.let { b.appendQueryParameter(k, it) } } }
        if (pair?.getQueryParameter("p") == null) b.appendQueryParameter("p", transfers.server.value.port.toString())
        return b.build().toString()
    }

    // ------------------------------------------------------------------ join

    /** From a scanned QR code (exact network, and the host's identity is pinned). */
    fun joinFromLink(link: String) {
        val u = Uri.parse(link)
        val ssid = u.getQueryParameter("s"); val pass = u.getQueryParameter("k")
        if (ssid.isNullOrBlank() || pass.isNullOrBlank()) { _state.value = State.Failed("That code isn't a Nova Files direct connection."); return }
        join(ssid, pass, u.getQueryParameter("h") ?: "192.168.49.1", link)
    }

    /** From the 8-digit password typed on the remote: Android offers the matching DIRECT-NV networks. */
    fun joinWithPassword(password: String) = join(null, password.trim(), "192.168.49.1", null)

    private fun join(ssid: String?, password: String, hostIp: String, link: String?) {
        if (!canJoinInApp()) {
            _state.value = State.Failed("On this Android version, join the network in Settings › Wi-Fi (name starts with DIRECT-NV, password $password), then tap “I've joined it”.")
            return
        }
        if (password.length < 8) { _state.value = State.Failed("Enter the 8-digit password shown on the other device."); return }
        if (!wifiOn()) { _state.value = State.Failed("Turn Wi-Fi on first."); return }
        leave()
        _state.value = State.Working("Joining the direct network… Accept the prompt if Android asks.")
        val spec = WifiNetworkSpecifier.Builder()
            .apply { if (ssid != null) setSsid(ssid) else setSsidPattern(PatternMatcher(SSID_PREFIX, PatternMatcher.PATTERN_PREFIX)) }
            .setWpa2Passphrase(password).build()
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _state.value = State.Joined(ssid ?: "direct network", null)
                connectToHost(hostIp, link)
            }
            override fun onUnavailable() { joinCallback = null; _state.value = State.Failed("Couldn't join. Check the password and that the other device is still hosting.") }
            override fun onLost(network: Network) { if (_state.value is State.Joined) _state.value = State.Failed("The direct connection ended.") }
        }
        joinCallback = cb
        try { cm.requestNetwork(req, cb, 120_000) } catch (e: Exception) { joinCallback = null; _state.value = State.Failed("Android refused the request (${e.javaClass.simpleName}).") }
    }

    /** After joining in Settings manually (older Android, or if the prompt didn't appear). */
    fun joinedManually() {
        _state.value = State.Joined("direct network", null)
        connectToHost("192.168.49.1", null)
    }

    /** Pairs with the host over the direct network; afterwards each side can send to the other. */
    private fun connectToHost(ip: String, link: String?) {
        scope.launch {
            delay(800) // let the new network's address settle
            val t = (link?.let { transfers.parseTarget(it) } ?: transfers.parseTarget(ip))?.copy(host = ip) ?: return@launch
            transfers.pair(t)
            _state.value = State.Joined((_state.value as? State.Joined)?.ssid ?: "direct network", t.name.takeIf { it != ip })
        }
    }

    // ------------------------------------------------------------------ stop

    /** Turns the direct connection off – including a network left running from an earlier session. */
    @SuppressLint("MissingPermission")
    fun stop() {
        leave()
        val mgr = p2p
        if (mgr != null) runCatching {
            val ch = channel ?: mgr.initialize(ctx, Looper.getMainLooper(), null).also { channel = it }
            mgr.removeGroup(ch, null)
        }
        _state.value = State.Idle
    }

    /** Off and on again: a host creates a fresh network (new password); a joiner goes back to the start. */
    fun restart() {
        val wasHosting = _state.value is State.Hosting
        stop()
        if (wasHosting) scope.launch { delay(1200); host() }
    }

    private fun leave() { joinCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }; joinCallback = null }

    fun dismissError() { if (_state.value is State.Failed) _state.value = State.Idle }

    // ------------------------------------------------------------------ helpers

    /** Runs a Wi-Fi Direct call; returns null on success or the failure reason code. */
    private suspend fun p2pCall(block: (WifiP2pManager.ActionListener) -> Unit): Int? = suspendCancellableCoroutine { k ->
        block(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { if (k.isActive) k.resume(null) }
            override fun onFailure(reason: Int) { if (k.isActive) k.resume(reason) }
        })
    }

    @SuppressLint("MissingPermission")
    private suspend fun groupInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): WifiP2pGroup? =
        suspendCancellableCoroutine { k -> mgr.requestGroupInfo(ch) { g -> if (k.isActive) k.resume(g) } }

    private suspend fun ownerAddress(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): String? =
        suspendCancellableCoroutine { k -> mgr.requestConnectionInfo(ch) { i -> if (k.isActive) k.resume(i?.groupOwnerAddress?.hostAddress) } }

    private fun reasonText(r: Int) = when (r) {
        WifiP2pManager.P2P_UNSUPPORTED -> "This device doesn't support Wi-Fi Direct. Let the other device host instead."
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy. Wait a few seconds and try again."
        else -> "Couldn't start the direct network. Make sure Wi-Fi is on" + (if (Build.VERSION.SDK_INT < 33) " and Location is turned on in Settings" else "") + ", then try again."
    }

    private fun permissionText() =
        if (Build.VERSION.SDK_INT >= 33) "Allow “Nearby devices” for Nova Files to host a direct connection."
        else "Allow Location for Nova Files to host a direct connection. Android requires it for Wi-Fi Direct; Nova Files doesn't use your location."

    companion object {
        const val SSID_PREFIX = "DIRECT-NV-"
        private const val DIGITS = "0123456789"
        private const val ALNUM = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val rnd = SecureRandom()
        fun randomCode(n: Int, alphabet: String) = String(CharArray(n) { alphabet[rnd.nextInt(alphabet.length)] })
        fun isDirectLink(s: String) = s.startsWith("nova://direct", ignoreCase = true)
    }
}
