package com.github.jaui.wgtun.tunnel

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.cert.Certificate
import java.util.Base64

/**
 * Hands Android's trusted CAs to wstunnel.
 *
 * The bundled binary looks for CA certificates where a Linux distribution keeps them, finds
 * nothing on Android and then trusts nobody: with verification switched on, every handshake
 * failed whatever certificate the server had. `SSL_CERT_FILE` is the way it accepts a list from
 * outside, so the system's list is written to a file of our own and passed on.
 */
internal object SystemCertificates {

    private const val FILE_NAME = "ca-certificates.pem"
    private const val PEM_LINE_LENGTH = 64

    /**
     * Writes the CAs this device trusts — preinstalled ones and any the user added, minus what
     * they switched off — into [directory].
     *
     * Rewritten on every start: a CA that has been revoked must not survive in a stale copy.
     *
     * @throws IllegalStateException if there is not a single one to be had
     */
    fun export(directory: File): File {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        return write(
            certificates = store.aliases().asSequence().mapNotNull { store.getCertificate(it) },
            target = File(directory, FILE_NAME),
        )
    }

    /** Through a temporary file, so a reader never sees half a list. */
    fun write(certificates: Sequence<Certificate>, target: File): File {
        val temporary = File(target.path + ".tmp")
        val encoder = Base64.getMimeEncoder(PEM_LINE_LENGTH, "\n".toByteArray())
        var count = 0
        temporary.bufferedWriter().use { out ->
            for (certificate in certificates) {
                out.append("-----BEGIN CERTIFICATE-----\n")
                    .append(encoder.encodeToString(certificate.encoded))
                    .append("\n-----END CERTIFICATE-----\n")
                count++
            }
        }
        check(count > 0) {
            temporary.delete()
            "This device's list of trusted certificates could not be read, so the server's " +
                "certificate cannot be verified."
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return target
    }
}
