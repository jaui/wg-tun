package com.github.jaui.wgtun.tunnel

import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import java.io.BufferedReader
import java.io.StringReader

/**
 * Rewrites an exported WireGuard config so it runs through the local wstunnel listener
 * instead of talking to the server directly.
 *
 * The original text is never modified in place — it stays the source of truth and the tunnelled
 * variant is generated on demand. That keeps "direct or through the tunnel" a switch rather than
 * a one-way import.
 *
 * | Field | Value | Why |
 * |---|---|---|
 * | `Endpoint` | `127.0.0.1:<localPort>` | points at the local wstunnel listener |
 * | `MTU` | 1280 | the extra encapsulation otherwise causes UDP fragmentation |
 * | `ExcludedApplications` | our own package added | breaks the routing loop |
 * | `ListenPort` | dropped | would collide with the local listener |
 * | `PersistentKeepalive` | 25 | holds the UDP session open through the tunnel |
 */
object WgConfigTransformer {

    /** Matches the server's MTU; overridable so the trade-off can be measured, not assumed. */
    const val TUNNELLED_MTU = 1280
    const val PERSISTENT_KEEPALIVE_SECONDS = 25
    const val LOOPBACK = "127.0.0.1"

    /**
     * @param original the exported `.conf` text, exactly as WireGuard wrote it
     * @param localPort the port wstunnel listens on locally
     * @param ownPackage this app's package name, excluded so its own wss connection does not
     *        get routed back into the tunnel
     *
     * @throws IllegalArgumentException if the config cannot be tunnelled as-is
     * @throws com.wireguard.config.BadConfigException if the text is not a valid config
     */
    fun tunnelled(
        original: String,
        localPort: Int,
        ownPackage: String,
        mtu: Int = TUNNELLED_MTU,
    ): Config {
        val parsed = Config.parse(BufferedReader(StringReader(original)))

        require(parsed.peers.isNotEmpty()) { "The config has no [Peer] section." }
        require(parsed.peers.size == 1) {
            "The config has ${parsed.peers.size} peers. Only one endpoint can be pointed at the " +
                "local wstunnel listener, so multi-peer configs are not supported yet."
        }

        return Config.Builder()
            .setInterface(rewriteInterface(parsed.`interface`, ownPackage, mtu))
            .addPeer(rewritePeer(parsed.peers.single(), localPort))
            .build()
    }

    /**
     * The config exactly as written, for a profile that connects directly rather than through
     * wstunnel. Nothing is rewritten: there is no local listener to point at and no routing loop
     * to break, so the original endpoint and MTU are what should be used.
     */
    fun verbatim(original: String): Config =
        Config.parse(BufferedReader(StringReader(original)))

    /**
     * The same interface with nobody at the other end, for holding traffic back after a failure.
     *
     * Addresses, routes, DNS servers and the choice of apps are the profile's own, so exactly the
     * traffic that would have gone through the tunnel ends up here. Without an endpoint there is
     * nowhere for WireGuard to send it.
     */
    fun blocking(original: String, ownPackage: String, mtu: Int = TUNNELLED_MTU): Config {
        val parsed = Config.parse(BufferedReader(StringReader(original)))
        return Config.Builder()
            .setInterface(rewriteInterface(parsed.`interface`, ownPackage, mtu))
            .addPeers(
                parsed.peers.map { peer ->
                    Peer.Builder()
                        .setPublicKey(peer.publicKey)
                        .addAllowedIps(peer.allowedIps)
                        .build()
                }
            )
            .build()
    }

    /**
     * What is wrong with a config, in words.
     *
     * Needed because `BadConfigException.message` is null more often than not: the information
     * sits in its section, location and reason. The offending text is quoted only where it cannot
     * be a key — a line that failed to parse may well be one with a private key in it.
     */
    fun describe(e: Throwable): String {
        if (e !is BadConfigException) return e.message ?: "Invalid config."
        val place = listOf(e.section.getName(), e.location.getName())
            .filter { !it.isNullOrBlank() }
            .joinToString(" / ")
        val text = e.text?.toString().orEmpty()
        val quoted = if (text.isBlank()) "" else " \"$text\""
        val isKey = e.location in KEY_LOCATIONS
        val what = when (e.reason) {
            BadConfigException.Reason.INVALID_KEY -> "is not a valid key"
            BadConfigException.Reason.INVALID_NUMBER ->
                if (isKey) "is not a valid number" else "is not a valid number:$quoted"
            BadConfigException.Reason.INVALID_VALUE ->
                if (isKey) "is not a valid value" else "is not a valid value:$quoted"
            BadConfigException.Reason.MISSING_ATTRIBUTE -> "is missing"
            BadConfigException.Reason.MISSING_SECTION -> "section is missing"
            BadConfigException.Reason.SYNTAX_ERROR -> "contains a line that is not \"Key = Value\""
            BadConfigException.Reason.UNKNOWN_ATTRIBUTE -> "contains the unknown entry$quoted"
            BadConfigException.Reason.UNKNOWN_SECTION -> "contains the unknown section$quoted"
            else -> "is invalid"
        }
        return if (place.isEmpty()) "The config $what." else "$place $what."
    }

    private val KEY_LOCATIONS = setOf(
        BadConfigException.Location.PRIVATE_KEY,
        BadConfigException.Location.PUBLIC_KEY,
        BadConfigException.Location.PRE_SHARED_KEY,
    )

    private fun rewriteInterface(original: Interface, ownPackage: String, mtu: Int): Interface {
        val builder = Interface.Builder()
            .setKeyPair(original.keyPair)
            .addAddresses(original.addresses)
            .addDnsServers(original.dnsServers)
            .addDnsSearchDomains(original.dnsSearchDomains)
            // ListenPort is deliberately not carried over: an exported config may pin one, and
            // it would fight the wstunnel listener for the same port.
            .setMtu(mtu)

        // IncludedApplications and ExcludedApplications are mutually exclusive in WireGuard.
        // With an include list our own package simply must not be on it; with an exclude list
        // it has to be added. Either way the app's own traffic stays outside the tunnel.
        if (original.includedApplications.isNotEmpty()) {
            builder.includeApplications(original.includedApplications - ownPackage)
        } else {
            builder.excludeApplications(original.excludedApplications + ownPackage)
        }

        return builder.build()
    }

    private fun rewritePeer(original: Peer, localPort: Int): Peer =
        Peer.Builder()
            .setPublicKey(original.publicKey)
            .addAllowedIps(original.allowedIps)
            .parseEndpoint("$LOOPBACK:$localPort")
            .setPersistentKeepalive(PERSISTENT_KEEPALIVE_SECONDS)
            .apply { original.preSharedKey.ifPresent { setPreSharedKey(it) } }
            .build()

    /**
     * Best-effort host and port from the original `Endpoint`, to pre-fill the wstunnel server
     * fields in the UI.
     *
     * Deliberately *not* used to derive the forwarding target: the server runs with
     * `--restrict-to localhost:51820`, so from its point of view the destination is its own
     * loopback, not the public address in this config.
     */
    fun originalEndpoint(original: String): Pair<String, Int>? = runCatching {
        val endpoint = Config.parse(BufferedReader(StringReader(original)))
            .peers.firstOrNull()?.endpoint?.orElse(null) ?: return null
        endpoint.host to endpoint.port
    }.getOrNull()
}
