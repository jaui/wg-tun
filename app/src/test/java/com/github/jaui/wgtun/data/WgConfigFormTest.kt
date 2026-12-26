package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the structured editor accepts, and what survives the way through it. */
class WgConfigFormTest {

    private companion object {
        // Freshly generated throwaway keys -- these guard the form, not a real tunnel.
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="
        const val PRESHARED_KEY = "FpCyhws9cxwWoV4xELtfJvjJN+zQVRPISllRWgeopVE="

        val PEER = WgPeerForm(
            publicKey = PUBLIC_KEY,
            allowedIps = "10.44.0.0/24",
            endpoint = "vpn.example.net:51820",
        )
        val FORM = WgConfigForm(
            privateKey = PRIVATE_KEY,
            addresses = "10.44.0.2/32",
            peers = listOf(PEER),
        )
    }

    @Test
    fun `a complete form is accepted either way`() {
        assertNull(FORM.validationError(tunnelled = true))
        assertNull(FORM.validationError(tunnelled = false))
    }

    // -- the choice of apps --------------------------------------------------------------------

    @Test
    fun `an include list survives an edit of something else`() {
        // Losing it sends the traffic of every app through the tunnel.
        val config = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.44.0.2/32
            IncludedApplications = com.example.one, com.example.two

            [Peer]
            PublicKey = $PUBLIC_KEY
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()

        val edited = WgConfigForm.from(config)!!.copy(dnsServers = "1.1.1.1").toConfigText()

        val line = edited.lines().single { it.startsWith("IncludedApplications") }
        assertTrue(line, "com.example.one" in line && "com.example.two" in line)
        assertTrue(edited, "DNS = 1.1.1.1" in edited)
    }

    @Test
    fun `including and excluding at once is refused in words`() {
        val both = FORM.copy(includedApplications = "a.b", excludedApplications = "c.d")
        assertEquals(
            "Only one of excluded and included applications can be set.",
            both.validationError(),
        )
    }

    // -- peers that are not finished --------------------------------------------------------------

    @Test
    fun `a peer that was filled in is never dropped for its missing key`() {
        val unfinished = WgPeerForm(preSharedKey = PRESHARED_KEY, allowedIps = "10.45.0.0/24")
        val form = FORM.copy(peers = listOf(PEER, unfinished))

        val problem = form.validationError(tunnelled = false)
        assertTrue("$problem", problem!!.startsWith("Peer 2 has no public key"))
        assertTrue(runCatching { form.toConfigText() }.isFailure)
    }

    @Test
    fun `a card nobody touched does not count as a peer`() {
        val form = FORM.copy(peers = listOf(PEER, WgPeerForm()))

        assertNull(form.validationError(tunnelled = true))
        assertEquals(1, form.configuredPeers)
        assertEquals(1, form.toConfigText().lines().count { it == "[Peer]" })
    }

    @Test
    fun `a peer without allowed IPs is refused, because nothing would go through it`() {
        val problem = FORM.copy(peers = listOf(PEER.copy(allowedIps = ""))).validationError()
        assertTrue("$problem", problem!!.contains("no traffic would go through the tunnel"))
    }

    @Test
    fun `a direct config needs somewhere to connect to`() {
        val form = FORM.copy(peers = listOf(PEER.copy(endpoint = "")))

        assertTrue(form.validationError(tunnelled = false)!!.contains("endpoint"))
        // Through wstunnel the endpoint is replaced anyway.
        assertNull(form.validationError(tunnelled = true))
    }

    @Test
    fun `a value WireGuard rejects is named by its field`() {
        val problem = FORM.copy(addresses = "10.44.0.2/99").validationError()
        assertTrue("$problem", problem!!.startsWith("Interface / Address is not"))
    }
}
