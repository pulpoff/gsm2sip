package com.callagent.gateway

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class NetSelectorTest {
    @Test fun autoReturnsNull() =
        assertNull(NetSelector.matchInterface("auto", listOf("wlan0", "usb0")))

    @Test fun exactWinsOverPrefix() =
        assertEquals("usb0", NetSelector.matchInterface("usb0", listOf("usb0", "usb1")))

    @Test fun prefixMatches() {
        assertEquals("rndis0", NetSelector.matchInterface("rndis", listOf("rmnet0", "rndis0")))
        assertEquals("usb0", NetSelector.matchInterface("usb", listOf("wlan0", "usb0")))
    }

    @Test fun noMatchReturnsNull() =
        assertNull(NetSelector.matchInterface("eth", listOf("wlan0", "usb0")))

    @Test fun firstIPv4SkipsLoopbackAndV6() {
        val lo = InetAddress.getByName("127.0.0.1")
        val v6 = InetAddress.getByName("::1")
        val v4 = InetAddress.getByName("192.168.42.129")
        assertEquals("192.168.42.129", NetSelector.firstIPv4(listOf(lo, v6, v4)))
        assertNull(NetSelector.firstIPv4(listOf(lo, v6)))
    }

    @Test fun autoOrderWifiFirst() =
        assertEquals(listOf("wlan0", "rmnet0", "usb0"),
            NetSelector.autoOrder(listOf("rmnet0", "usb0", "wlan0")))
}
