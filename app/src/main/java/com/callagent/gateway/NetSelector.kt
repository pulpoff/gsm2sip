package com.callagent.gateway

import java.net.Inet4Address
import java.net.InetAddress

/** Pure interface/address selection. No Android types -> unit-testable on JVM. */
object NetSelector {
    const val PREF = "network_interface"
    const val AUTO = "auto"

    fun matchInterface(pref: String, names: List<String>): String? {
        if (pref == AUTO) return null
        names.firstOrNull { it == pref }?.let { return it }
        return names.firstOrNull { it.startsWith(pref) }
    }

    fun firstIPv4(addrs: List<InetAddress>): String? =
        addrs.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress

    fun autoOrder(names: List<String>): List<String> =
        names.sortedBy { if (it.startsWith("wlan")) 0 else 1 }
}
