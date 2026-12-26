package com.github.jaui.wgtun.data

import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.LuminanceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Encoding only. Decoding an image needs `android.graphics`, so it is covered on a device by
 * `ImportUriTest` rather than here.
 */
class QrCodeTest {

    /** Feeds a [QrCode.Grid] back to zxing without going through a Bitmap. */
    private fun readBack(grid: QrCode.Grid): String {
        val matrix = BitMatrix(grid.width, grid.height)
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                if (grid[x, y]) matrix.set(x, y)
            }
        }
        return MultiFormatReader()
            .decode(BinaryBitmap(HybridBinarizer(MatrixLuminanceSource(matrix))))
            .text
    }

    @Test
    fun `an encoded config reads back unchanged`() {
        val text = ConfigExporter.toConfText(
            Profile(
                name = "Zuhause",
                serverUrl = "wss://vpn.example.net:443",
                pathPrefix = "s3cr3t",
                wgConfigOriginal = """
                    [Interface]
                    PrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=
                    Address = 10.44.0.2/32

                    [Peer]
                    PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
                    AllowedIPs = 0.0.0.0/0
                    Endpoint = vpn.example.net:51820
                """.trimIndent(),
            )
        )

        assertEquals(text, readBack(QrCode.encode(text)))
    }

    @Test
    fun `the grid is square and carries a quiet zone`() {
        val grid = QrCode.encode("wg-tun")

        assertEquals(grid.width, grid.height)
        // Four modules of white border on every side, or cameras struggle to find the code.
        for (i in 0 until grid.width) {
            assertTrue("top edge is not blank", !grid[i, 0])
            assertTrue("left edge is not blank", !grid[0, i])
        }
    }

    @Test
    fun `an empty payload is rejected`() {
        val error = runCatching { QrCode.encode("") }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `an oversized payload fails with an explanation instead of a zxing stack trace`() {
        val error = runCatching { QrCode.encode("x".repeat(5000)) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("too large"))
    }

    @Test
    fun `grids compare by content`() {
        // The generated equals on a data class holding an array compares by identity, which would
        // quietly make every comparison here false.
        assertEquals(QrCode.encode("same"), QrCode.encode("same"))
        assertEquals(QrCode.encode("same").hashCode(), QrCode.encode("same").hashCode())
        assertNotEquals(QrCode.encode("same"), QrCode.encode("other"))
    }

    /** zxing has no in-memory source for a BitMatrix, so this is the shortest bridge to one. */
    private class MatrixLuminanceSource(
        private val matrix: BitMatrix,
    ) : LuminanceSource(matrix.width, matrix.height) {

        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            val out = if (row != null && row.size >= width) row else ByteArray(width)
            for (x in 0 until width) out[x] = if (matrix.get(x, y)) 0 else 0xFF.toByte()
            return out
        }

        override fun getMatrix(): ByteArray {
            val out = ByteArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[y * width + x] = if (matrix.get(x, y)) 0 else 0xFF.toByte()
                }
            }
            return out
        }
    }

    @Test
    fun `a large photo is shrunk, a screenshot is not`() {
        assertEquals(1, QrCode.sampleSize(1080, 2400))
        assertEquals(4, QrCode.sampleSize(12000, 9000))
        // Unreadable images report -1.
        assertEquals(1, QrCode.sampleSize(-1, -1))
    }
}
