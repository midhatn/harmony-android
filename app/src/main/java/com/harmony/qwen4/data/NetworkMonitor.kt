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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

enum class NetworkStatus {
    WIFI_UNMETERED,
    WIFI_METERED,
    CELLULAR_OR_METERED,
    OFFLINE,
}

enum class EffectiveNetworkAccess {
    AVAILABLE_UNMETERED,
    AVAILABLE_METERED,
    BLOCKED_BY_OS_POLICY,
    OFFLINE,
}

/**
 * Snapshot of OS/OEM background network firewall, Data Saver, or Doze blocking reported by
 * `ConnectivityManager.NetworkCallback.onBlockedStatusChanged`.
 */
data class NetworkBlockState(
    val blocked: Boolean = false,
    val lastChangedAtMs: Long = 0L,
    val blockTransitionCount: Int = 0,
)

/**
 * Live Wi-Fi awareness, OEM/Doze/Data-Saver blocked-UID detection, & mobile-data download guard
 * backed by `ConnectivityManager` (uses normal Play-safe `ACCESS_NETWORK_STATE` permission —
 * zero dangerous permissions).
 */
object NetworkMonitor {

    const val LARGE_DOWNLOAD_WARN_BYTES: Long = 500L * 1024L * 1024L // 500 MiB threshold

    private val blockStateLock = Any()
    private val _blockState = MutableStateFlow(NetworkBlockState())
    private val _uidNetworkBlocked = MutableStateFlow(false)

    /** Live stream of whether Android Doze / Data Saver / OEM firewall is blocking this UID's active network. */
    val isUidNetworkBlocked: StateFlow<Boolean> = _uidNetworkBlocked.asStateFlow()

    /** Full transition-counted state of `onBlockedStatusChanged` events for diagnostics (0 PII). */
    val blockState: StateFlow<NetworkBlockState> = _blockState.asStateFlow()

    fun isCurrentUidNetworkBlocked(): Boolean = _uidNetworkBlocked.value

    fun currentBlockState(): NetworkBlockState = _blockState.value

    /**
     * Thread-safe, pure JVM-testable recorder for `NetworkCallback.onBlockedStatusChanged`.
     * Increments [NetworkBlockState.blockTransitionCount] strictly on `false -> true` transitions.
     */
    fun recordBlockedStatusChange(
        blocked: Boolean,
        timestampMs: Long = System.currentTimeMillis(),
    ): NetworkBlockState = synchronized(blockStateLock) {
        val prev = _blockState.value
        val nextCount = if (blocked && !prev.blocked) {
            prev.blockTransitionCount + 1
        } else {
            prev.blockTransitionCount
        }
        val changed = prev.blocked != blocked
        val next = prev.copy(
            blocked = blocked,
            lastChangedAtMs = if (changed) timestampMs.coerceAtLeast(0L) else prev.lastChangedAtMs,
            blockTransitionCount = nextCount,
        )
        _blockState.value = next
        _uidNetworkBlocked.value = blocked
        next
    }

    fun resetBlockedStateForTest() = synchronized(blockStateLock) {
        _blockState.value = NetworkBlockState()
        _uidNetworkBlocked.value = false
    }

    /**
     * Combines transport-level [NetworkStatus] with UID-level [uidNetworkBlocked] from
     * `onBlockedStatusChanged` so callers can distinguish OEM firewall / Data Saver / Doze blocks
     * from genuine lack of connectivity.
     */
    fun classifyEffectiveNetworkAccess(
        status: NetworkStatus,
        uidNetworkBlocked: Boolean,
    ): EffectiveNetworkAccess = when {
        uidNetworkBlocked -> EffectiveNetworkAccess.BLOCKED_BY_OS_POLICY
        status == NetworkStatus.OFFLINE -> EffectiveNetworkAccess.OFFLINE
        status == NetworkStatus.WIFI_UNMETERED -> EffectiveNetworkAccess.AVAILABLE_UNMETERED
        else -> EffectiveNetworkAccess.AVAILABLE_METERED
    }

    fun isDataSaverRestrictingBackground(restrictBackgroundStatus: Int): Boolean =
        restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED

    fun formatRestrictBackgroundStatus(restrictBackgroundStatus: Int): String = when (restrictBackgroundStatus) {
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> "DISABLED"
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "WHITELISTED"
        ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "ENABLED"
        else -> "UNKNOWN"
    }

    fun readRestrictBackgroundStatus(context: Context): Int = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching -1
        cm.restrictBackgroundStatus
    }.getOrDefault(-1)

    /**
     * Pure JVM-testable network capability classifier:
     * - `OFFLINE` when `!hasInternet || !isValidated` (blocks captive portals / dead routers)
     * - `WIFI_UNMETERED` when `isNotMetered` (unmetered Wi-Fi / Ethernet)
     * - `WIFI_METERED` when `hasWifi && !isNotMetered` (Wi-Fi carrying Android's metered hint,
     *   e.g. hotspot, 5G CPE router, enterprise Wi-Fi, or user-marked metered Wi-Fi)
     * - `CELLULAR_OR_METERED` otherwise (mobile data / cellular)
     */
    fun classifyNetworkCapabilities(
        hasInternet: Boolean,
        hasWifi: Boolean,
        isNotMetered: Boolean,
        isValidated: Boolean = true,
    ): NetworkStatus = when {
        !hasInternet || !isValidated -> NetworkStatus.OFFLINE
        isNotMetered -> NetworkStatus.WIFI_UNMETERED
        hasWifi -> NetworkStatus.WIFI_METERED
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
                trySend(
                    if (_uidNetworkBlocked.value) NetworkStatus.OFFLINE else currentNetworkStatus(appCtx),
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(
                    if (_uidNetworkBlocked.value) NetworkStatus.OFFLINE else classifyCapabilities(networkCapabilities),
                )
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                recordBlockedStatusChange(blocked)
                trySend(
                    if (blocked) NetworkStatus.OFFLINE else currentNetworkStatus(appCtx),
                )
            }

            override fun onLost(network: Network) {
                if (runCatching { cm.activeNetwork }.getOrNull() == null) {
                    recordBlockedStatusChange(false)
                }
                trySend(currentNetworkStatus(appCtx))
            }

            override fun onUnavailable() {
                recordBlockedStatusChange(false)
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
