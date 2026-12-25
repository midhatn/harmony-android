// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.appfunctions

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.harmony.qwen4.data.HarmonyPreferences
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
                val functionId = data.readString().orEmpty().trim()
                val argsJson = data.readString().orEmpty()
                val claimedCallerPkg = data.readString().orEmpty().trim()
                val claimedConsentGranted = data.readInt() != 0

                val callingUid = Binder.getCallingUid()
                val myUid = Process.myUid()
                val hasBindPerm = runCatching {
                    checkCallingPermission(PERM_BIND_APP_FUNCTION_SERVICE) == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                val uidPackages = if (callingUid != myUid) {
                    runCatching { packageManager.getPackagesForUid(callingUid)?.toList().orEmpty() }
                        .getOrDefault(emptyList())
                } else {
                    emptyList()
                }

                val authDecision = validateCrossProcessIpcRequest(
                    callingUid = callingUid,
                    myUid = myUid,
                    sdkInt = Build.VERSION.SDK_INT,
                    hasBindAppFunctionPermission = hasBindPerm,
                    functionId = functionId,
                    argsJson = argsJson,
                    claimedCallerPackage = claimedCallerPkg,
                    claimedConsentGranted = claimedConsentGranted,
                    verifiedUidPackages = uidPackages,
                )

                val res = if (!authDecision.allowed) {
                    HarmonyAppFunctionResult(
                        ok = false,
                        functionId = functionId,
                        errorCode = authDecision.errorCode,
                        errorMessage = authDecision.errorMessage,
                    )
                } else {
                    executeFunctionBlocking(
                        functionId = functionId,
                        argumentsJson = argsJson,
                        callerPackage = authDecision.effectiveCallerPackage,
                        explicitUserConsentGranted = authDecision.effectiveConsentGranted,
                    )
                }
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
        try {
            withTimeout(IPC_EXECUTION_TIMEOUT_MS) {
                executeFunction(
                    HarmonyAppFunctionRequest(
                        functionId = functionId,
                        argumentsJson = argumentsJson,
                        callerPackage = callerPackage,
                        explicitUserConsentGranted = explicitUserConsentGranted,
                    ),
                )
            }
        } catch (_: TimeoutCancellationException) {
            HarmonyAppFunctionResult(
                ok = false,
                functionId = functionId,
                errorCode = "ipc_timeout",
                errorMessage = "AppFunction execution timed out after ${IPC_EXECUTION_TIMEOUT_MS / 1000L}s.",
            )
        }
    }

    suspend fun executeFunction(request: HarmonyAppFunctionRequest): HarmonyAppFunctionResult =
        Companion.execute(request)

    companion object {
        const val ACTION_APP_FUNCTION_SERVICE: String = "android.app.appfunctions.AppFunctionService"
        const val PERM_BIND_APP_FUNCTION_SERVICE: String = "android.permission.BIND_APP_FUNCTION_SERVICE"
        const val MIN_PLATFORM_APPFUNCTIONS_SDK: Int = 36
        const val IPC_DESCRIPTOR: String = "com.harmony.qwen4.appfunctions.IHarmonyAppFunctions"
        const val TRANSACTION_EXECUTE_JSON: Int = IBinder.FIRST_CALL_TRANSACTION + 1
        const val MAX_IPC_ARGS_BYTES: Int = 256 * 1024
        const val MAX_OCR_IPC_ARGS_BYTES: Int = 12 * 1024 * 1024
        const val IPC_EXECUTION_TIMEOUT_MS: Long = 30_000L

        data class IpcCallerValidationResult(
            val allowed: Boolean,
            val effectiveCallerPackage: String = "",
            val effectiveConsentGranted: Boolean = false,
            val errorCode: String = "",
            val errorMessage: String = "",
        )

        /**
         * Pure JVM-testable fail-closed IPC caller, consent, and payload-size gate:
         * - Same-UID callers retain in-process parameters.
         * - Cross-UID callers require API 36+ (`BIND_APP_FUNCTION_SERVICE` is not a system permission
         *   on API 31–35, preventing permission squatting!) and either `SYSTEM_UID` or granted
         *   `BIND_APP_FUNCTION_SERVICE`.
         * - Cross-UID callers can NEVER self-assert `explicitUserConsentGranted = true` or spoof
         *   `callerPackage` outside `PackageManager.getPackagesForUid(callingUid)`.
         * - Caps incoming JSON payload size (`256 KB` default, `12 MB` for OCR) before JSON parsing.
         */
        fun validateCrossProcessIpcRequest(
            callingUid: Int,
            myUid: Int,
            sdkInt: Int,
            hasBindAppFunctionPermission: Boolean,
            functionId: String,
            argsJson: String,
            claimedCallerPackage: String,
            claimedConsentGranted: Boolean,
            verifiedUidPackages: List<String>,
        ): IpcCallerValidationResult {
            val isOcrFn = functionId.contains("ocr", ignoreCase = true)
            val maxBytes = if (isOcrFn) MAX_OCR_IPC_ARGS_BYTES else MAX_IPC_ARGS_BYTES
            if (argsJson.toByteArray(Charsets.UTF_8).size > maxBytes) {
                return IpcCallerValidationResult(
                    allowed = false,
                    errorCode = "payload_too_large",
                    errorMessage = "AppFunction payload exceeds $maxBytes byte limit.",
                )
            }
            if (callingUid == myUid) {
                return IpcCallerValidationResult(
                    allowed = true,
                    effectiveCallerPackage = claimedCallerPackage,
                    effectiveConsentGranted = claimedConsentGranted,
                )
            }
            if (sdkInt < MIN_PLATFORM_APPFUNCTIONS_SDK) {
                return IpcCallerValidationResult(
                    allowed = false,
                    errorCode = "unsupported_sdk_ipc",
                    errorMessage = "Cross-process AppFunctions IPC requires Android 16 (API 36) or higher.",
                )
            }
            val authorizedUid = callingUid == Process.SYSTEM_UID || hasBindAppFunctionPermission
            if (!authorizedUid) {
                return IpcCallerValidationResult(
                    allowed = false,
                    errorCode = "unauthorized_caller",
                    errorMessage = "Caller UID $callingUid lacks BIND_APP_FUNCTION_SERVICE authorization.",
                )
            }
            val cleanClaim = claimedCallerPackage.trim()
            val verifiedPkg = when {
                callingUid == Process.SYSTEM_UID -> cleanClaim.ifBlank { "android" }
                cleanClaim.isNotEmpty() && cleanClaim in verifiedUidPackages -> cleanClaim
                verifiedUidPackages.isNotEmpty() -> verifiedUidPackages.first()
                else -> "uid:$callingUid"
            }
            return IpcCallerValidationResult(
                allowed = true,
                effectiveCallerPackage = verifiedPkg,
                // Never trust caller-supplied consent over cross-process Binder IPC!
                effectiveConsentGranted = false,
            )
        }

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
