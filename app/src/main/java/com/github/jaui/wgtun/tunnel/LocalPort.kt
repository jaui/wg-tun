package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException

/**
 * Whether the port wstunnel is about to listen on can be had at all.
 *
 * Asked beforehand because wstunnel announces its listener *before* it binds the socket: with the
 * port taken, the announcement appears all the same and the process ends right after it.
 */
internal object LocalPort {

    fun isFree(profile: Profile): Boolean {
        val address = runCatching {
            InetAddress.getByName(profile.localBind.ifBlank { Profile.LOOPBACK })
        }.getOrNull() ?: return true // Not ours to judge; wstunnel will say what is wrong with it.
        val endpoint = InetSocketAddress(address, profile.localPort)
        return try {
            when (profile.proto) {
                Profile.Proto.UDP -> DatagramSocket(null).use { it.bind(endpoint) }
                Profile.Proto.TCP -> ServerSocket().use { it.bind(endpoint) }
            }
            true
        } catch (e: SocketException) {
            false
        }
    }
}
