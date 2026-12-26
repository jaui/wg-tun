package com.github.jaui.wgtun.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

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
}
