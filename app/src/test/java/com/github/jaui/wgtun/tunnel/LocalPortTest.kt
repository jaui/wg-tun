package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.data.Profile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

/** Uses real sockets, on loopback and on ports the system picks. */
class LocalPortTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun `a UDP port in use is noticed, and free again afterwards`() {
        val profile: Profile
        DatagramSocket(0, loopback).use { taken ->
            profile = Profile(localPort = taken.localPort)
            assertFalse(LocalPort.isFree(profile))
        }
        assertTrue(LocalPort.isFree(profile))
    }

    @Test
    fun `a TCP port in use is noticed for a TCP forward only`() {
        ServerSocket(0, 1, loopback).use { taken ->
            val profile = Profile(localPort = taken.localPort, proto = Profile.Proto.TCP)
            assertFalse(LocalPort.isFree(profile))
        }
    }

    @Test
    fun `a blank bind address means loopback, as it does for wstunnel`() {
        DatagramSocket(0, loopback).use { taken ->
            assertFalse(LocalPort.isFree(Profile(localPort = taken.localPort, localBind = "")))
        }
    }
}
