package com.naryzach.camlink

import com.naryzach.camlink.link.VpnPause
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class VpnPauseTest {
    @Test
    fun `knows the addresses that are only there inside of Tailscale`() {
        for (host in listOf("100.64.0.1", "100.100.20.30", "100.127.255.254", " nas.tail1234.ts.net ", "NAS.tail1234.ts.net.")) {
            assertTrue(host, VpnPause.isTailnet(host))
        }
        for (host in listOf("192.168.1.20", "100.63.0.1", "100.128.0.1", "100.100.20", "100.100.20.x", "nas", "nas.local", "")) {
            assertFalse(host, VpnPause.isTailnet(host))
        }
    }

    @Test
    fun `tells Tailscale from other VPNs by the phone's address in it`() {
        assertTrue(VpnPause.isTailnet(InetAddress.getByName("100.100.20.30")))
        assertFalse(VpnPause.isTailnet(InetAddress.getByName("100.200.0.1")))
        assertFalse(VpnPause.isTailnet(InetAddress.getByName("10.8.0.2")))
        assertFalse(VpnPause.isTailnet(InetAddress.getByName("fd7a:115c:a1e0::1")))
    }
}
