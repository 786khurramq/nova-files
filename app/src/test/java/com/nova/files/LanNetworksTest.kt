package com.nova.files

import com.nova.files.transfer.LanNetworks.IfaceInfo
import com.nova.files.transfer.LanNetworks.LinkAddr
import com.nova.files.transfer.LanNetworks.Selection
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class LanNetworksTest {
    private fun a(s: String, p: Int) = LinkAddr(InetAddress.getByName(s), p)
    private fun iface(name: String, vararg addrs: LinkAddr, p2p: Boolean = false, up: Boolean = true, loop: Boolean = false, bc: String? = null) =
        IfaceInfo(name, up, loop, p2p, false, addrs.toList(), listOfNotNull(bc?.let { InetAddress.getByName(it) }))

    // A TV box with Wi-Fi + Ethernet, a VPN tunnel, mobile data and loopback – interface names deliberately unusual.
    private val ifaces = listOf(
        iface("lo", a("127.0.0.1", 8), loop = true),
        iface("vpn_x", a("192.168.10.223", 24), bc = "192.168.10.255"),          // VPN tunnel reported by Android as VPN
        iface("tun9", a("10.8.0.2", 32), p2p = true),                            // VPN tunnel (point-to-point)
        iface("cell_a", a("100.71.4.9", 30)),                                    // mobile data
        iface("radio_b", a("192.168.0.107", 24), a("fe80::1", 64), bc = "192.168.0.255"),  // Wi-Fi (named oddly on purpose)
        iface("wired_c", a("192.168.1.50", 24), bc = "192.168.1.255"),           // Ethernet
        iface("softap", a("192.168.43.1", 24), bc = "192.168.43.255"),           // this device's own hotspot
        iface("down0", a("192.168.7.7", 24), up = false),
    )
    private val physical = listOf("radio_b", "wired_c")        // from Android's ConnectivityManager, Wi-Fi first
    private val excluded = setOf("vpn_x", "cell_a")            // Android says: VPN and mobile data

    @Test fun picksHomeNetworkNeverVpnOrMobile() {
        val chosen = Selection.choose(ifaces, physical, excluded).map { it.address.hostAddress }
        assertEquals(listOf("192.168.0.107", "192.168.1.50", "192.168.43.1"), chosen)
        assertFalse("VPN address must never be shown", chosen.contains("192.168.10.223"))
        assertFalse(chosen.contains("10.8.0.2")); assertFalse(chosen.contains("100.71.4.9")); assertFalse(chosen.contains("127.0.0.1"))
        // Order comes from Android's network list, not from interface names.
        assertEquals("192.168.1.50", Selection.choose(ifaces, listOf("wired_c", "radio_b"), excluded).first().address.hostAddress)
    }

    @Test fun mobileDataOnlyShowsNoLocalAddress() {
        val onlyMobile = listOf(iface("cell_a", a("100.71.4.9", 30)), iface("lo", a("127.0.0.1", 8), loop = true), iface("tun9", a("10.8.0.2", 32), p2p = true))
        assertTrue(Selection.choose(onlyMobile, emptyList(), setOf("cell_a")).isEmpty())
    }

    @Test fun broadcastsOnlyOnLocalNetworks() {
        val b = Selection.broadcasts(ifaces, physical, excluded).map { it.hostAddress }
        assertEquals(listOf("192.168.0.255", "192.168.1.255", "192.168.43.255"), b)
    }

    @Test fun subnetMatchingIpv4AndIpv6() {
        fun ip(s: String) = InetAddress.getByName(s)
        assertTrue(Selection.sameSubnet(ip("192.168.0.107"), ip("192.168.0.201"), 24))
        assertFalse(Selection.sameSubnet(ip("192.168.0.107"), ip("192.168.10.223"), 24))
        assertTrue(Selection.sameSubnet(ip("10.0.0.1"), ip("10.0.200.3"), 16))
        assertFalse(Selection.sameSubnet(ip("10.0.0.1"), ip("10.1.0.3"), 16))
        assertTrue(Selection.sameSubnet(ip("172.16.5.1"), ip("172.16.4.9"), 23))
        assertTrue(Selection.sameSubnet(ip("2a02:c7c:1234:5600::10"), ip("2a02:c7c:1234:5600::99"), 64))
        assertFalse(Selection.sameSubnet(ip("2a02:c7c:1234:5600::10"), ip("2a02:c7c:1234:5601::10"), 64))
        assertFalse("IPv4 never matches IPv6", Selection.sameSubnet(ip("192.168.0.1"), ip("2a02:c7c::1"), 24))
        assertFalse(Selection.sameSubnet(ip("192.168.0.1"), ip("192.168.0.2"), 0))
    }
}
