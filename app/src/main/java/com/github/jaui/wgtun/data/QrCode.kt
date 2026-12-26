package com.github.jaui.wgtun.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR codes in both directions: reading one out of a picked image, and drawing one for a profile.
 *
 * Reading mirrors the official app's `QrCodeFromFileScanner` — the camera path needs none of this,
 * `zxing-android-embedded` brings its own activity for that. Writing has no counterpart there;
 * the official app can only consume QR codes, not produce them.
 */
object QrCode {

    /**
     * Whether [uri] is an image, and so should be scanned rather than parsed as a config.
     *
     * File pickers hand back both from the same dialog, and a JPEG fed to [ConfigImporter] fails
     * with a parse error that tells the user nothing about what actually went wrong.
     */
    fun isImage(resolver: ContentResolver, uri: Uri): Boolean =
        resolver.getType(uri)?.startsWith("image/") == true

    /** The text encoded in [uri], or null if the image holds no readable code. */
    fun decode(resolver: ContentResolver, uri: Uri): String? {
        // The size first: a photograph at full resolution takes some 200 MB decoded, which is
        // more than many devices allow an app, and far more than finding a code in it needs.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val bitmap = resolver.openInputStream(uri)
            ?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        return try {
            decode(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /** How far to shrink an image so that its longer edge is at most twice [ENOUGH_PIXELS]. */
    internal fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= ENOUGH_PIXELS) sample *= 2
        return sample
    }

    private fun decode(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width == 0 || height == 0) return null

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)

        // TRY_HARDER matters here in a way it does not for a live camera feed: there is one shot
        // at a photo somebody already took, possibly skewed or badly lit, and no next frame.
        val hints = mapOf(DecodeHintType.TRY_HARDER to true)
        return runCatching {
            MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        }.getOrNull()
    }

    /**
     * The module grid for [text] — `true` is a dark module.
     *
     * Returned as a grid rather than a bitmap so the caller can draw it at whatever size the
     * screen offers; scaling a small bitmap up blurs exactly the edges a camera needs sharp.
     *
     * @throws IllegalArgumentException if [text] does not fit in a QR code. A `.conf` plus a
     *         wstunnel block is around 600 bytes against a limit of 2953, but a config with a long
     *         list of `AllowedIPs` can reach it.
     */
    fun encode(text: String): Grid {
        require(text.isNotEmpty()) { "Nothing to encode." }

        // Low correction on purpose: this is read off a screen held next to a camera, not off a
        // sticker on a dusty machine. The redundancy would only cost payload room.
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to QUIET_ZONE,
        )

        val matrix = try {
            // Zero means "as small as the payload allows"; zxing picks the version itself.
            QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "This profile is too large for a QR code (${text.toByteArray().size} bytes). " +
                    "Export it as a file instead.",
                e,
            )
        }

        val modules = BooleanArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                modules[y * matrix.width + x] = matrix.get(x, y)
            }
        }
        return Grid(matrix.width, matrix.height, modules)
    }

    /** A square of QR modules, addressed by column and row. */
    data class Grid(val width: Int, val height: Int, private val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * width + x]

        // Generated equals/hashCode compare the array by identity, which makes two identical
        // grids unequal and quietly breaks any test that compares them.
        override fun equals(other: Any?): Boolean = this === other ||
            (other is Grid && width == other.width && height == other.height &&
                modules.contentEquals(other.modules))

        override fun hashCode(): Int =
            (width * 31 + height) * 31 + modules.contentHashCode()
    }

    /** The largest code is 185 modules wide, so this is plenty even if it fills half the photo. */
    private const val ENOUGH_PIXELS = 1600

    /** Four modules of white border, as the QR specification requires for reliable scanning. */
    private const val QUIET_ZONE = 4
}
