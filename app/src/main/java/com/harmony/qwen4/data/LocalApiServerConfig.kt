// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/**
 * Encoding format for cryptographically random 256-bit Bearer tokens.
 */
enum class BearerTokenFormat {
    HEX,
    BASE64_URL,
}

/**
 * Pure JVM-testable configuration & security policy for Harmony's opt-in local OpenAI-compatible
 * API server inside Developer Options, wiring directly into the embedded `q4-npu --serve` server.
 *
 * Security defaults:
 * - [DEFAULT_ENABLED] is strictly `false` (OFF by default).
 * - [DEFAULT_LAN_ACCESS] is strictly `false` (loopback `127.0.0.1` only by default).
 * - Generates `256-bit` (`32` bytes) cryptographically random Bearer tokens via [SecureRandom].
 * - Enforces constant-time Bearer token comparison via [MessageDigest.isEqual].
 * - Never permits unauthenticated LAN (`0.0.0.0`) exposure.
 */
data class LocalApiServerConfig(
    val enabled: Boolean = DEFAULT_ENABLED,
    val lanAccessEnabled: Boolean = DEFAULT_LAN_ACCESS,
    val port: Int = DEFAULT_PORT,
    val bearerToken: String = "",
    val lanIpv4: String = "",
    val modelId: String = ApiHubConfig.DEFAULT_MODEL_ID,
) {
    val safePort: Int
        get() = port.coerceIn(MIN_PORT, MAX_PORT)

    val safeModelId: String
        get() = modelId.trim().ifEmpty { ApiHubConfig.DEFAULT_MODEL_ID }

    val isLanActive: Boolean
        get() = enabled && lanAccessEnabled

    val effectiveBindHost: String
        get() = if (isLanActive) LAN_BIND_HOST else LOOPBACK_HOST

    /**
     * Effective Bearer token passed to `:engine` / `q4-npu --serve`: enforced whenever the opt-in
     * Local OpenAI API server is enabled (both loopback and LAN), and cleared when OFF so in-app
     * loopback chat operates without exposing external API credentials.
     */
    val effectiveServiceApiKey: String
        get() = if (enabled) bearerToken.trim() else ""

    val advertiseHost: String
        get() = if (lanAccessEnabled && ApiHubConfig.isUsableLanIpv4(lanIpv4)) {
            lanIpv4.trim()
        } else {
            LOOPBACK_HOST
        }

    val baseUrl: String
        get() = "http://$advertiseHost:$safePort/v1"

    val chatCompletionsUrl: String
        get() = "$baseUrl/chat/completions"

    val requiresBearerAuth: Boolean
        get() = isLanActive || bearerToken.isNotBlank()

    val hasValidTokenForLan: Boolean
        get() = isValidBearerToken(bearerToken)

    val isLanReady: Boolean
        get() = isLanActive && ApiHubConfig.isUsableLanIpv4(lanIpv4) && hasValidTokenForLan

    val persistentNotificationWarning: String?
        get() = if (isLanActive) {
            formatLanNotificationWarning(
                bindHost = effectiveBindHost,
                lanIpv4 = lanIpv4,
                port = safePort,
            )
        } else {
            null
        }

    companion object {
        const val DEFAULT_ENABLED: Boolean = false
        const val DEFAULT_LAN_ACCESS: Boolean = false
        const val DEFAULT_PORT: Int = HarmonyPreferences.DEFAULT_PORT
        const val MIN_PORT: Int = 1024
        const val MAX_PORT: Int = 65535
        const val LOOPBACK_HOST: String = "127.0.0.1"
        const val LAN_BIND_HOST: String = "0.0.0.0"

        const val TOKEN_PREFIX: String = "hrm_"
        const val TOKEN_ENTROPY_BYTES: Int = 32 // 256 bits
        const val HEX_TOKEN_LENGTH: Int = TOKEN_PREFIX.length + TOKEN_ENTROPY_BYTES * 2 // 68 chars
        const val BASE64URL_TOKEN_LENGTH: Int = TOKEN_PREFIX.length + 43 // 47 chars (256 bits unpadded)
        const val MIN_TOKEN_LENGTH: Int = HarmonyPreferences.MIN_LAN_KEY_LENGTH

        private val HEX_PAYLOAD_RE = Regex("^[0-9a-f]{64}$")
        private val BASE64URL_PAYLOAD_RE = Regex("^[A-Za-z0-9_-]{43}$")

        /**
         * Generates a cryptographically strong 256-bit Bearer token (`32` random bytes from
         * [SecureRandom]) formatted as `hrm_<64 lowercase hex>` or `hrm_<43 base64url>`.
         */
        fun generateBearerToken256(
            format: BearerTokenFormat = BearerTokenFormat.HEX,
            random: SecureRandom = SecureRandom(),
        ): String {
            val bytes = ByteArray(TOKEN_ENTROPY_BYTES)
            random.nextBytes(bytes)
            return when (format) {
                BearerTokenFormat.HEX -> {
                    val sb = StringBuilder(HEX_TOKEN_LENGTH)
                    sb.append(TOKEN_PREFIX)
                    for (b in bytes) {
                        sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
                    }
                    sb.toString()
                }
                BearerTokenFormat.BASE64_URL -> {
                    TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                }
            }
        }

        /** Checks whether [token] carries full 256-bit hex or base64url token shape. */
        fun isStrong256BitToken(token: String): Boolean {
            val trimmed = token.trim()
            if (!trimmed.startsWith(TOKEN_PREFIX)) return false
            val payload = trimmed.removePrefix(TOKEN_PREFIX)
            return HEX_PAYLOAD_RE.matches(payload) || BASE64URL_PAYLOAD_RE.matches(payload)
        }

        /** Accepts strong 256-bit tokens as well as legacy >= 24-char non-whitespace Bearer keys. */
        fun isValidBearerToken(token: String): Boolean {
            val trimmed = token.trim()
            if (trimmed.length < MIN_TOKEN_LENGTH) return false
            return trimmed.none { it.isWhitespace() }
        }

        /**
         * Constant-time UTF-8 comparison backed by [MessageDigest.isEqual].
         * Rejects blank expected tokens fail-closed.
         */
        fun constantTimeEquals(expected: String, provided: String): Boolean {
            if (expected.isEmpty() || provided.isEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8),
            )
        }

        /**
         * Parses and validates an HTTP `Authorization: Bearer <token>` header using constant-time
         * [MessageDigest.isEqual]. Rejects missing/malformed schemes, extra whitespace segments,
         * and empty tokens.
         */
        fun verifyBearerHeader(authorizationHeader: String?, expectedToken: String): Boolean {
            val expected = expectedToken.trim()
            if (expected.isEmpty()) return false
            val raw = authorizationHeader?.trim().orEmpty()
            if (raw.length <= 7) return false
            val prefix = raw.substring(0, 7)
            if (!prefix.equals("Bearer ", ignoreCase = true)) return false
            val provided = raw.substring(7).trim()
            if (provided.isEmpty() || provided.any { it.isWhitespace() }) return false
            return constantTimeEquals(expected, provided)
        }

        /**
         * Authorizes an incoming request against [config]. Fails closed when server is disabled or
         * when Bearer authentication is required and the header does not match in constant time.
         */
        fun authorizeRequest(authorizationHeader: String?, config: LocalApiServerConfig): Boolean {
            if (!config.enabled) return false
            if (config.isLanActive) {
                if (!config.hasValidTokenForLan) return false
                return verifyBearerHeader(authorizationHeader, config.bearerToken)
            }
            if (config.bearerToken.isNotBlank()) {
                return verifyBearerHeader(authorizationHeader, config.bearerToken)
            }
            return true
        }

        /**
         * Validates config before launching the embedded `q4-npu --serve` server.
         * Returns `null` when valid, or an actionable error message.
         */
        fun validateForStart(config: LocalApiServerConfig): String? {
            if (config.port !in MIN_PORT..MAX_PORT) {
                return "Port must be between $MIN_PORT and $MAX_PORT."
            }
            if (config.isLanActive && !config.hasValidTokenForLan) {
                return "LAN Access (0.0.0.0) requires a strong Bearer token (>= $MIN_TOKEN_LENGTH chars)."
            }
            return null
        }

        /**
         * Builds the deterministic `q4-npu --serve` argument list mirroring `HarmonyEngineService`
         * JNI startup parameters (`--serve`, `--host`, `--port`, optional `--api-key`).
         */
        fun buildServeArgs(
            config: LocalApiServerConfig,
            modelPath: String,
            tokenizerPath: String,
            engramPath: String = "",
        ): List<String> {
            validateForStart(config)?.let { throw IllegalArgumentException(it) }
            val args = mutableListOf(
                "q4-npu",
                "--serve",
                "--host",
                config.effectiveBindHost,
                "--port",
                config.safePort.toString(),
                "--model",
                modelPath,
                "--tokenizer",
                tokenizerPath,
            )
            if (engramPath.isNotBlank()) {
                args += listOf("--engram", engramPath)
            }
            val cleanKey = config.bearerToken.trim()
            if (cleanKey.isNotEmpty()) {
                args += listOf("--api-key", cleanKey)
            }
            return args
        }

        /**
         * Ready-to-paste `curl` smoke-test targeting `http://<host>:<port>/v1/chat/completions`.
         * Defaults to a safe `"YOUR_API_KEY"` placeholder unless [includeLiveToken] is explicitly `true`.
         */
        fun buildCurlExample(
            config: LocalApiServerConfig,
            includeLiveToken: Boolean = false,
        ): String {
            val tokenDisplay = when {
                includeLiveToken && config.bearerToken.isNotBlank() -> config.bearerToken.trim()
                config.requiresBearerAuth -> LocalApiSnippetBuilder.SAFE_API_KEY_PLACEHOLDER
                else -> ""
            }
            val bodyJson = JSONObject().apply {
                put("model", config.safeModelId)
                put(
                    "messages",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Hello from Harmony Local API!"),
                    ),
                )
                put("stream", false)
            }.toString()
            val authLine = if (tokenDisplay.isNotEmpty()) {
                " \\\n  -H ${posixSingleQuote("Authorization: Bearer $tokenDisplay")}"
            } else {
                ""
            }
            return "curl -sS ${posixSingleQuote(config.chatCompletionsUrl)} \\\n" +
                "  -H 'Content-Type: application/json'$authLine \\\n" +
                "  -d ${posixSingleQuote(bodyJson)}"
        }

        /**
         * Persistent foreground-notification warning shown whenever the local server binds LAN (`0.0.0.0`).
         */
        fun formatLanNotificationWarning(
            bindHost: String,
            lanIpv4: String,
            port: Int,
        ): String? {
            if (bindHost == LOOPBACK_HOST || bindHost == "localhost") return null
            val host = lanIpv4.trim().takeIf { ApiHubConfig.isUsableLanIpv4(it) } ?: bindHost
            val safePort = port.coerceIn(MIN_PORT, MAX_PORT)
            return "LAN API exposed on http://$host:$safePort/v1 — Bearer auth active"
        }

        private fun posixSingleQuote(raw: String): String =
            "'" + raw.replace("\u0000", "").replace("'", "'\\''") + "'"
    }
}
