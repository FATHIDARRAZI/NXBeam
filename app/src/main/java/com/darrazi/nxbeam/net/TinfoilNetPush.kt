package com.darrazi.nxbeam.net

import com.darrazi.nxbeam.TransferHub
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** Tinfoil / Awoo "remote install": send a list of download links to the Switch on port 2000. */
object TinfoilNetPush {
    fun push(switchIp: String, baseUrl: String, names: List<String>) {
        val payload = names.joinToString("") { baseUrl + HttpFileServer.encodeName(it) + "\n" }
            .toByteArray(Charsets.UTF_8)
        Socket().use { s ->
            s.connect(InetSocketAddress(switchIp, 2000), 5000)
            val out = DataOutputStream(s.getOutputStream())
            out.writeInt(payload.size) // big-endian length
            out.write(payload)
            out.flush()
            TransferHub.log("Sent ${names.size} link(s) to Tinfoil at $switchIp. Choose what to install on the Switch.")
            // Keep the socket open until the Switch answers or closes it.
            try {
                s.soTimeout = 0
                s.getInputStream().read()
            } catch (_: IOException) {
            }
        }
    }
}

object NetUtils {
    /** The phone's local IPv4 address on Wi-Fi or hotspot. */
    fun localIp(): String? {
        val found = mutableListOf<Pair<String, String>>()
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in all.toList()) {
                try {
                    if (!ni.isUp || ni.isLoopback) continue
                } catch (_: Exception) {
                    continue
                }
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        found.add(ni.name to (addr.hostAddress ?: continue))
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return (found.firstOrNull { it.first.startsWith("wlan") }
            ?: found.firstOrNull { it.first.startsWith("ap") || it.first.startsWith("swlan") }
            ?: found.firstOrNull())?.second
    }
}
