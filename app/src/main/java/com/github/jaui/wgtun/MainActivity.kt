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
import androidx.lifecycle.ViewModelProvider
import com.github.jaui.wgtun.ui.BiometricGate
import com.github.jaui.wgtun.ui.MainViewModel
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

    /** The one the composition uses as well. Kept across the activity being recreated. */
    private lateinit var viewModel: MainViewModel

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

        viewModel = ViewModelProvider(this, MainViewModel.factory(this))[
            MainViewModel.KEY, MainViewModel::class.java,
        ]
        // On every onCreate, so that a prompt that is already open reports to this activity.
        val gate = BiometricGate(this, viewModel::onConfirmed, viewModel::onConfirmationFailed)

        setContent {
            WgTunTheme {
                WgTunApp(
                    viewModel = viewModel,
                    prepareVpn = { VpnService.prepare(this) },
                    confirmOwner = gate::confirm,
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Whoever opens the app next has to show again that it is theirs. A rotation is not that.
        if (!isChangingConfigurations) viewModel.lockSecrets()
    }
}
