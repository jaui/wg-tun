package com.github.jaui.wgtun.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.github.jaui.wgtun.data.QrCode

/**
 * Shows a profile as a QR code for another device to scan.
 *
 * The official app cannot do this — it only reads codes — but a transfer that needs no file
 * manager, no cable and no cloud is exactly what a second phone wants.
 *
 * Two things here are not decoration. The window is marked `FLAG_SECURE` while the dialog is up,
 * because what is on screen is a private key and a screenshot of it would sit in the gallery
 * indefinitely. And the brightness is forced to maximum, because a dim OLED panel is the usual
 * reason the other device's camera cannot lock on.
 */
@Composable
internal fun QrCodeDialog(title: String, payload: String, onDismiss: () -> Unit) {
    val encoded = remember(payload) { runCatching { QrCode.encode(payload) } }

    SecureAndBrightWindow()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                encoded.fold(
                    onSuccess = { grid ->
                        QrCodeImage(
                            grid = grid,
                            modifier = Modifier.fillMaxWidth().aspectRatio(1f).testTag(TAG_QR_IMAGE),
                        )
                        Text(
                            "Scan this from the other device's \"Add tunnel\" screen. It carries " +
                                "the private key — do not photograph it for later.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    },
                    onFailure = {
                        Text(
                            it.message ?: "This profile cannot be encoded as a QR code.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

/** Draws the module grid crisply at whatever size it is given. */
@Composable
private fun QrCodeImage(grid: QrCode.Grid, modifier: Modifier = Modifier) {
    val dark = Color.Black
    val light = Color.White

    Canvas(modifier) {
        drawRect(light)
        // Rounded up so neighbouring modules overlap by a fraction of a pixel rather than leaving
        // hairline gaps, which is what makes a scaled-up code hard to read.
        val cell = size.minDimension / grid.width
        val cellSize = Size(cell + 0.5f, cell + 0.5f)
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                if (!grid[x, y]) continue
                drawRect(dark, topLeft = Offset(x * cell, y * cell), size = cellSize)
            }
        }
    }
}

/** Blocks screenshots and turns the panel up, for as long as this composable is in the tree. */
@Composable
private fun SecureAndBrightWindow() {
    val activity = LocalActivity.current ?: return

    DisposableEffect(Unit) {
        val window = activity.window
        val previousBrightness = window.attributes.screenBrightness
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
        }
        onDispose {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window.attributes = window.attributes.apply {
                screenBrightness = previousBrightness
            }
        }
    }
}
