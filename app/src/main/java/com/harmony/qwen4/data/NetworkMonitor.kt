// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

enum class NetworkStatus {
    WIFI_UNMETERED,
    CELLULAR_OR_METERED,
    OFFLINE,
}

/**
 * Live Wi-Fi awareness & mobile-data download guard backed by `ConnectivityManager`
 * (uses normal Play-safe `ACCESS_NETWORK_STATE` permission — zero dangerous permissions).
 */
object NetworkMonitor {

    const val LARGE_DOWNLOAD_WARN_BYTES: Long = 500L * 1024L * 1024L // 500 MiB threshold

    /**
     * Pure JVM-testable network capability classifier:
     * - `OFFLINE` when `!hasInternet || !isValidated` (blocks captive portals / dead routers)
     * - `WIFI_UNMETERED` strictly when `isNotMetered` (metered Wi-Fi hotspots NEVER bypass mobile-data warnings!)
     * - `CELLULAR_OR_METERED` otherwise
     */
    fun classifyNetworkCapabilities(
        hasInternet: Boolean,
        @Suppress("UNUSED_PARAMETER") hasWifi: Boolean,
        isNotMetered: Boolean,
        isValidated: Boolean = true,
    ): NetworkStatus = when {
        !hasInternet || !isValidated -> NetworkStatus.OFFLINE
        isNotMetered -> NetworkStatus.WIFI_UNMETERED
        else -> NetworkStatus.CELLULAR_OR_METERED
    }

    fun shouldConfirmMobileDataDownload(
        status: NetworkStatus,
        bytesToDownload: Long,
    ): Boolean = status == NetworkStatus.CELLULAR_OR_METERED && bytesToDownload >= LARGE_DOWNLOAD_WARN_BYTES

    fun formatApproximateDownloadSize(bytes: Long): String {
        val gib = bytes / (1024.0 * 1024.0 * 1024.0)
        return when {
            gib >= 1.0 -> String.format("~%.0f GB", gib)
            bytes >= 1024L * 1024L -> String.format("~%.0f MB", bytes / (1024.0 * 1024.0))
            else -> "~1 MB"
        }
    }

    fun currentNetworkStatus(context: Context): NetworkStatus = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching NetworkStatus.CELLULAR_OR_METERED
        val network = cm.activeNetwork ?: return@runCatching NetworkStatus.OFFLINE
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching NetworkStatus.OFFLINE
        classifyCapabilities(caps)
    }.getOrDefault(NetworkStatus.CELLULAR_OR_METERED)

    fun observeNetworkStatus(context: Context): Flow<NetworkStatus> = callbackFlow {
        val appCtx = context.applicationContext
        trySend(currentNetworkStatus(appCtx))
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(currentNetworkStatus(appCtx))
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(classifyCapabilities(networkCapabilities))
            }

            override fun onLost(network: Network) {
                trySend(currentNetworkStatus(appCtx))
            }

            override fun onUnavailable() {
                trySend(NetworkStatus.OFFLINE)
            }
        }
        val registered = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.getOrDefault(false)
        awaitClose {
            if (registered) {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        }
    }.distinctUntilChanged()

    private fun classifyCapabilities(caps: NetworkCapabilities): NetworkStatus {
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isNotMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return classifyNetworkCapabilities(
            hasInternet = hasInternet,
            hasWifi = hasWifi,
            isNotMetered = isNotMetered,
            isValidated = isValidated,
        )
    }
}

@Composable
fun rememberLiveNetworkStatus(): NetworkStatus {
    val context = LocalContext.current
    val initial = remember(context) { NetworkMonitor.currentNetworkStatus(context) }
    val flow = remember(context) { NetworkMonitor.observeNetworkStatus(context) }
    val status by flow.collectAsStateWithLifecycle(initialValue = initial)
    return status
}
