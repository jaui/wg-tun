package com.github.jaui.wgtun.data

import com.github.jaui.wgtun.tunnel.WgTunnel
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.util.zip.ZipInputStream

/** One tunnel found in an import, whether or not it turned out to be usable. */
data class ImportedTunnel(
    /** Tunnel name, already sanitised to what WireGuard accepts. */
    val name: String,
    /** The entry name as it appeared in the archive, for messages the user has to make sense of. */
    val sourceName: String,
    /** The `.conf` text verbatim. Stays the source of truth; the tunnelled variant is derived. */
    val originalText: String,
    /** Host from the original `Endpoint`, used to pre-fill the server field. */
    val endpointHost: String?,
    /** Why this entry cannot be used, or null if it is fine. */
    val problem: String?,
) {
    val isUsable: Boolean get() = problem == null
    val wasRenamed: Boolean get() = name != sourceName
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

    private fun readEntry(sourceName: String, text: String): ImportedTunnel {
        val name = WgTunnel.sanitiseName(sourceName)

        val parsed = runCatching { Config.parse(BufferedReader(StringReader(text))) }
        val config = parsed.getOrNull()

        val problem = when {
            parsed.isFailure -> when (val e = parsed.exceptionOrNull()) {
                is BadConfigException -> "not a valid WireGuard config (${e.reason})"
                else -> "could not be read (${e?.message ?: "unknown error"})"
            }
            config!!.peers.isEmpty() -> "has no [Peer] section"
            config.peers.size > 1 ->
                "has ${config.peers.size} peers; only one endpoint can point at the local listener"
            else -> null
        }

        return ImportedTunnel(
            name = name,
            sourceName = sourceName,
            originalText = text,
            // Only the host is taken, and only to pre-fill the server field. The forwarding
            // target is deliberately NOT derived from it: the server runs with
            // --restrict-to localhost:51820, so from its side the destination is its own
            // loopback, not the public address in this config.
            endpointHost = config?.peers?.firstOrNull()?.endpoint?.orElse(null)?.host,
            problem = problem,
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
