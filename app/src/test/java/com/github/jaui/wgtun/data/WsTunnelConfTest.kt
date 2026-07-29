package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WsTunnelConfTest {

    private companion object {
        val FULL = Profile(
            name = "Zuhause",
            serverUrl = "wss://vpn.example.net:443",
            pathPrefix = "s3cr3t",
            localBind = "0.0.0.0",
            localPort = 51821,
            remoteHost = "10.0.0.1",
            remotePort = 51822,
            proto = Profile.Proto.TCP,
            udpTimeoutSec = 90,
            tlsVerify = true,
            sniOverride = "cdn.example.net",
            httpProxy = "http://proxy.local:3128",
            connectionRetryMaxBackoffSec = 45,
            websocketPingFrequencySec = 15,
            rustLog = "debug",
            tunnelName = "Zuhause",
            mtu = 1420,
            tunnelEnabled = false,
        )
    }

    @Test
    fun `every line is a comment`() {
        // The whole point of the format: Config.parse must be able to throw all of this away.
        WsTunnelConf.render(FULL).trim().lines().forEach {
            assertTrue("not a comment: $it", it.startsWith("#"))
        }
    }

    @Test
    fun `a full profile survives render and parse`() {
        val restored = WsTunnelConf.parse(WsTunnelConf.render(FULL))!!.applyTo(Profile())

        // id and wgConfigOriginal are not the block's business; everything else must match.
        assertEquals(FULL.copy(id = 0, wgConfigOriginal = ""), restored)
    }

    @Test
    fun `fields still at their default are left out`() {
        // Keeps the QR payload small -- it competes with the WireGuard config for the same code.
        val rendered = WsTunnelConf.render(Profile(name = "Plain", serverUrl = "wss://a.b:443"))

        assertEquals(
            listOf(
                "# ${WsTunnelConf.HEADER}",
                "# Name = Plain",
                "# ServerUrl = wss://a.b:443",
            ),
            rendered.trim().lines(),
        )
    }

    @Test
    fun `the name is written even though it is the default`() {
        // It is the profile's identity, not a setting. Skipping it would leave an export of an
        // unnamed profile to be named after whatever the file happened to be called.
        assertTrue(WsTunnelConf.render(Profile()).contains("# Name = Default"))
    }

    @Test
    fun `the interface name is not carried, it is derived from the name`() {
        // Two copies of the same thing can disagree; one cannot. It also keeps the QR smaller.
        val rendered = WsTunnelConf.render(FULL)

        assertFalse(rendered.contains("TunnelName"))
        assertEquals("Zuhause", WsTunnelConf.parse(rendered)!!.applyTo(Profile()).tunnelName)
    }

    @Test
    fun `an absent key leaves the profile's value alone`() {
        val block = "# ${WsTunnelConf.HEADER}\n# ServerUrl = wss://new:443\n"
        val base = Profile(name = "Keep me", serverUrl = "wss://old:443", mtu = 1400)

        val result = WsTunnelConf.parse(block)!!.applyTo(base)

        assertEquals("wss://new:443", result.serverUrl)
        assertEquals("Keep me", result.name)
        assertEquals(1400, result.mtu)
    }

    @Test
    fun `parsing tolerates missing spaces and odd casing`() {
        val block = """
            #[wstunnel]
            #serverurl=wss://a.b:443
            #  MTU  =  1300
        """.trimIndent()

        val result = WsTunnelConf.parse(block)!!

        assertEquals("wss://a.b:443", result.serverUrl)
        assertEquals(1300, result.mtu)
    }

    @Test
    fun `unknown keys are ignored rather than fatal`() {
        // The opposite of WireGuard's strictness, and deliberately so: a config written by a
        // newer wg-tun must stay readable by an older one.
        val block = """
            # ${WsTunnelConf.HEADER}
            # ServerUrl = wss://a.b:443
            # QuantumEntanglement = yes
        """.trimIndent()

        assertEquals("wss://a.b:443", WsTunnelConf.parse(block)!!.serverUrl)
    }

    @Test
    fun `an unparseable number falls back instead of failing`() {
        val block = "# ${WsTunnelConf.HEADER}\n# LocalPort = soon\n"

        val result = WsTunnelConf.parse(block)!!.applyTo(Profile(localPort = 51820))

        assertNull(WsTunnelConf.parse(block)!!.localPort)
        assertEquals(51820, result.localPort)
    }

    @Test
    fun `a value may contain an equals sign`() {
        // Path prefixes are opaque shared secrets and base64 is full of these.
        val block = "# ${WsTunnelConf.HEADER}\n# PathPrefix = a=b=c\n"

        assertEquals("a=b=c", WsTunnelConf.parse(block)!!.pathPrefix)
    }

    @Test
    fun `a config without the header yields no block`() {
        val conf = """
            # exported by hand
            # ServerUrl is not configured here
            [Interface]
            PrivateKey = x
        """.trimIndent()

        assertNull(WsTunnelConf.parse(conf))
    }

    @Test
    fun `secrets can be left out`() {
        val rendered = WsTunnelConf.render(FULL, includeSecrets = false)

        assertFalse(rendered.contains("s3cr3t"))
        assertFalse(rendered.contains("proxy.local"))
        assertTrue(rendered.contains("wss://vpn.example.net:443"))
        assertNull(WsTunnelConf.parse(rendered)!!.pathPrefix)
    }

    @Test
    fun `strip removes the block and the blank line after it`() {
        val conf = "[Interface]\nPrivateKey = x\n"
        val withBlock = WsTunnelConf.render(FULL) + "\n" + conf

        assertEquals(conf, WsTunnelConf.strip(withBlock))
    }

    @Test
    fun `strip leaves a config without a block untouched`() {
        val conf = "  [Interface]\nPrivateKey = x\n\n"

        assertEquals(conf, WsTunnelConf.strip(conf))
    }

    @Test
    fun `strip keeps comments that are not the block`() {
        val conf = "# a note of my own\n[Interface]\nPrivateKey = x\n"
        val withBlock = WsTunnelConf.render(Profile(name = "n")) + "\n" + conf

        assertEquals(conf, WsTunnelConf.strip(withBlock))
    }

    @Test
    fun `strip removes only the first block`() {
        // A second header is somebody's own comment, not ours to delete.
        val second = "# ${WsTunnelConf.HEADER}\n# ServerUrl = wss://other:443\n"
        val text = WsTunnelConf.render(Profile(name = "n")) + "\n" + second + "\n[Interface]\n"

        assertEquals(second + "\n[Interface]\n", WsTunnelConf.strip(text))
    }

    @Test
    fun `a block on its own describes a transport-only profile`() {
        val rendered = WsTunnelConf.render(Profile(name = "relay", serverUrl = "wss://a.b:443"))

        assertNotNull(WsTunnelConf.parse(rendered))
        assertEquals("", WsTunnelConf.strip(rendered).trim())
    }
}
