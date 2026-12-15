package com.nova.files.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Knows which networks are the physical home network (Wi-Fi / Ethernet) as opposed to VPN tunnels and
 * mobile data, using Android's ConnectivityManager (network capabilities + link properties) rather than
 * guessing from interface names.
 *
 * Used for: the addresses this device shows and shares (QR / IP), which network discovery broadcasts go
 * out on, binding transfer connections to the home network, and noticing network changes.
 */
class LanNetworks(private val ctx: Context) {

    private val cm get() = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** One physical (Wi-Fi/Ethernet, never VPN or mobile) network and its interface. */
    data class Lan(val network: Network, val iface: String?, val wifi: Boolean, val links: List<LinkAddr>)

    @Suppress("DEPRECATION")
    private fun all(): List<Pair<Network, Pair<NetworkCapabilities, LinkProperties?>>> = runCatching {
        cm.allNetworks.mapNotNull { n -> cm.getNetworkCapabilities(n)?.let { c -> n to (c to cm.getLinkProperties(n)) } }
    }.getOrDefault(emptyList())

    /** Physical home networks, Wi-Fi first. */
    fun physical(): List<Lan> = all().mapNotNull { (n, cl) ->
        val (caps, lp) = cl
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        if (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
        Lan(n, lp?.interfaceName, wifi, lp?.linkAddresses.orEmpty().map { LinkAddr(it.address, it.prefixLength) })
    }.sortedByDescending { it.wifi }

    /** Interfaces that must never be offered as this device's local address: VPN tunnels and mobile data. */
    private fun excludedInterfaces(): Set<String> = all().mapNotNull { (_, cl) ->
        val (caps, lp) = cl
        lp?.interfaceName?.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
    }.toSet()

    /** Snapshot of the system's interfaces, for [Selection.choose]. */
    private fun interfaces(): List<IfaceInfo> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().map { ni ->
            IfaceInfo(ni.name, ni.isUp, ni.isLoopback, runCatching { ni.isPointToPoint }.getOrDefault(false), runCatching { ni.isVirtual }.getOrDefault(false),
                ni.interfaceAddresses.mapNotNull { a -> a.address?.let { LinkAddr(it, a.networkPrefixLength.toInt()) } },
                ni.interfaceAddresses.mapNotNull { it.broadcast })
        }
    }.getOrDefault(emptyList())

    /** This device's reachable local addresses (IPv4), home network first. Empty when only mobile data is available. */
    fun localAddresses(): List<String> = Selection.choose(interfaces(), physical().mapNotNull { it.iface }, excludedInterfaces()).map { it.address.hostAddress!! }

    /** Broadcast addresses of the local networks only (not VPN tunnels). */
    fun broadcastAddresses(): List<InetAddress> = Selection.broadcasts(interfaces(), physical().mapNotNull { it.iface }, excludedInterfaces())

    /** The home network whose subnet contains [host] (IPv4 or IPv6), or null. */
    fun networkFor(host: String): Network? = runCatching {
        val target = InetAddress.getByName(host)   // an IP literal: no DNS lookup is made
        physical().firstOrNull { lan -> lan.links.any { Selection.sameSubnet(it.address, target, it.prefix) } }?.network
    }.getOrNull()

    /** The network discovery should use: the primary home network (Wi-Fi first), or null (e.g. hotspot only). */
    fun primary(): Network? = physical().firstOrNull()?.network

    /** True if [host] is on one of this device's local networks (so it's a real LAN address, not a VPN one). */
    fun isLocal(host: String): Boolean = runCatching {
        val target = InetAddress.getByName(host)
        Selection.choose(interfaces(), physical().mapNotNull { it.iface }, excludedInterfaces()).any { Selection.sameSubnet(it.address, target, it.prefix) }
    }.getOrDefault(false)

    /**
     * Calls [onChange] when networks come or go or change (Wi-Fi reconnect, new DHCP address, VPN on/off).
     * Covers VPN networks too, which are excluded from the default request.
     */
    fun watch(onChange: () -> Unit): ConnectivityManager.NetworkCallback {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
            override fun onLost(network: Network) = onChange()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = onChange()
        }
        val req = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { cm.registerNetworkCallback(req, cb) }
        return cb
    }

    // ---------------------------------------------------------------- pure selection logic (unit-tested)

    data class LinkAddr(val address: InetAddress, val prefix: Int)
    data class IfaceInfo(val name: String, val up: Boolean, val loopback: Boolean, val pointToPoint: Boolean, val virtual: Boolean,
                         val addrs: List<LinkAddr>, val broadcasts: List<InetAddress>)

    object Selection {
        /**
         * Picks local addresses: interfaces of the physical home networks first, then other local interfaces
         * such as this device's own hotspot or a Wi-Fi Direct group. Never VPN tunnels (point-to-point, or
         * reported as VPN by Android), mobile data, loopback or link-local addresses.
         */
        fun choose(ifaces: List<IfaceInfo>, physical: List<String>, excluded: Set<String>): List<LinkAddr> {
            val usable = ifaces.filter { it.up && !it.loopback && !it.pointToPoint && it.name !in excluded }
            val ordered = usable.sortedBy { i -> physical.indexOf(i.name).let { if (it < 0) Int.MAX_VALUE else it } }
            return ordered.flatMap { i -> i.addrs.filter { a -> a.address is Inet4Address && !a.address.isLinkLocalAddress && !a.address.isLoopbackAddress } }
                .distinctBy { it.address }
        }

        fun broadcasts(ifaces: List<IfaceInfo>, physical: List<String>, excluded: Set<String>): List<InetAddress> =
            ifaces.filter { it.up && !it.loopback && !it.pointToPoint && it.name !in excluded }
                .sortedBy { i -> physical.indexOf(i.name).let { if (it < 0) Int.MAX_VALUE else it } }
                .flatMap { it.broadcasts }.distinct()

        /** True if [a] and [b] are in the same subnet of length [prefix] (IPv4 or IPv6). */
        fun sameSubnet(a: InetAddress, b: InetAddress, prefix: Int): Boolean {
            if ((a is Inet4Address) != (b is Inet4Address)) return false
            if (a is Inet6Address && b is Inet6Address && a.isLinkLocalAddress != b.isLinkLocalAddress) return false
            val x = a.address; val y = b.address
            if (prefix <= 0 || prefix > x.size * 8) return false
            var bits = prefix; var i = 0
            while (bits >= 8) { if (x[i] != y[i]) return false; bits -= 8; i++ }
            if (bits == 0) return true
            val mask = (0xFF shl (8 - bits)) and 0xFF
            return (x[i].toInt() and mask) == (y[i].toInt() and mask)
        }
    }
}
