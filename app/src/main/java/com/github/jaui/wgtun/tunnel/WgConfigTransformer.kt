package com.github.jaui.wgtun.tunnel

import com.github.jaui.wgtun.BuildConfig
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import java.io.BufferedReader
import java.io.StringReader

/** A config that parses but must not be started. The message is meant for the user. */
class UnusableConfigException(override val message: String) : IllegalArgumentException(message)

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
     * @throws UnusableConfigException if the config cannot be tunnelled as-is
     * @throws com.wireguard.config.BadConfigException if the text is not a valid config
     */
    fun tunnelled(
        original: String,
        localPort: Int,
        ownPackage: String,
        mtu: Int = TUNNELLED_MTU,
    ): Config {
        val parsed = Config.parse(BufferedReader(StringReader(original)))
        trafficProblem(parsed, tunnelled = true, ownPackage)?.let { throw UnusableConfigException(it) }

        return Config.Builder()
            .setInterface(rewriteInterface(parsed.`interface`, ownPackage, mtu))
            .addPeer(rewritePeer(parsed.peers.single(), localPort))
            .build()
    }

    /**
     * The config exactly as written, for a profile that connects directly rather than through
     * wstunnel. Nothing is rewritten: there is no local listener to point at and no routing loop
     * to break, so the original endpoint and MTU are what should be used.
     *
     * @throws UnusableConfigException if nothing could go through it
     */
    fun verbatim(original: String): Config {
        val parsed = Config.parse(BufferedReader(StringReader(original)))
        trafficProblem(parsed, tunnelled = false)?.let { throw UnusableConfigException(it) }
        return parsed
    }

    /**
     * Why nothing would go through [config] although WireGuard accepts it, or null.
     *
     * The one check for the form, the raw text, an import and every start. Android takes its
     * routes from the allowed IPs: without any, the interface comes up, reports itself as
     * connected and all traffic goes past it.
     *
     * One peer that works is enough. Another one may have no endpoint, because it connects to
     * this device by itself, and allowed IPs that cover a few networks only are a choice. But
     * the two have to come together in one peer: an endpoint without allowed IPs carries nothing.
     */
    fun trafficProblem(
        config: Config,
        tunnelled: Boolean,
        ownPackage: String = BuildConfig.APPLICATION_ID,
    ): String? {
        val peers = config.peers
        return when {
            tunnelled && isOnlyFor(ownPackage, config.`interface`) -> ONLY_THIS_APP
            peers.isEmpty() -> "The config has no [Peer] section."
            tunnelled && peers.size > 1 ->
                "The config has ${peers.size} peers. Only one endpoint can be pointed at the " +
                    "local wstunnel listener, so multi-peer configs are not supported yet."
            peers.all { it.allowedIps.isEmpty() } ->
                "The config has no allowed IPs, so no traffic would go through the tunnel. For " +
                    "all traffic, enter 0.0.0.0/0, ::/0."
            tunnelled -> null
            peers.none { it.endpoint.isPresent } ->
                "Without wstunnel, at least one peer needs an endpoint to connect to."
            peers.none { it.endpoint.isPresent && it.allowedIps.isNotEmpty() } ->
                "The peer with an endpoint has no allowed IPs, so no traffic would go to it."
            else -> null
        }
    }

    /**
     * Why a start of this config would fail or be pointless, or null if there is no reason.
     *
     * Goes through the very transformation a start applies, so the two cannot disagree.
     */
    fun problem(original: String, tunnelled: Boolean): String? = runCatching {
        if (tunnelled) tunnelled(original, localPort = 51820, ownPackage = BuildConfig.APPLICATION_ID)
        else verbatim(original)
    }.exceptionOrNull()?.let(::describe)

    /**
     * The same interface with nobody at the other end, for holding traffic back after a failure.
     *
     * Addresses, routes, DNS servers and the choice of apps are the profile's own, so exactly the
     * traffic that would have gone through the tunnel ends up here. Without an endpoint there is
     * nowhere for WireGuard to send it.
     *
     * @throws UnusableConfigException if it would hold nothing back
     */
    fun blocking(original: String, ownPackage: String, mtu: Int = TUNNELLED_MTU): Config {
        val parsed = Config.parse(BufferedReader(StringReader(original)))
        if (parsed.peers.all { it.allowedIps.isEmpty() }) {
            throw UnusableConfigException("The config has no allowed IPs, so there is nothing to block.")
        }
        if (isOnlyFor(ownPackage, parsed.`interface`)) throw UnusableConfigException(ONLY_THIS_APP)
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
     * be a key — a line that failed to parse may well be one with a private key in it, and what is
     * returned here ends up in dialogs, the log and the notification.
     */
    fun describe(e: Throwable): String {
        // Only what was written here is known to be free of anything from the config.
        if (e is UnusableConfigException) return e.message
        if (e !is BadConfigException) return "Invalid config."
        val place = listOf(e.section.getName(), e.location.getName())
            .filter { !it.isNullOrBlank() }
            .joinToString(" / ")
        val text = e.text?.toString().orEmpty()
        val quoted = quote(text)
        val isKey = e.location in KEY_LOCATIONS
        val what = when (e.reason) {
            BadConfigException.Reason.INVALID_KEY -> "is not a valid key"
            BadConfigException.Reason.INVALID_NUMBER ->
                if (isKey || quoted.isEmpty()) "is not a valid number"
                else "is not a valid number:$quoted"
            BadConfigException.Reason.INVALID_VALUE ->
                if (isKey || quoted.isEmpty()) "is not a valid value"
                else "is not a valid value:$quoted"
            BadConfigException.Reason.MISSING_ATTRIBUTE -> "is missing"
            BadConfigException.Reason.MISSING_SECTION -> "section is missing"
            BadConfigException.Reason.SYNTAX_ERROR -> "contains a line that is not \"Key = Value\""
            BadConfigException.Reason.UNKNOWN_ATTRIBUTE ->
                if (quoted.isEmpty()) "contains an unknown entry" else "contains the unknown entry$quoted"
            // Also what a line in front of the first section is reported as, whatever is in it.
            // Usually [Interface] got lost there, and the line is the private key.
            BadConfigException.Reason.UNKNOWN_SECTION -> when {
                !text.startsWith("[") -> "has a line before its first section, so [Interface] is probably missing"
                quoted.isEmpty() -> "contains an unknown section"
                else -> "contains the unknown section$quoted"
            }
            else -> "is invalid"
        }
        return if (place.isEmpty()) "The config $what." else "$place $what."
    }

    /** ` "text"`, cut to a readable length, or nothing at all if it could be a secret. */
    private fun quote(text: String): String {
        if (text.isBlank() || '@' in text || KEY_LIKE.findAll(text).any { isKeyLike(it.value) }) return ""
        val printable = text.filterNot { it.isISOControl() }
        val shown = if (printable.length > MAX_QUOTED) printable.take(MAX_QUOTED) + "…" else printable
        return " \"$shown\""
    }

    /**
     * Whether a run of base64 characters may be a key, or what is left of one.
     *
     * Nothing a config legitimately has in these places gets there: addresses are interrupted by
     * dots and colons, and the names of apps and of WireGuard's own entries have no digits.
     */
    private fun isKeyLike(run: String): Boolean = run.length >= 32 ||
        (run.any { it.isLowerCase() } && run.any { it.isUpperCase() } &&
            run.any { it.isDigit() || it == '+' || it == '/' })

    private val KEY_LIKE = Regex("[A-Za-z0-9+/=]{12,}")
    private const val MAX_QUOTED = 60

    private val KEY_LOCATIONS = setOf(
        BadConfigException.Location.PRIVATE_KEY,
        BadConfigException.Location.PUBLIC_KEY,
        BadConfigException.Location.PRE_SHARED_KEY,
    )

    /** Its own traffic has to stay outside, and a list without any app means all apps to Android. */
    private fun isOnlyFor(ownPackage: String, config: Interface): Boolean =
        config.includedApplications.isNotEmpty() && (config.includedApplications - ownPackage).isEmpty()

    private const val ONLY_THIS_APP = "The config is only for this app itself, whose traffic " +
        "cannot go through its own tunnel. Name other apps in IncludedApplications, or none."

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
