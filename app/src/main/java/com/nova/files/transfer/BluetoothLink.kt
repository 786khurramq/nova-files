package com.nova.files.transfer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.UUID

/**
 * Bluetooth (classic RFCOMM) as another way to carry the normal Nova Files transfer protocol, so the
 * same encryption, pairing, checksums, pause/resume work both ways. Uses devices already paired in
 * Android's Bluetooth settings – no scanning, so no location permission is needed.
 */
class BluetoothLink(private val ctx: Context, private val scope: CoroutineScope, private val onIncoming: suspend (Socket) -> Unit) {

    data class Paired(val name: String, val address: String, val type: String)

    private val _listening = MutableStateFlow(false)
    /** True while this device accepts incoming Bluetooth transfers. */
    val listening: StateFlow<Boolean> = _listening
    @Volatile private var server: BluetoothServerSocket? = null

    fun adapter(): BluetoothAdapter? = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    fun supported() = adapter() != null && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)

    /** Android 12+ asks for "Nearby devices" (BLUETOOTH_CONNECT); older versions need nothing. */
    fun permission(): String? = if (Build.VERSION.SDK_INT >= 31) android.Manifest.permission.BLUETOOTH_CONNECT else null
    fun hasPermission() = permission()?.let { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED } ?: true

    @SuppressLint("MissingPermission")
    fun isOn() = hasPermission() && runCatching { adapter()?.isEnabled == true }.getOrDefault(false)

    /** Paired devices that could run Nova Files (phones, tablets, computers, TV boxes) – not headphones, watches or remotes. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<Paired> {
        if (!isOn()) return emptyList()
        return runCatching {
            adapter()!!.bondedDevices.orEmpty().mapNotNull { d ->
                val cls = d.bluetoothClass
                val major = cls?.majorDeviceClass ?: BluetoothClass.Device.Major.UNCATEGORIZED
                if (major in EXCLUDED_MAJOR || (cls != null && cls.deviceClass in AUDIO_ONLY)) return@mapNotNull null
                val type = when (major) { BluetoothClass.Device.Major.PHONE -> "phone"; BluetoothClass.Device.Major.AUDIO_VIDEO -> "tv"; else -> "tablet" }
                Paired(d.name ?: d.address, d.address, type)
            }.sortedBy { it.name.lowercase() }
        }.getOrDefault(emptyList())
    }

    /** Starts accepting incoming Bluetooth connections (if Bluetooth is on and allowed). Safe to call repeatedly. */
    @SuppressLint("MissingPermission")
    fun startIfPossible() {
        if (server != null || !isOn()) return
        val ss = try { adapter()!!.listenUsingRfcommWithServiceRecord("Nova Files", SERVICE_UUID) } catch (e: Exception) {
            Log.w(TAG, "Bluetooth server not started: ${e.javaClass.simpleName}"); return
        }
        server = ss; _listening.value = true
        Thread {
            try {
                while (true) {
                    val s = ss.accept() ?: break
                    scope.launch(Dispatchers.IO) { onIncoming(BtSocket(s)) }
                }
            } catch (_: IOException) {
            } finally { server = null; _listening.value = false }
        }.apply { isDaemon = true; name = "nova-bt-accept"; start() }
    }

    fun stop() { runCatching { server?.close() }; server = null; _listening.value = false }

    /** Opens a Bluetooth connection to a paired device running Nova Files. Blocking. */
    @SuppressLint("MissingPermission")
    fun connect(address: String): Socket {
        val a = adapter() ?: throw IOException("This device has no Bluetooth")
        if (!isOn()) throw IOException("Bluetooth is off or not allowed")
        val s = a.getRemoteDevice(address).createRfcommSocketToServiceRecord(SERVICE_UUID)
        try { s.connect() } catch (e: IOException) { runCatching { s.close() }; throw IOException(BT_CONNECT_FAILED, e) }
        return BtSocket(s)
    }

    companion object {
        private const val TAG = "NovaBluetooth"
        /** Fixed id of the Nova Files Bluetooth service. */
        val SERVICE_UUID: UUID = UUID.fromString("6e6f7661-0001-4e6f-7661-46696c657331")
        const val BT_CONNECT_FAILED = "Couldn't connect over Bluetooth. Open Nova Files on the other device, keep Bluetooth on, and make sure the two devices are paired in Bluetooth settings."
        private val EXCLUDED_MAJOR = setOf(BluetoothClass.Device.Major.PERIPHERAL, BluetoothClass.Device.Major.WEARABLE, BluetoothClass.Device.Major.HEALTH,
            BluetoothClass.Device.Major.TOY, BluetoothClass.Device.Major.IMAGING)
        private val AUDIO_ONLY = setOf(BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE, BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO, BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO, BluetoothClass.Device.AUDIO_VIDEO_MICROPHONE)
    }
}

/**
 * Presents a Bluetooth connection as a [Socket] so the existing secure channel and transfer engine
 * run over it unchanged. Network-only options (timeouts, Nagle, keep-alive) don't apply and are ignored;
 * the engine's heartbeat watchdog still detects a dead link.
 */
class BtSocket(private val bt: BluetoothSocket) : Socket() {
    @Volatile private var closed = false
    override fun getInputStream(): InputStream = bt.inputStream
    override fun getOutputStream(): OutputStream = bt.outputStream
    override fun close() { closed = true; runCatching { bt.close() } }
    override fun isClosed() = closed
    override fun isConnected() = !closed
    override fun setSoTimeout(timeout: Int) {}
    override fun getSoTimeout() = 0
    override fun setTcpNoDelay(on: Boolean) {}
    override fun setKeepAlive(on: Boolean) {}
    override fun setSendBufferSize(size: Int) {}
    override fun setReceiveBufferSize(size: Int) {}
    override fun getInetAddress(): InetAddress? = null
}
