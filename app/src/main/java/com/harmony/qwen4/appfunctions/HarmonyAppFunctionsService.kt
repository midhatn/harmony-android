// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.appfunctions

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Play-safe Android 16/17 (`API 36+`) `AppFunctionService` bridge (`AND-05`, ZERO extra
 * `<uses-permission>` entries).
 *
 * Protected in `AndroidManifest.xml` by `android:permission="android.permission.BIND_APP_FUNCTION_SERVICE"`
 * and compatible cleanly across `minSdk = 31`..`targetSdk = 36` without `VerifyError` on Android 12–15.
 * Delegates every call through [HarmonyAppFunctionsRegistry.dispatchValidated] so schema validation,
 * Unicode sanitization, secret redaction, and explicit user-consent gating are always enforced.
 */
class HarmonyAppFunctionsService : Service() {

    inner class LocalAppFunctionsBinder : Binder() {
        fun getService(): HarmonyAppFunctionsService = this@HarmonyAppFunctionsService
    }

    private val binder = LocalAppFunctionsBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * Executes a validated AppFunction request synchronously or from an Android 16+ system bridge.
     */
    fun executeFunctionBlocking(
        functionId: String,
        argumentsJson: String,
        callerPackage: String = "",
        explicitUserConsentGranted: Boolean = false,
    ): HarmonyAppFunctionResult = runBlocking {
        executeFunction(
            HarmonyAppFunctionRequest(
                functionId = functionId,
                argumentsJson = argumentsJson,
                callerPackage = callerPackage,
                explicitUserConsentGranted = explicitUserConsentGranted,
            ),
        )
    }

    suspend fun executeFunction(request: HarmonyAppFunctionRequest): HarmonyAppFunctionResult =
        Companion.execute(request)

    companion object {
        const val ACTION_APP_FUNCTION_SERVICE: String = "android.app.appfunctions.AppFunctionService"
        const val MIN_PLATFORM_APPFUNCTIONS_SDK: Int = 36

        @Volatile
        private var enabledProvider: () -> Boolean = { true }

        @Volatile
        private var activeExecutor: (suspend (HarmonyAppFunctionId, JSONObject, String) -> HarmonyAppFunctionResult)? = null

        fun isPlatformAppFunctionsAvailable(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            sdkInt >= MIN_PLATFORM_APPFUNCTIONS_SDK

        fun registerRuntimeHost(
            enabledCheck: () -> Boolean = { true },
            executor: suspend (HarmonyAppFunctionId, JSONObject, String) -> HarmonyAppFunctionResult,
        ) {
            enabledProvider = enabledCheck
            activeExecutor = executor
        }

        fun unregisterRuntimeHost() {
            activeExecutor = null
            enabledProvider = { true }
        }

        suspend fun execute(request: HarmonyAppFunctionRequest): HarmonyAppFunctionResult {
            val hostExec = activeExecutor
            return HarmonyAppFunctionsRegistry.dispatchValidated(
                request = request,
                appFunctionsEnabled = runCatching { enabledProvider() }.getOrDefault(false),
            ) { fnId, args, caller ->
                if (hostExec != null) {
                    hostExec(fnId, args, caller)
                } else {
                    HarmonyAppFunctionResult(
                        ok = false,
                        functionId = fnId.wireId,
                        errorCode = "host_not_bound",
                        errorMessage = "Open Harmony to initialize the on-device AI engine before invoking '${fnId.wireId}'.",
                    )
                }
            }
        }
    }
}
