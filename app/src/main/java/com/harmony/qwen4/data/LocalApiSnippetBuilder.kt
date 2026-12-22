// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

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
            CodingAgentClient.OPENCODE -> LocalApiSnippet(
                client = client,
                title = "OpenCode (opencode.json)",
                filenameHint = "opencode.json",
                content = """
                    {
                      "${'$'}schema": "https://opencode.ai/config.json",
                      "provider": {
                        "harmony-local": {
                          "npm": "@ai-sdk/openai-compatible",
                          "name": "Harmony Local Qwen4",
                          "options": {
                            "baseURL": "$cleanBase",
                            "apiKey": "$keyValue"
                          },
                          "models": {
                            "$cleanModel": {
                              "name": "Qwen4-35B-A3B (On-Device NPU)"
                            }
                          }
                        }
                      }
                    }
                """.trimIndent(),
                usesPlaceholderKey = usePlaceholder,
            )

            CodingAgentClient.GOOSE -> LocalApiSnippet(
                client = client,
                title = "Goose (~/.config/goose/config.yaml)",
                filenameHint = "config.yaml",
                content = """
                    GOOSE_PROVIDER: openai
                    GOOSE_MODEL: $cleanModel
                    OPENAI_HOST: $cleanBase
                    OPENAI_API_KEY: "$keyValue"
                """.trimIndent(),
                usesPlaceholderKey = usePlaceholder,
            )

            CodingAgentClient.CURL -> LocalApiSnippet(
                client = client,
                title = "curl (OpenAI /v1/chat/completions)",
                filenameHint = "harmony_curl.sh",
                content = """
                    curl -sS "$cleanBase/chat/completions" \
                      -H "Content-Type: application/json" \
                      -H "Authorization: Bearer $keyValue" \
                      -d '{
                        "model": "$cleanModel",
                        "messages": [{"role": "user", "content": "Hello from local Harmony!"}],
                        "stream": false
                      }'
                """.trimIndent(),
                usesPlaceholderKey = usePlaceholder,
            )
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
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return "http://127.0.0.1:8080/v1"
        return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
    }
}
