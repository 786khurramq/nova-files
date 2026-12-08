package com.nova.files

import com.nova.files.transfer.DirectConnection
import org.junit.Assert.*
import org.junit.Test

class DirectConnectionTest {
    @Test fun passwordsAndNamesAreValidForWifiDirect() {
        val seen = HashSet<String>()
        repeat(200) {
            val pw = DirectConnection.randomCode(8, "0123456789")
            assertEquals(8, pw.length); assertTrue(pw.all { it.isDigit() })   // WPA2 needs 8–63 chars
            seen += pw
            val ssid = DirectConnection.SSID_PREFIX + DirectConnection.randomCode(4, "ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
            assertTrue(ssid.matches(Regex("^DIRECT-[A-Za-z0-9]{2}.*")))      // Android's rule for group names
            assertTrue(ssid.length <= 32)
        }
        assertTrue("passwords must be random", seen.size > 190)
        assertTrue(DirectConnection.isDirectLink("nova://direct?s=DIRECT-NV-AB12&k=12345678&h=192.168.49.1"))
        assertFalse(DirectConnection.isDirectLink("nova://pair?h=192.168.0.5"))
    }
}
