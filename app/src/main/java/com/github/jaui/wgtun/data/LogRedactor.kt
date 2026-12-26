package com.github.jaui.wgtun.data

import java.util.Base64

/**
 * Takes a profile's secrets out of what wstunnel prints.
 *
 * At its usual level wstunnel names none of them. With `RUST_LOG=debug` or `trace` — which the user
 * can set, and an imported file as well — it prints its whole configuration and every request, and
 * the log is what gets pasted into bug reports.
 */
class LogRedactor(profile: Profile) {

    private val replacements: List<Pair<Regex, String>> = buildList {
        for (userInfo in listOfNotNull(userInfoOf(profile.serverUrl), userInfoOf(profile.httpProxy))) {
            add(Regex(Regex.escape(userInfo) + "(?=@)") to HIDDEN)
            // As it goes over the wire, in an Authorization header.
            val encoded = Base64.getEncoder().encodeToString(userInfo.toByteArray())
            add(Regex(Regex.escape(encoded)) to HIDDEN)
            val password = userInfo.substringAfter(':', "")
            if (password.isNotEmpty()) add(quoted(password) to HIDDEN)
        }
        // Only where it can be the prefix: as part of a path, or as a value on its own. It may be
        // something as short as "v1", and the rest of the log has to stay readable.
        if (profile.pathPrefix.isNotBlank()) {
            val prefix = profile.pathPrefix.trim('/')
            add(Regex("(?<=/)" + Regex.escape(prefix) + "(?=[/?\"\\s]|$)") to HIDDEN)
            add(quoted(profile.pathPrefix) to HIDDEN)
        }
    }

    fun redact(line: String): String =
        replacements.fold(line) { text, (secret, replacement) -> text.replace(secret, replacement) }

    companion object {
        private const val HIDDEN = "<hidden>"

        private fun quoted(value: String) = Regex("(?<=\")" + Regex.escape(value) + "(?=\")")

        /** The `user:password` of an address, with or without a scheme in front, or null. */
        fun userInfoOf(address: String): String? {
            val authority = address.substringAfter("://").substringBefore('/')
            return if ('@' in authority) authority.substringBeforeLast('@').ifEmpty { null } else null
        }

        /** [address] without its credentials. */
        fun withoutUserInfo(address: String): String {
            val userInfo = userInfoOf(address) ?: return address
            return address.replaceFirst("$userInfo@", "$HIDDEN@")
        }
    }
}
