package com.github.jaui.wgtun.data

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Takes a profile's secrets out of what wstunnel prints.
 *
 * At its usual level wstunnel names none of them, except for a path prefix it cannot use. With
 * `RUST_LOG=debug` or `trace` — which the user can set, and an imported file as well — it prints
 * its whole configuration and every request, and the log is what gets pasted into bug reports.
 *
 * A secret does not come back the way it was typed in: wstunnel percent-encodes and decodes it,
 * and prints strings with their quotes and backslashes escaped. So each is looked for in all of
 * these spellings.
 */
class LogRedactor(profile: Profile) {

    private val replacements: List<Pair<Regex, String>> = buildList {
        for (userInfo in listOfNotNull(userInfoOf(profile.serverUrl), userInfoOf(profile.httpProxy))) {
            for (spelling in spellings(userInfo)) {
                add(Regex(Regex.escape(spelling) + "(?=@)") to HIDDEN)
                // As it goes over the wire, in an Authorization header.
                val encoded = Base64.getEncoder().encodeToString(spelling.toByteArray())
                add(Regex(Regex.escape(encoded)) to HIDDEN)
            }
            spellings(userInfo.substringAfter(':', "")).forEach { add(quoted(it) to HIDDEN) }
        }
        // Only where it can be the prefix: as part of a path, or as a value on its own. It may be
        // something as short as "v1", and the rest of the log has to stay readable.
        for (spelling in spellings(profile.pathPrefix)) {
            val inPath = spelling.trim('/')
            if (inPath.isNotEmpty()) {
                add(Regex("(?<=/)" + Regex.escape(inPath) + "(?=[/?\"'`\\s]|$)") to HIDDEN)
            }
            add(quoted(spelling) to HIDDEN)
        }
        // Whatever it is made of, it is somebody's password.
        add(Regex("(?i)(?<=\\bBasic )[A-Za-z0-9+/=_-]{4,}") to HIDDEN)
    }

    fun redact(line: String): String =
        replacements.fold(line) { text, (secret, replacement) -> text.replace(secret, replacement) }

    companion object {
        private const val HIDDEN = "<hidden>"

        /** As a value on its own, in any of the quotes wstunnel puts around one. */
        private fun quoted(value: String) = Regex("(?<=[\"'`])" + Regex.escape(value) + "(?=[\"'`])")

        /** Every way in which [secret] may turn up, the longest first. */
        private fun spellings(secret: String): List<String> =
            if (secret.isBlank()) emptyList()
            else listOf(secret, decoded(secret), encoded(secret))
                .flatMap { listOf(it, it.replace("\\", "\\\\").replace("\"", "\\\"")) }
                .distinct()
                .sortedByDescending { it.length }

        /** `%40` back to `@`. Leaves alone what is not a valid escape. */
        private fun decoded(text: String): String {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                val byte = text.takeIf { it[i] == '%' && i + 2 < it.length }
                    ?.substring(i + 1, i + 3)?.takeIf { hex -> hex.all { it.digitToIntOrNull(16) != null } }
                    ?.toInt(16)
                if (byte != null) {
                    out.write(byte)
                    i += 3
                } else {
                    val end = if (text[i].isHighSurrogate() && i + 1 < text.length) i + 2 else i + 1
                    out.write(text.substring(i, end).toByteArray())
                    i = end
                }
            }
            return out.toString("UTF-8")
        }

        /** What a URL library makes of characters it does not allow. Existing escapes stay. */
        private fun encoded(text: String): String = buildString {
            for (byte in text.toByteArray()) {
                val c = byte.toInt() and 0xff
                if (c in 0x21..0x7e && c.toChar() !in "\"#<>?`{}/;=@[\\]^|") append(c.toChar())
                else append('%').append("%02X".format(c))
            }
        }

        /**
         * The `user:password` of an address, with or without a scheme in front, or null.
         *
         * An unencoded `/` in the password makes it look as if the address ended there and the
         * rest was a path. The one thing that tells them apart is a colon with an `@` somewhere
         * behind it, and where that is a port with a very odd path, hiding too much is the
         * better mistake.
         */
        fun userInfoOf(address: String): String? {
            val rest = address.substringAfter("://")
            val longest = rest.substringBeforeLast('@', "")
            val userInfo =
                if ('/' !in longest || ':' in longest) longest
                else rest.substringBefore('/').substringBeforeLast('@', "")
            return userInfo.ifEmpty { null }
        }

        /**
         * Whether [address] has credentials in it, or is on the way to: until the `@` is typed,
         * `wss://user:password` looks like a host with a port. A real port is a number, though.
         */
        fun mayHaveUserInfo(address: String): Boolean {
            if (userInfoOf(address) != null) return true
            val host = address.substringAfter("://").takeWhile { it !in "/?#" }
            // The colons of an IPv6 address are not followed by a port.
            val name = if (host.startsWith("[")) host.substringAfter(']') else host
            val port = name.substringAfter(':', "")
            return port.isNotEmpty() && !(port.all { it in '0'..'9' } && port.length <= 5)
        }

        /**
         * Whether the credentials in [address] contain a character that ends the host part.
         *
         * Only where that is certain. `host:443/a@b` is a legitimate address.
         */
        fun hasUnencodedUserInfo(address: String): Boolean {
            val rest = address.substringAfter("://")
            val authority = rest.takeWhile { it !in "/?#" }
            if (authority.length == rest.length || '@' in authority) return false
            val port = authority.substringAfterLast(':', "")
            return '@' in rest && port.any { !it.isDigit() } && !authority.endsWith(']')
        }

        /** [address] without its credentials. */
        fun withoutUserInfo(address: String): String {
            val userInfo = userInfoOf(address) ?: return address
            return address.replaceFirst("$userInfo@", "$HIDDEN@")
        }
    }
}
