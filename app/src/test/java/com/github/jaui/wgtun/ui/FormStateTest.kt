package com.github.jaui.wgtun.ui

import com.github.jaui.wgtun.data.Profile
import com.github.jaui.wgtun.data.WgPeerForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the editor lets through, and what it turns it into. */
class FormStateTest {

    private companion object {
        // Freshly generated throwaway keys -- these guard the form, not a real tunnel.
        const val PRIVATE_KEY = "iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM="
        const val PUBLIC_KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="
        const val SECOND_KEY = "Sd3W1cM3xbCd7WQZaCcAj4t5g6BAsBH1lHNSKcnLKAg="

        fun peer(key: String) =
            "\n[Peer]\nPublicKey = $key\nAllowedIPs = 10.44.0.0/24\nEndpoint = vpn.example.net:51820\n"

        val ONE_PEER =
            "[Interface]\nPrivateKey = $PRIVATE_KEY\nAddress = 10.44.0.2/32\n" + peer(PUBLIC_KEY)
        val TWO_PEERS = ONE_PEER + peer(SECOND_KEY)

        val FORM = FormState.from(
            Profile(
                id = 1,
                name = "home",
                serverUrl = "wss://vpn.example.net:443",
                wgConfigOriginal = ONE_PEER,
            )
        )
    }

    @Test
    fun `a second peer turns the profile into a direct one instead of blocking the save`() {
        val wg = FORM.wgForm!!
        val second = WgPeerForm(SECOND_KEY, allowedIps = "10.45.0.0/24", endpoint = "b.example:1")
        val form = FORM.withWgForm(wg.copy(peers = wg.peers + second))

        assertNull(form.validationError())
        assertFalse(form.toProfile().tunnelEnabled)
    }

    @Test
    fun `the same goes for two peers pasted as text`() {
        val form = FORM.withRawConfig(TWO_PEERS)

        assertNull(form.validationError())
        assertFalse(form.toProfile().tunnelEnabled)
        assertNull("a valid direct config is marked as broken", form.wgConfigProblem())
    }

    @Test
    fun `broken text is refused when saving, with the place`() {
        assertEquals(
            "Interface contains the unknown entry \"PostUp\".",
            FORM.withRawConfig(ONE_PEER.replace("Address", "PostUp = x\nAddress")).validationError(),
        )
        assertEquals(
            "Config contains the unknown section \"[Pear]\".",
            FORM.withRawConfig(ONE_PEER.replace("[Peer]", "[Pear]")).validationError(),
        )
    }

    @Test
    fun `a broken config that was there before does not stand in the way of a rename`() {
        val stored = FORM.toProfile().copy(wgConfigOriginal = "not a config at all")
        val form = FormState.from(stored).copy(name = "renamed")

        assertNull(form.validationError())
        assertEquals("not a config at all", form.toProfile().wgConfigOriginal)
    }

    @Test
    fun `text can be emptied to run as transport only`() {
        val form = FORM.withRawConfig("")
        assertNull(form.validationError())
        assertTrue(form.toProfile().tunnelEnabled)
    }

    @Test
    fun `text that nothing would go through is refused like the form`() {
        val noRoute = ONE_PEER.replace("AllowedIPs = 10.44.0.0/24\n", "")
        assertTrue("allowed IPs" in FORM.withRawConfig(noRoute).validationError()!!)

        val noEndpoint = ONE_PEER.replace("Endpoint = vpn.example.net:51820\n", "")
        assertNull(FORM.withRawConfig(noEndpoint).validationError())
        val direct = FORM.copy(tunnelEnabled = false).withRawConfig(noEndpoint)
        assertTrue("endpoint" in direct.validationError()!!)
    }

    @Test
    fun `text without its first line is refused without showing the key`() {
        val problem = FORM.withRawConfig(ONE_PEER.substringAfter("[Interface]\n")).validationError()!!
        assertFalse(problem, PRIVATE_KEY.take(8) in problem)
    }

    @Test
    fun `a pasted byte order mark does not make the config invalid`() {
        val config = "[Interface]\nPrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=\n"
        assertEquals(config, FormState().withRawConfig("\uFEFF" + config).wgConfig)
    }
}
