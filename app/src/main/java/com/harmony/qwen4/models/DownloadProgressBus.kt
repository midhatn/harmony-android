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

    /**
     * Profile-scoped removal (#223 item 7): when [profileId] is non-blank, removes [filename]
     * ONLY if the tracked entry belongs to that exact BYOM [profileId], preserving any official
     * catalog (`profileId == ""`) or sibling BYOM profile transfer sharing the same filename.
     * When [exactMatchWhenBlank] is true and [profileId] is blank, only removes official
     * (`profileId == ""`) entries so stopping an official job cannot clear a BYOM entry.
     */
    fun removeForProfile(
        filename: String,
        profileId: String,
        exactMatchWhenBlank: Boolean = false,
    ) {
        val cleanProfile = profileId.trim()
        if (cleanProfile.isEmpty() && !exactMatchWhenBlank) {
            remove(filename)
            return
        }
        _transfers.update { cur ->
            val existing = cur[filename]
            if (existing != null && existing.profileId == cleanProfile) {
                cur - filename
            } else {
                cur
            }
        }
    }

    fun clearAll() {
        _transfers.value = emptyMap()
    }
}
