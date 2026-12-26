package com.github.jaui.wgtun.data

import com.github.jaui.wgtun.tunnel.WgTunnel
import com.wireguard.android.backend.Tunnel
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes profiles back out as `.conf` files, single or zipped.
 *
 * The counterpart of [ConfigImporter], and deliberately symmetric with it: what this produces
 * must come back through that unchanged. The shape is the official app's export — a flat ZIP with
 * one `.conf` per tunnel, named after it — so an export from here drops straight into the
 * WireGuard app, and vice versa.
 *
 * What is *not* the same is the wstunnel block ([WsTunnelConf]), which rides along as comments.
 * The official app ignores it; wg-tun reads it back.
 */
object ConfigExporter {

    const val ZIP_FILE_NAME = "wg-tun-export.zip"
    const val ZIP_MIME_TYPE = "application/zip"

    /**
     * Says nothing about the content, and that is the point. Android appends the extension that
     * belongs to the type, so "text/plain" turns `home.conf` into `home.conf.txt`, which the
     * official app refuses to import.
     */
    const val CONF_MIME_TYPE = "application/octet-stream"

    /**
     * The `.conf` text: wstunnel block, blank line, WireGuard config.
     *
     * Any block already sitting in [Profile.wgConfigOriginal] is removed first — otherwise
     * exporting something that was imported would stack a stale block on top of the current one.
     */
    fun toConfText(profile: Profile, includeSecrets: Boolean = true): String {
        val block = WsTunnelConf.render(profile, includeSecrets)
        val wireGuard = WsTunnelConf.strip(profile.wgConfigOriginal).trim()
        // A transport-only profile has no WireGuard half; the block alone is the whole file.
        return if (wireGuard.isEmpty()) block else "$block\n$wireGuard\n"
    }

    /**
     * A file name for [profile], with the `.conf` suffix.
     *
     * Restricted to the characters WireGuard allows in a tunnel name, because the official app
     * names the tunnel after the file and refuses one with any others. The length cap is looser
     * than [Tunnel.NAME_MAX_LENGTH] though: profile names are free-form and truncating
     * "Zuhause-Glasfaser" to 15 characters in the file listing helps nobody. The real name travels
     * in the block.
     */
    fun fileName(profile: Profile): String {
        val cleaned = profile.name.trim()
            .map { if (WgTunnel.isNameChar(it)) it else '-' }
            .joinToString("")
            .trim('-')
            .take(MAX_NAME_LENGTH)
        return (cleaned.ifEmpty { "profile" }) + ".conf"
    }

    /**
     * Writes every profile into one flat ZIP and closes [out].
     *
     * Unlike the official app's exporter this has to cope with collisions: WireGuard tunnel names
     * are unique by construction, wg-tun profile names are not, and two profiles both called
     * "Default" must not silently become one entry.
     */
    fun toZip(profiles: List<Profile>, out: OutputStream, includeSecrets: Boolean = true) {
        val taken = mutableSetOf<String>()
        ZipOutputStream(out).use { zip ->
            for (profile in profiles) {
                val base = fileName(profile).removeSuffix(CONF_SUFFIX)
                var name = base + CONF_SUFFIX
                var suffix = 2
                while (!taken.add(name.lowercase())) {
                    name = "$base-$suffix$CONF_SUFFIX"
                    suffix++
                }
                zip.putNextEntry(ZipEntry(name))
                zip.write(toConfText(profile, includeSecrets).toByteArray())
                zip.closeEntry()
            }
        }
    }

    private const val CONF_SUFFIX = ".conf"

    /** Generous, but short of what a file system or a ZIP viewer starts truncating on its own. */
    private const val MAX_NAME_LENGTH = 64
}
