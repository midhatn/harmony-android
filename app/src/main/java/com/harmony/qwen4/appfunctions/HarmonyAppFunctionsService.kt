// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.appfunctions

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import com.harmony.qwen4.data.HarmonyPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Play-safe Android 16/17 (`API 36+`) `AppFunctionService` bridge (`AND-05`, ZERO extra
 * `<uses-permission>` entries).
 *
 * Protected in `AndroidManifest.xml` by `android:permission="android.permission.BIND_APP_FUNCTION_SERVICE"`
 * and compatible cleanly across `minSdk = 31`..`targetSdk = 36` without `VerifyError` on Android 12–15.
 *
 * Supports both in-process local calls (`LocalAppFunctionsBinder`) and cross-process JSON IPC
 * transactions (`TRANSACTION_EXECUTE_JSON`) while delegating every call through
 * [HarmonyAppFunctionsRegistry.dispatchValidated] so schema validation, Unicode sanitization,
 * secret redaction, settings enablement, and explicit user-consent gating are always enforced.
 */
class HarmonyAppFunctionsService : Service() {

    inner class LocalAppFunctionsBinder : Binder() {
        fun getService(): HarmonyAppFunctionsService = this@HarmonyAppFunctionsService

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACTION_EXECUTE_JSON) {
                data.enforceInterface(IPC_DESCRIPTOR)
                val functionId = data.readString().orEmpty()
                val argsJson = data.readString().orEmpty()
                val callerPkg = data.readString().orEmpty()
                val consentGranted = data.readInt() != 0
                val res = executeFunctionBlocking(
                    functionId = functionId,
                    argumentsJson = argsJson,
                    callerPackage = callerPkg,
                    explicitUserConsentGranted = consentGranted,
                )
                reply?.writeNoException()
                reply?.writeString(res.toEnvelopeJson())
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val binder = LocalAppFunctionsBinder()

    override fun onCreate() {
        super.onCreate()
        // Wire default preferences-backed enablement even during cold OS binds before MainActivity opens
        if (enabledProvider === DEFAULT_ENABLED_PROVIDER) {
            val appCtx = applicationContext
            enabledProvider = {
                runCatching { HarmonyPreferences(appCtx).appFunctionsEnabled }.getOrDefault(true)
            }
        }
    }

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
        const val IPC_DESCRIPTOR: String = "com.harmony.qwen4.appfunctions.IHarmonyAppFunctions"
        const val TRANSACTION_EXECUTE_JSON: Int = IBinder.FIRST_CALL_TRANSACTION + 1

        private val DEFAULT_ENABLED_PROVIDER: () -> Boolean = { true }

        @Volatile
        private var enabledProvider: () -> Boolean = DEFAULT_ENABLED_PROVIDER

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
            enabledProvider = DEFAULT_ENABLED_PROVIDER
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
