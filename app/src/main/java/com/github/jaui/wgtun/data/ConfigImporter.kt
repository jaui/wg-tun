package com.github.jaui.wgtun.data

import com.github.jaui.wgtun.tunnel.WgConfigTransformer
import com.github.jaui.wgtun.tunnel.WgTunnel
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.util.zip.ZipInputStream

/** One tunnel found in an import, whether or not it turned out to be usable. */
data class ImportedTunnel(
    /** What the profile will be called: the name in the block if there is one, or the file's. */
    val name: String,
    /** The entry name as it appeared in the archive, for messages the user has to make sense of. */
    val sourceName: String,
    /** The `.conf` text verbatim. Stays the source of truth; the tunnelled variant is derived. */
    val originalText: String,
    /** Host from the original `Endpoint`, used to pre-fill the server field. */
    val endpointHost: String?,
    /** Why this entry cannot be used, or null if it is fine. */
    val problem: String?,
    /** The wstunnel block this file carried, or null if it came from somewhere that writes none. */
    val wstunnel: WsTunnelSettings? = null,
    val peerCount: Int = 1,
    /**
     * Whether this config can be routed through wstunnel at all.
     *
     * False for a multi-peer config: the forwarder points a single endpoint at the local
     * listener. Such a profile is imported as a direct one rather than refused.
     */
    val tunnellable: Boolean = true,
) {
    val isUsable: Boolean get() = problem == null

    /** The name of the network interface, which WireGuard is a lot stricter about. */
    val tunnelName: String get() = WgTunnel.sanitiseName(name)
    val wasRenamed: Boolean get() = tunnelName != name

    /**
     * Folds this tunnel into a profile.
     *
     * A wstunnel block, when there is one, wins over everything guessed: it holds what the
     * exporting device actually used. Without one, only the endpoint *host* is borrowed, and only
     * to pre-fill an empty server field.
     *
     * `remoteHost` and `remotePort` are never derived from the endpoint. The wstunnel server runs
     * with `--restrict-to localhost:51820`, so from its point of view the forwarding target is its
     * own loopback — taking the public address from the config would produce a setting that looks
     * plausible and never works. The port is assumed to be 443 for the same kind of reason: the
     * endpoint port is WireGuard's UDP port, not the websocket's.
     *
     * @param base the profile being overwritten, so an id and deliberate edits survive an import.
     */
    fun toProfile(base: Profile = Profile()): Profile {
        // A profile still called "Default" is almost certainly unnamed rather than deliberately
        // named, so the imported tunnel gets to name it.
        val profileName =
            if (base.name.isBlank() || base.name == Profile().name) name else base.name

        val merged = base.copy(
            wgConfigOriginal = originalText,
            name = profileName,
            // Always derived, never carried: one name in the app.
            tunnelName = WgTunnel.sanitiseName(profileName),
            serverUrl = when {
                base.serverUrl.isNotBlank() -> base.serverUrl
                endpointHost != null -> "wss://$endpointHost:443"
                else -> base.serverUrl
            },
        )
        val applied = wstunnel?.applyTo(merged) ?: merged
        // A config wstunnel cannot carry lands as a direct profile, whatever the block says.
        return applied.copy(tunnelEnabled = applied.tunnelEnabled && tunnellable)
    }

    /**
     * What somebody should know before using a file they were given.
     *
     * These settings do what they say, but they are easily overlooked in the editor and decide who
     * gets to see the connection. Taken from the finished profile and not from the file: a plain
     * WireGuard config says nothing about certificates, and is imported without checking them.
     */
    fun remarks(): List<String> = with(toProfile()) {
        buildList {
            if (tunnelEnabled && isUnencrypted) {
                add("connects without encryption (ws://), so anyone in between can read the path prefix")
            } else if (tunnelEnabled && !tlsVerify) {
                add(
                    "does not verify the server's TLS certificate, so anyone in between can read " +
                        "the path prefix. The switch for that is in the editor"
                )
            }
            if (localBind.isNotBlank() && localBind !in LOOPBACK_NAMES) {
                add("listens on ${shortened(localBind)}, so other devices may be able to use the tunnel")
            }
            if (httpProxy.isNotBlank()) {
                add("connects through the proxy ${shortened(LogRedactor.withoutUserInfo(httpProxy))}")
            }
            if (remoteHost.isNotBlank() && remoteHost !in LOOPBACK_NAMES) {
                add("asks the server to forward to ${shortened(remoteHost)}")
            }
            if (rustLog.isNotBlank() && rustLog != Profile().rustLog) {
                add("sets the log level to ${shortened(rustLog)}")
            }
        }
    }

    /** The file is somebody else's, and nothing limits what it has in these places. */
    private fun shortened(value: String): String =
        if (value.length > MAX_REMARK_VALUE) value.take(MAX_REMARK_VALUE) + "…" else value

    private companion object {
        const val MAX_REMARK_VALUE = 80
        val LOOPBACK_NAMES = setOf(Profile.LOOPBACK, "localhost", "::1", "[::1]")
    }
}

data class ImportResult(
    val tunnels: List<ImportedTunnel>,
    /** Entries that were not even candidates, with the reason. */
    val skipped: List<String>,
) {
    val usable: List<ImportedTunnel> get() = tunnels.filter { it.isUsable }
    val isEmpty: Boolean get() = tunnels.isEmpty()
}

/**
 * Reads WireGuard configs out of the official app's ZIP export, or out of a single `.conf`.
 *
 * The export is flat: one `.conf` per tunnel, the file name being the tunnel name.
 *
 * Parsing is delegated to [Config.parse] from the WireGuard library rather than reimplemented —
 * it already knows the quirks, and a second parser would drift from the one that actually runs
 * the tunnel.
 *
 * A broken entry does not fail the import. Each is reported individually, because a ZIP with
 * four tunnels of which one has a typo should still yield the other three.
 */
object ConfigImporter {

    /** A .conf is well under 2 KB; anything far larger is not one. */
    const val MAX_ENTRY_BYTES = 128 * 1024

    /** Caps on an untrusted archive, so a malicious or broken file cannot exhaust memory. */
    const val MAX_ENTRIES = 64
    const val MAX_TOTAL_BYTES = 8 * 1024 * 1024

    /**
     * All three ZIP signatures, not just the local file header: an empty archive carries only
     * the end-of-central-directory record, and matching `PK\03\04` alone would misreport it as
     * a malformed `.conf` instead of an archive without configs.
     */
    private val ZIP_MAGICS = listOf(
        byteArrayOf(0x50, 0x4B, 0x03, 0x04), // local file header
        byteArrayOf(0x50, 0x4B, 0x05, 0x06), // end of central directory (empty archive)
        byteArrayOf(0x50, 0x4B, 0x07, 0x08), // spanned archive marker
    )

    /**
     * @param input the picked document
     * @param displayName the document's name, used as the tunnel name when the file is a bare
     *        `.conf` rather than an archive
     */
    fun import(input: InputStream, displayName: String?): ImportResult {
        val bytes = input.readAtMost(MAX_TOTAL_BYTES)
        return if (ZIP_MAGICS.any { bytes.startsWith(it) }) {
            importZip(bytes)
        } else {
            val name = displayName?.substringBeforeLast('.') ?: "imported"
            ImportResult(listOf(readEntry(name, String(bytes))), emptyList())
        }
    }

    private fun importZip(bytes: ByteArray): ImportResult {
        val tunnels = mutableListOf<ImportedTunnel>()
        val skipped = mutableListOf<String>()

        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (tunnels.size + skipped.size >= MAX_ENTRIES) {
                    skipped += "stopped after $MAX_ENTRIES entries"
                    break
                }
                if (entry.isDirectory) continue

                // Only the base name is ever used, so a crafted path like ../../x.conf cannot
                // escape anywhere: nothing is written to disk and the directory part is dropped.
                val fileName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                if (!fileName.endsWith(".conf", ignoreCase = true)) {
                    skipped += "$fileName (not a .conf)"
                    continue
                }

                val content = zip.readAtMost(MAX_ENTRY_BYTES + 1)
                if (content.size > MAX_ENTRY_BYTES) {
                    skipped += "$fileName (larger than ${MAX_ENTRY_BYTES / 1024} KB)"
                    continue
                }

                tunnels += readEntry(fileName.dropLast(".conf".length), String(content))
            }
        }
        return ImportResult(tunnels, skipped)
    }

    private fun readEntry(sourceName: String, content: String): ImportedTunnel {
        // Windows puts an invisible mark in front, which makes `[Interface]` an unknown section.
        val text = content.removePrefix("\uFEFF")
        // The user's own name for it, down to the umlauts. Only without control characters: those
        // would end the line it is written to in an export.
        val fileName = sourceName.filterNot { it.isISOControl() }.trim().ifEmpty { "imported" }
        val wstunnel = WsTunnelConf.parse(text)
        // The block's own `Name` wins over the file name it happened to be saved under.
        val name = wstunnel?.name ?: fileName

        // Stored without the block: `wgConfigOriginal` stays pure WireGuard, and the transport
        // settings live in their own columns. Keeping both would let them drift apart.
        //
        // Only touched when there actually was a block. A file from anywhere else stays verbatim,
        // down to its trailing newline — that is the contract the whole app is built on.
        val wireGuard = if (wstunnel == null) text else WsTunnelConf.strip(text).trim()

        // A wg-tun export of a transport-only profile is nothing but the block. That is a
        // complete, usable profile here even though it is not a WireGuard config at all.
        if (wireGuard.isEmpty() && wstunnel != null) {
            return ImportedTunnel(
                name = name,
                sourceName = sourceName,
                originalText = "",
                endpointHost = null,
                problem = null,
                wstunnel = wstunnel,
            )
        }

        val parsed = runCatching { Config.parse(BufferedReader(StringReader(wireGuard))) }
        val config = parsed.getOrNull()

        // A multi-peer config is perfectly valid WireGuard; it just cannot be routed through
        // wstunnel, because the forwarder points one endpoint at the local listener. So it comes
        // in as a direct profile rather than being rejected -- refusing it outright would make
        // this app worse than the official one at a case that app handles fine.
        val tunnellable = (config?.peers?.size ?: 0) <= 1

        val problem = when {
            config == null -> "not a valid WireGuard config: " +
                WgConfigTransformer.describe(parsed.exceptionOrNull()!!)
            config.peers.isEmpty() -> "has no [Peer] section"
            else -> WgConfigTransformer.trafficProblem(
                config,
                tunnelled = tunnellable && wstunnel?.tunnelEnabled != false,
            )
        }

        return ImportedTunnel(
            name = name,
            sourceName = sourceName,
            originalText = wireGuard,
            // Only the host is taken, and only to pre-fill the server field. The forwarding
            // target is deliberately NOT derived from it: the server runs with
            // --restrict-to localhost:51820, so from its side the destination is its own
            // loopback, not the public address in this config.
            endpointHost = config?.peers?.firstOrNull()?.endpoint?.orElse(null)?.host,
            problem = problem,
            wstunnel = wstunnel,
            peerCount = config?.peers?.size ?: 0,
            tunnellable = tunnellable,
        )
    }

    /**
     * Whether [name] had to be changed to satisfy WireGuard's rules: at most
     * [Tunnel.NAME_MAX_LENGTH] characters from `[a-zA-Z0-9_=+.-]`.
     */
    fun isNameAcceptable(name: String): Boolean = !Tunnel.isNameInvalid(name)

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun InputStream.readAtMost(limit: Int): ByteArray {
        val buffer = ByteArray(8 * 1024)
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read <= 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
