// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context

/**
 * Sideload flavor implementation: strictly omits Google Play Services / ML Kit / DataTransport
 * (`0` GMS / Firebase / DataTransport modules in `app-sideload-*.apk`) and falls back cleanly
 * to manual `harmony-mcp://pair` URI paste or local LAN mDNS pairing.
 */
internal object McpQrScannerPlatform {
    fun scanPairingQrZeroCamera(
        @Suppress("UNUSED_PARAMETER") context: Context,
        @Suppress("UNUSED_PARAMETER") onScanned: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") onCancelled: () -> Unit = {},
        onFallbackRequired: (String) -> Unit,
    ) {
        onFallbackRequired("Google Play code scanner is omitted from the zero-GMS sideload build; paste the harmony-mcp://pair URI or use LAN discovery.")
    }
}
