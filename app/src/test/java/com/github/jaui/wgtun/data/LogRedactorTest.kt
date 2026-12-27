package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** What must not be in a log that gets pasted into a bug report. */
class LogRedactorTest {

    private val redactor = LogRedactor(
        Profile(
            serverUrl = "wss://user:server-pw@vpn.example.net:443",
            pathPrefix = "v1",
            httpProxy = "me:proxy-pw@proxy.example:8080",
        )
    )

    @Test
    fun `credentials are taken out wherever they turn up`() {
        // base64 of "user:server-pw", as it is sent.
        val header = "authorization: \"Basic dXNlcjpzZXJ2ZXItcHc=\""
        listOf(
            "connecting to wss://user:server-pw@vpn.example.net:443",
            "proxy http://me:proxy-pw@proxy.example:8080/",
            "Url { username: \"user\", password: Some(\"server-pw\") }",
            header,
        ).forEach { line ->
            val out = redactor.redact(line)
            listOf("server-pw", "proxy-pw", "dXNlcjpzZXJ2ZXItcHc").forEach {
                assertFalse(out, it in out)
            }
        }
    }

    @Test
    fun `the path prefix is taken out of requests and settings`() {
        assertEquals("GET /<hidden>/events HTTP/1.1", redactor.redact("GET /v1/events HTTP/1.1"))
        assertEquals("prefix: \"<hidden>\"", redactor.redact("prefix: \"v1\""))
    }

    @Test
    fun `a short prefix does not take the rest of the log with it`() {
        val line = "Starting wstunnel client v10.6.2, api v1beta on /v12/x"
        assertEquals(line, redactor.redact(line))
    }

    @Test
    fun `a profile without secrets changes nothing`() {
        val line = "INFO a@b /x \"\" wss://vpn.example.net"
        assertEquals(line, LogRedactor(Profile(serverUrl = "wss://vpn.example.net")).redact(line))
        assertNull(LogRedactor.userInfoOf("wss://vpn.example.net/a@b"))
    }

    // -- spellings that differ from what was typed in ----------------------------------------------

    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    /** Lines of every level, in the shapes wstunnel 10.6.2 prints them in. */
    private fun assertHidden(profile: Profile, secrets: List<String>, vararg lines: String) {
        val redactor = LogRedactor(profile)
        for (line in lines) {
            val out = redactor.redact(line)
            secrets.forEach { assertFalse("$it is in: $out", it in out) }
            assertTrue("nothing was hidden in: $out", "<hidden>" in out)
        }
    }

    @Test
    fun `a password with a slash in it is still a password`() {
        assertEquals("user:pa/ss", LogRedactor.userInfoOf("wss://user:pa/ss@host:443"))
        assertEquals("user:12/34", LogRedactor.userInfoOf("wss://user:12/34@host:443"))
        assertEquals("me:a@b/c", LogRedactor.userInfoOf("me:a@b/c@proxy:8080"))
        assertEquals("wss://<hidden>@host:443", LogRedactor.withoutUserInfo("wss://user:pa/ss@host:443"))
        assertHidden(
            Profile(serverUrl = "wss://user:pa/ss@host:443"),
            listOf("pa/ss", "pa%2Fss"),
            " INFO connecting to wss://user:pa/ss@host:443",
            "ERROR invalid value 'wss://user:pa/ss@host:443' for '<ws[s]://wstunnel.server.com[:port]>'",
            "DEBUG Url { username: \"user\", password: Some(\"pa%2Fss\") }",
        )
    }

    @Test
    fun `credentials are recognised while they are being typed, and a port is not one`() {
        listOf(
            "wss://user:g", "wss://user:geheim", "user:geheim", "wss://user:12ab", "wss://user:123456",
            "wss://user:pa/ss", "wss://user:pa]ss", "wss://user:pw@", "wss://user:pw@host:443", "wss://token@host",
        ).forEach { assertTrue(it, LogRedactor.mayHaveUserInfo(it)) }
        listOf(
            "", "w", "wss:", "wss:/", "wss://", "wss://host", "wss://host:", "wss://host:4",
            "wss://host:443", "wss://host:443/path", "wss://host/a:b", "ws://[fe80::1]", "wss://[::1]:443",
        ).forEach { assertFalse(it, LogRedactor.mayHaveUserInfo(it)) }
    }

    @Test
    fun `an encoded password is hidden after wstunnel has decoded it`() {
        val decoded = "user:prox@pass"
        assertHidden(
            Profile(serverUrl = "wss://h", httpProxy = "user:prox%40pass@proxy:3128"),
            listOf("prox%40pass", "prox@pass", base64(decoded)),
            "DEBUG Proxy-Authorization: Basic ${base64(decoded)}",
            "Proxy-Authorization: Basic ${base64(decoded)}",
            "TRACE header ${base64(decoded)} sent",
            "DEBUG http_proxy: Some(Url { password: Some(\"prox%40pass\"), host: ... })",
            " INFO Connecting to http proxy http://user:prox@pass@proxy:3128",
        )
    }

    @Test
    fun `quotes and backslashes are hidden the way they are printed`() {
        val password = "p\"w\\x"
        assertHidden(
            Profile(serverUrl = "wss://h", httpProxy = "user:$password@proxy:3128"),
            listOf(password, "p\\\"w\\\\x", "p%22w%5Cx"),
            "DEBUG password: Some(\"p\\\"w\\\\x\")",
            "DEBUG password: Some(\"p%22w%5Cx\")",
            "ERROR invalid value 'user:$password@proxy:3128' for '--http-proxy <USER:PASS@HOST:PORT>'",
        )
    }

    @Test
    fun `an authorization header is hidden whatever it is made of`() {
        assertHidden(Profile(serverUrl = "wss://h"), listOf("c29tZTpvbmU="), "x: Basic c29tZTpvbmU=")
    }

    @Test
    fun `a path prefix wstunnel cannot use is hidden in its complaint`() {
        assertHidden(
            Profile(serverUrl = "wss://h", pathPrefix = "ge heim?x"),
            listOf("ge heim", "ge%20heim"),
            "ERROR invalid uri. Most likely path_prefix `ge heim?x` contain invalid characters",
            "DEBUG http_upgrade_path_prefix: \"ge heim?x\"",
            "DEBUG uri: /ge%20heim%3Fx/events",
            "TRACE GET /ge heim?x/events HTTP/1.1",
        )
    }
}
