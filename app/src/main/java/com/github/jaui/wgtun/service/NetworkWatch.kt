package com.github.jaui.wgtun.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log

/**
 * Reports when the device gets or loses a network other than a VPN.
 *
 * Every such network and not just the one in use: only Android 12 can tell which one that is when
 * a VPN lies on top. Whoever listens has to cope with a report that turns out to mean nothing.
 *
 * @param onChanged called with whether there still is a network, from a thread of Android's
 */
internal class NetworkWatch(
    context: Context,
    private val onChanged: (available: Boolean) -> Unit,
) : ConnectivityManager.NetworkCallback() {

    private val manager = context.getSystemService(ConnectivityManager::class.java)

    /** Only touched from the callbacks, which arrive one after the other. */
    private val networks = mutableSetOf<Network>()

    fun start() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // Android refuses if an app has asked too often. No reason to go without a tunnel.
        runCatching { manager.registerNetworkCallback(request, this) }
            .onFailure { Log.w("NetworkWatch", "network changes will go unnoticed", it) }
    }

    /** Harmless if [start] did not work. */
    fun stop() {
        runCatching { manager.unregisterNetworkCallback(this) }
    }

    override fun onAvailable(network: Network) {
        if (networks.add(network)) onChanged(true)
    }

    override fun onLost(network: Network) {
        if (networks.remove(network)) onChanged(networks.isNotEmpty())
    }
}
