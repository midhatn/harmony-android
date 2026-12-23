// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/**
 * Play flavor implementation delegating QR scanning strictly to Google Play Services Code Scanner
 * over Binder IPC (`0` `CAMERA` permission in Harmony's manifest).
 */
internal object McpQrScannerPlatform {
    fun scanPairingQrZeroCamera(
        context: Context,
        onScanned: (String) -> Unit,
        onCancelled: () -> Unit = {},
        onFallbackRequired: (String) -> Unit,
    ) {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            val scanner = GmsBarcodeScanning.getClient(context, options)
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue?.trim().orEmpty()
                    if (raw.isNotEmpty()) {
                        onScanned(raw)
                    } else {
                        onFallbackRequired("Empty QR code payload")
                    }
                }
                .addOnCanceledListener {
                    onCancelled()
                }
                .addOnFailureListener { err ->
                    onFallbackRequired(err.message ?: "Google Play code scanner unavailable on this device")
                }
        } catch (t: Throwable) {
            onFallbackRequired(t.message ?: "Google Play code scanner unavailable")
        }
    }
}
