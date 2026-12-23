// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unified in-process download progress state shared across BOTH Android 14–16
 * `ModelTransferJobService` (UIDT `JobScheduler` primary) AND API 31–33
 * `ModelDownloadWorker` (`WorkManager`), ensuring live `% / MB/s / streams / ETA`
 * updates and clean cancellation in the UI regardless of backend.
 */
data class DownloadTransferStatus(
    val filename: String,
    val state: String, // "ENQUEUED", "RUNNING", "SUCCEEDED", "FAILED", "CANCELLED"
    val percent: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedBps: Long = 0L,
    val activeStreams: Int = 1,
    val maxStreams: Int = 1,
    val etaSeconds: Long = -1L,
    val error: String = "",
    val backend: String = "uidt",
    val profileId: String = "",
)

object DownloadProgressBus {
    private val _transfers = MutableStateFlow<Map<String, DownloadTransferStatus>>(emptyMap())
    val transfers: StateFlow<Map<String, DownloadTransferStatus>> = _transfers.asStateFlow()

    private val _completedCount = MutableStateFlow(0L)
    val completedCount: StateFlow<Long> = _completedCount.asStateFlow()

    fun update(status: DownloadTransferStatus) {
        _transfers.update { cur ->
            if (status.state == "SUCCEEDED" || status.state == "CANCELLED") {
                cur - status.filename
            } else {
                cur + (status.filename to status)
            }
        }
        if (status.state == "SUCCEEDED") {
            _completedCount.update { it + 1L }
        }
    }

    fun remove(filename: String) {
        _transfers.update { it - filename }
    }

    fun clearAll() {
        _transfers.value = emptyMap()
    }
}
