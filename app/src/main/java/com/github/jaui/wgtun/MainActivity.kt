package com.github.jaui.wgtun

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.github.jaui.wgtun.tunnel.LogBuffer
import com.github.jaui.wgtun.ui.WgTunApp
import com.github.jaui.wgtun.ui.WgTunTheme

/**
 * A [FragmentActivity] rather than a bare `ComponentActivity`, which is the only reason
 * `androidx.fragment` is a dependency: `BiometricPrompt` attaches to a fragment manager so it can
 * survive the configuration change that unlocking the device can cause. Nothing else here uses
 * fragments, and the app has no layout XML.
 */
class MainActivity : FragmentActivity() {

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* advisory only */ }

    /**
     * The VPN consent dialog can only be raised from an Activity, never from the service, so
     * the answer is carried back here and the caller resumed.
     */
    private var onVpnConsent: ((Boolean) -> Unit)? = null

    private val requestVpnConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val granted = result.resultCode == RESULT_OK
            if (!granted) LogBuffer.appendInternal("VPN permission was declined")
            onVpnConsent?.invoke(granted)
            onVpnConsent = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Without this the foreground-service notification is silently suppressed on Android 13+,
        // which makes a running tunnel invisible.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            WgTunTheme {
                WgTunApp(ensureVpnPermission = ::ensureVpnPermission)
            }
        }
    }

    /**
     * Runs [onResult] with whether this app may open a VPN interface, asking the user if the
     * consent has not been given yet.
     *
     * `VpnService.prepare` returns null when permission already exists, otherwise an Intent that
     * has to be launched for a result. GoBackend does the same check internally and fails with
     * `VPN_NOT_AUTHORIZED`, so the consent has to be settled before the service is started.
     */
    private fun ensureVpnPermission(onResult: (Boolean) -> Unit) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            onResult(true)
            return
        }
        onVpnConsent = onResult
        requestVpnConsent.launch(intent)
    }
}
