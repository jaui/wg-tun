package com.github.jaui.wgtun.ui.screen

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.ui.TAG_LOG_LINES
import com.github.jaui.wgtun.ui.ansiAnnotated

/**
 * wstunnel's output, plus the app's own notes about what it is doing, on a screen of its own —
 * as the official app does with its `log_viewer_activity`.
 *
 * Lines the app wrote itself are marked and tinted, so "the transport reported its listener" is
 * distinguishable from wstunnel saying so. The copy button exists because this is what gets pasted
 * into a bug report — and why the path prefix is redacted before it ever lands here.
 *
 * @param firstNumber the running number of the first line. The buffer drops old lines, so their
 *        count alone does not say whether there are new ones.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogScreen(
    lines: List<String>,
    onBack: () -> Unit,
    onShare: (String) -> Unit,
    firstNumber: Long = 0,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()

    // Until the user scrolls back to read something, and again once they return to the end.
    var isFollowing by rememberSaveable { mutableStateOf(true) }
    val userScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (consumed.y != 0f) isFollowing = !listState.canScrollForward
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(firstNumber + lines.size) {
        if (lines.isEmpty()) isFollowing = true
        else if (isFollowing) listState.scrollToItem(lines.lastIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Log") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("wg-tun log", LogBuffer.asText()))
                    }) { Icon(Icons.Default.ContentCopy, contentDescription = "Copy log") }
                    IconButton(onClick = { onShare(LogBuffer.asText()) }) {
                        Icon(Icons.Default.Share, contentDescription = "Save log")
                    }
                    IconButton(onClick = { LogBuffer.clear() }) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Clear log")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag(TAG_LOG_LINES)
                .nestedScroll(userScroll)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                .padding(8.dp),
        ) {
            if (lines.isEmpty()) {
                item {
                    Text(
                        "No output yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            // By number, so that what is being read stays in place while old lines are dropped.
            itemsIndexed(lines, key = { index, _ -> firstNumber + index }) { _, line ->
                // The marker sits at a fixed column because LogBuffer writes the "HH:mm:ss "
                // prefix itself -- unlike a search for " * ", this cannot be tripped by a
                // wstunnel line that happens to contain the same three characters.
                val internal = line.getOrNull(LogBuffer.MARKER_COLUMN) == '*'
                val base = if (internal) MaterialTheme.colorScheme.primary else LocalContentColor.current
                Text(
                    text = ansiAnnotated(line, base),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}
