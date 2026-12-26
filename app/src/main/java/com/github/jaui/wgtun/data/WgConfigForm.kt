package com.github.jaui.wgtun.data

import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.KeyPair
import java.io.BufferedReader
import java.io.StringReader

/** One `[Peer]` section, string-backed so a half-typed value does not have to be valid. */
data class WgPeerForm(
    val publicKey: String = "",
    val preSharedKey: String = "",
    val allowedIps: String = "",
    val endpoint: String = "",
    val persistentKeepalive: String = "",
) {

    /** A card that was added and never filled in. Anything typed into it makes it a peer. */
    val isBlank: Boolean
        get() = publicKey.isBlank() && preSharedKey.isBlank() && allowedIps.isBlank() &&
            endpoint.isBlank() && persistentKeepalive.isBlank()

    companion object {
        fun from(peer: Peer) = WgPeerForm(
            publicKey = peer.publicKey.toBase64(),
            preSharedKey = peer.preSharedKey.map { it.toBase64() }.orElse(""),
            allowedIps = peer.allowedIps.joinToString(", "),
            endpoint = peer.endpoint.map { it.toString() }.orElse(""),
            persistentKeepalive = peer.persistentKeepalive.map { it.toString() }.orElse(""),
        )
    }
}

/**
 * A WireGuard config as an editable form.
 *
 * The counterpart to [com.github.jaui.wgtun.ui.FormState] for the WireGuard half: strings
 * everywhere, so the editor never has to reject a keystroke, and one round of validation at the
 * end. Building and validating both go through the official `Config.Builder`, which already knows
 * what a valid address list or endpoint looks like — a second opinion here would only drift from
 * the one that actually runs the tunnel.
 *
 * [from] returns null for text that does not parse. That is the signal for the editor to fall back
 * to raw-text editing rather than to silently drop whatever it did not understand.
 */
data class WgConfigForm(
    val privateKey: String = "",
    val addresses: String = "",
    val dnsServers: String = "",
    val listenPort: String = "",
    val mtu: String = "",
    val excludedApplications: String = "",
    /** The opposite of [excludedApplications]: only these apps use the tunnel. Never both. */
    val includedApplications: String = "",
    val peers: List<WgPeerForm> = listOf(WgPeerForm()),
) {

    /** The public key derived from [privateKey], or null while it is not a valid key. */
    val publicKey: String?
        get() = runCatching { KeyPair(com.wireguard.crypto.Key.fromBase64(privateKey)) }
            .getOrNull()?.publicKey?.toBase64()

    /**
     * Serialises back to `.conf` text, or throws with the reason it cannot.
     *
     * Note that this is a *re-serialisation*: comments and field order in the original file do not
     * survive it. That is why the editor only calls this once a structured field has actually been
     * changed — an untouched config stays byte-for-byte as it was imported.
     */
    fun toConfigText(): String {
        val interfaceSection = Interface.Builder().apply {
            parsePrivateKey(privateKey.trim())
            if (addresses.isNotBlank()) parseAddresses(addresses)
            if (dnsServers.isNotBlank()) parseDnsServers(dnsServers)
            if (listenPort.isNotBlank()) parseListenPort(listenPort.trim())
            if (mtu.isNotBlank()) parseMtu(mtu.trim())
            if (excludedApplications.isNotBlank()) parseExcludedApplications(excludedApplications)
            if (includedApplications.isNotBlank()) parseIncludedApplications(includedApplications)
        }.build()

        val built = peers.filter { !it.isBlank }.map { peer ->
            Peer.Builder().apply {
                parsePublicKey(peer.publicKey.trim())
                if (peer.preSharedKey.isNotBlank()) parsePreSharedKey(peer.preSharedKey.trim())
                if (peer.allowedIps.isNotBlank()) parseAllowedIPs(peer.allowedIps)
                if (peer.endpoint.isNotBlank()) parseEndpoint(peer.endpoint.trim())
                if (peer.persistentKeepalive.isNotBlank()) {
                    parsePersistentKeepalive(peer.persistentKeepalive.trim())
                }
            }.build()
        }

        return Config.Builder()
            .setInterface(interfaceSection)
            .addPeers(built)
            .build()
            .toWgQuickString()
    }

    /** Peers with something in them. An empty card the user added and left blank does not count. */
    val configuredPeers: Int get() = peers.count { !it.isBlank }

    /**
     * A human-readable reason this cannot be serialised, or null.
     *
     * @param tunnelled whether the config will be routed through wstunnel. Only then is a single
     *        peer required: the forwarder points one endpoint at the local listener, so a second
     *        peer would have nowhere to go. Running direct there is no such constraint, and
     *        refusing multi-peer configs anyway would make this app strictly worse than the
     *        official one for a case it handles fine.
     */
    fun validationError(tunnelled: Boolean = true): String? = when {
        privateKey.isBlank() -> "The interface needs a private key."
        peers.none { it.publicKey.isNotBlank() } -> "At least one peer needs a public key."
        // Not dropped silently: the pre-shared key in it may exist nowhere else.
        firstPeer { it.publicKey.isBlank() } != null ->
            "${firstPeer { it.publicKey.isBlank() }} has no public key. Enter one, or remove the peer."
        tunnelled && configuredPeers > 1 ->
            "Only one peer can be routed through wstunnel — its endpoint is what gets pointed at " +
                "the local listener. Turn \"Route through wstunnel\" off to use all $configuredPeers."
        // Valid WireGuard, but Android gets no route from it. The tunnel would report itself as
        // connected while all traffic goes past it.
        firstPeer { it.allowedIps.isBlank() } != null ->
            "${firstPeer { it.allowedIps.isBlank() }} has no allowed IPs, so no traffic would go " +
                "through the tunnel. For all traffic, enter 0.0.0.0/0, ::/0."
        !tunnelled && peers.all { it.endpoint.isBlank() } ->
            "Without wstunnel, at least one peer needs an endpoint to connect to."
        excludedApplications.isNotBlank() && includedApplications.isNotBlank() ->
            "Only one of excluded and included applications can be set."
        else -> runCatching { toConfigText() }.exceptionOrNull()?.let(WgConfigTransformer::describe)
    }

    /** "Peer 2" for the first peer matching [predicate], numbered as in the editor. */
    private fun firstPeer(predicate: (WgPeerForm) -> Boolean): String? = peers
        .indexOfFirst { !it.isBlank && predicate(it) }
        .takeIf { it >= 0 }
        ?.let { "Peer ${it + 1}" }

    companion object {
        /** @return null when [text] is not a WireGuard config this can round-trip. */
        fun from(text: String): WgConfigForm? {
            if (text.isBlank()) return WgConfigForm()
            val config = runCatching {
                Config.parse(BufferedReader(StringReader(WsTunnelConf.strip(text))))
            }.getOrNull() ?: return null

            val iface = config.`interface`
            return WgConfigForm(
                privateKey = iface.keyPair.privateKey.toBase64(),
                addresses = iface.addresses.joinToString(", "),
                dnsServers = (iface.dnsServers.map { it.hostAddress ?: it.toString() } +
                    iface.dnsSearchDomains).joinToString(", "),
                listenPort = iface.listenPort.map { it.toString() }.orElse(""),
                mtu = iface.mtu.map { it.toString() }.orElse(""),
                excludedApplications = iface.excludedApplications.joinToString(", "),
                includedApplications = iface.includedApplications.joinToString(", "),
                peers = config.peers.map(WgPeerForm::from).ifEmpty { listOf(WgPeerForm()) },
            )
        }

        /** A fresh key pair, as the editor's "generate" button. */
        fun generatePrivateKey(): String = KeyPair().privateKey.toBase64()
    }
}
