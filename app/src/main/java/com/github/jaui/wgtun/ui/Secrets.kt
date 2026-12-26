package com.github.jaui.wgtun.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.WeakHashMap

/**
 * Blocks screenshots, screen recording and the recents thumbnail while this is in the tree.
 *
 * Counted per window, because two things can want it at once and the first to go away must not
 * uncover the other.
 */
@Composable
internal fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return

    DisposableEffect(window) {
        val users = secureWindowUsers.getOrDefault(window, 0)
        secureWindowUsers[window] = users + 1
        if (users == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            val left = secureWindowUsers.getOrDefault(window, 1) - 1
            if (left > 0) {
                secureWindowUsers[window] = left
            } else {
                secureWindowUsers.remove(window)
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

/** Only touched from effects, which all run on the main thread. */
private val secureWindowUsers = WeakHashMap<Window, Int>()

/**
 * Copies something that must not show up in the clipboard preview or a keyboard's history.
 *
 * The constant is spelled out because `ClipDescription.EXTRA_IS_SENSITIVE` needs API 33, while
 * the documentation asks for the same extra to be set on older versions too.
 */
internal fun Context.copySecret(label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}
