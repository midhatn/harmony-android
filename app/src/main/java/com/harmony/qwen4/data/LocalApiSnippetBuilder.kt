// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.json.JSONArray
import org.json.JSONObject

enum class CodingAgentClient(val displayName: String, val wire: String) {
    OPENCODE("OpenCode", "opencode"),
    GOOSE("Goose", "goose"),
    CURL("curl", "curl"),
}

data class LocalApiSnippet(
    val client: CodingAgentClient,
    val title: String,
    val filenameHint: String,
    val content: String,
    val usesPlaceholderKey: Boolean,
)

/**
 * Clean-room coding-agent Local API snippet generator (`OpenCode`, `Goose`, `curl`) with a
 * strictly safe `"YOUR_API_KEY"` default so copied/shared configs never accidentally leak a live
 * Bearer token unless the user explicitly opts in (`includeRealKey = true`).
 *
 * Uses standard localhost (`127.0.0.1:<port>/v1`) or user-provided host with zero mDNS /
 * `CHANGE_WIFI_MULTICAST_STATE` permissions.
 */
object LocalApiSnippetBuilder {

    const val SAFE_API_KEY_PLACEHOLDER: String = "YOUR_API_KEY"

    fun buildSnippet(
        client: CodingAgentClient,
        baseUrl: String = "http://127.0.0.1:8080/v1",
        modelId: String = ApiHubConfig.DEFAULT_MODEL_ID,
        realApiKey: String = "",
        includeRealKey: Boolean = false,
    ): LocalApiSnippet {
        val cleanBase = normalizeBaseUrl(baseUrl)
        val cleanModel = modelId.trim().ifEmpty { ApiHubConfig.DEFAULT_MODEL_ID }
        val usePlaceholder = !includeRealKey || realApiKey.isBlank()
        val keyValue = if (usePlaceholder) SAFE_API_KEY_PLACEHOLDER else realApiKey.trim()

        return when (client) {
            CodingAgentClient.OPENCODE -> {
                val json = JSONObject().apply {
                    put("\$schema", "https://opencode.ai/config.json")
                    put(
                        "provider",
                        JSONObject().put(
                            "harmony-local",
                            JSONObject().apply {
                                put("npm", "@ai-sdk/openai-compatible")
                                put("name", "Harmony Local Qwen4")
                                put(
                                    "options",
                                    JSONObject().apply {
                                        put("baseURL", cleanBase)
                                        put("apiKey", keyValue)
                                    },
                                )
                                put(
                                    "models",
                                    JSONObject().put(
                                        cleanModel,
                                        JSONObject().put("name", "Qwen4-35B-A3B (On-Device NPU)"),
                                    ),
                                )
                            },
                        ),
                    )
                }.toString(2)
                LocalApiSnippet(
                    client = client,
                    title = "OpenCode (opencode.json)",
                    filenameHint = "opencode.json",
                    content = json,
                    usesPlaceholderKey = usePlaceholder,
                )
            }

            CodingAgentClient.GOOSE -> LocalApiSnippet(
                client = client,
                title = "Goose (~/.config/goose/config.yaml)",
                filenameHint = "config.yaml",
                content = buildString {
                    appendLine("GOOSE_PROVIDER: openai")
                    appendLine("GOOSE_MODEL: ${yamlDoubleQuote(cleanModel)}")
                    appendLine("OPENAI_HOST: ${yamlDoubleQuote(cleanBase)}")
                    append("OPENAI_API_KEY: ${yamlDoubleQuote(keyValue)}")
                },
                usesPlaceholderKey = usePlaceholder,
            )

            CodingAgentClient.CURL -> {
                val reqBody = JSONObject().apply {
                    put("model", cleanModel)
                    put(
                        "messages",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", "Hello from local Harmony!"),
                        ),
                    )
                    put("stream", false)
                }.toString()
                val curlUrl = posixSingleQuote("$cleanBase/chat/completions")
                val authHdr = posixSingleQuote("Authorization: Bearer $keyValue")
                val dataArg = posixSingleQuote(reqBody)
                LocalApiSnippet(
                    client = client,
                    title = "curl (OpenAI /v1/chat/completions)",
                    filenameHint = "harmony_curl.sh",
                    content = "curl -sS $curlUrl \\\n" +
                        "  -H 'Content-Type: application/json' \\\n" +
                        "  -H $authHdr \\\n" +
                        "  -d $dataArg",
                    usesPlaceholderKey = usePlaceholder,
                )
            }
        }
    }

    fun buildAllSnippets(
        baseUrl: String = "http://127.0.0.1:8080/v1",
        modelId: String = ApiHubConfig.DEFAULT_MODEL_ID,
        realApiKey: String = "",
        includeRealKey: Boolean = false,
    ): List<LocalApiSnippet> = CodingAgentClient.entries.map { client ->
        buildSnippet(client, baseUrl, modelId, realApiKey, includeRealKey)
    }

    private fun normalizeBaseUrl(raw: String): String {
        var trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return "http://127.0.0.1:8080/v1"
        for (suffix in listOf("/chat/completions", "/completions", "/models")) {
            if (trimmed.endsWith(suffix, ignoreCase = true)) {
                trimmed = trimmed.dropLast(suffix.length).trimEnd('/')
            }
        }
        return if (trimmed.endsWith("/v1", ignoreCase = true)) trimmed else "$trimmed/v1"
    }

    private fun yamlDoubleQuote(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code >= 0x20) sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun posixSingleQuote(raw: String): String =
        "'" + raw.replace("\u0000", "").replace("'", "'\\''") + "'"
}
