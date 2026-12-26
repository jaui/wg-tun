package com.github.jaui.wgtun.ui.screen

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.github.jaui.wgtun.BuildConfig
import com.github.jaui.wgtun.ui.SwitchRow
import com.github.jaui.wgtun.ui.TAG_BLOCK_ON_FAILURE
import com.github.jaui.wgtun.ui.TAG_EXPORT_ALL

/**
 * The handful of things that are neither a tunnel nor a log.
 *
 * A plain Compose list rather than a `PreferenceFragment` like the official app's: three entries
 * and a version string do not need a preference framework, and pulling one in would mean the app's
 * only fragment.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    profileCount: Int,
    onBack: () -> Unit,
    onExportAll: () -> Unit,
    onOpenLog: () -> Unit,
    blockOnFailure: Boolean,
    onBlockOnFailureChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SettingsItem(
                title = "Export all tunnels as ZIP",
                subtitle = if (profileCount == 0) {
                    "Nothing to export yet"
                } else {
                    "$profileCount profile(s), including their wstunnel settings"
                },
                enabled = profileCount > 0,
                onClick = onExportAll,
                tag = TAG_EXPORT_ALL,
            )
            HorizontalDivider()
            SettingsItem(
                title = "Log",
                subtitle = "wstunnel's output and the app's own notes",
                onClick = onOpenLog,
            )
            HorizontalDivider()
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                SwitchRow(
                    title = "Block traffic if the tunnel fails",
                    subtitle = "If a tunnel fails for good, everything it would have carried is " +
                        "held back instead of going out unprotected. With a tunnel for all " +
                        "traffic, the device is offline until you switch the tunnel off. Applies " +
                        "from the next start. Cannot help if another VPN app takes over or " +
                        "Android closes this app.",
                    checked = blockOnFailure,
                    enabled = true,
                    onCheckedChange = onBlockOnFailureChange,
                    tag = TAG_BLOCK_ON_FAILURE,
                )
            }
            HorizontalDivider()
            BatteryOptimisationItem(context)
            HorizontalDivider()
            SettingsItem(
                title = "Version",
                subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                enabled = false,
                onClick = {},
            )
        }
    }
}

@Composable
private fun SettingsItem(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tag: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .let { if (tag != null) it.testTag(tag) else it }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.outline,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

/**
 * Offers the battery-optimisation exemption, and reports when it is already granted.
 *
 * Not cosmetic: without the exemption Android will eventually kill the foreground service, and the
 * tunnel dies with no obvious cause from the user's side.
 */
@Composable
private fun BatteryOptimisationItem(context: Context) {
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var exempt by remember {
        mutableStateOf(powerManager.isIgnoringBatteryOptimizations(context.packageName))
    }

    // Re-check on return from system settings, otherwise the entry lingers on the old answer
    // until some unrelated recomposition happens to refresh it.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        exempt = powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    SettingsItem(
        title = "Battery optimisation",
        subtitle = if (exempt) {
            "Exempt — the tunnel is allowed to stay up in the background"
        } else {
            "Active — Android may kill the tunnel in the background. Tap to exempt the app."
        },
        enabled = !exempt,
        onClick = {
            @Suppress("BatteryLife")
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                "package:${context.packageName}".toUri(),
            )
            runCatching { context.startActivity(intent) }
        },
    )
}
