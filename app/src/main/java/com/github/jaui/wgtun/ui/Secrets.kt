package com.github.jaui.wgtun.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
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
    val clip = ClipData.newPlainText(label, text).markSecret()
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

private fun ClipData.markSecret(): ClipData = apply {
    description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
}

/** What may be copied out of a text field. */
internal enum class Copying {
    /** Anything, there is no secret in it. */
    FREE,

    /** Everything that is shown, but marked the way [copySecret] does it. */
    MARKED,

    /**
     * Nothing, because the field hides a secret. Compose only knows to do that by itself if
     * everything in a field is hidden. See also [withoutCopying].
     */
    NONE,
}

/** The clipboard for the text fields in [content]. Pasting works as anywhere else. */
@Composable
internal fun GuardedClipboard(copying: Copying, content: @Composable () -> Unit) {
    val clipboard = LocalClipboard.current
    val guarded = remember(clipboard, copying) {
        object : Clipboard by clipboard {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                if (copying == Copying.NONE) return
                if (copying == Copying.MARKED) clipEntry?.clipData?.markSecret()
                clipboard.setClipEntry(clipEntry)
            }
        }
    }
    CompositionLocalProvider(LocalClipboard provides guarded, content = content)
}

/**
 * Takes away what hands out the text of a field: copying, cutting, and passing it to another app.
 *
 * On top of [Copying.NONE], because cutting would delete the text all the same.
 */
internal fun Modifier.withoutCopying(): Modifier = this
    .filterTextContextMenuComponents { it.key in HARMLESS_MENU_ITEMS }
    .onPreviewKeyEvent {
        when (it.key) {
            Key.Copy, Key.Cut -> true
            Key.C, Key.X, Key.Insert -> it.isCtrlPressed
            Key.Delete -> it.isShiftPressed
            else -> false
        }
    }

private val HARMLESS_MENU_ITEMS = setOf(
    TextContextMenuKeys.PasteKey,
    TextContextMenuKeys.SelectAllKey,
    TextContextMenuKeys.AutofillKey,
)
