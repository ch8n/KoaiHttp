package io.koaihttp

/**
 * Configuration for any OpenAI-compatible Chat Completions endpoint.
 * Swap [baseUrl] and [defaultModel] to target OpenAI, OpenRouter, Groq,
 * Gemini OpenAI-compat, Ollama, vLLM, or LM Studio with the same client.
 */
data class KoaiHttpConfig(
    val baseUrl: String,
    val apiKey: String = "",
    val defaultModel: String,
    val extraHeaders: Map<String, String> = emptyMap(),
    val connectTimeoutSeconds: Long = 10,
    val writeTimeoutSeconds: Long = 30,
    val readTimeoutSeconds: Long = 60,
    val maxRequests: Int = 32,
    val maxRequestsPerHost: Int = 8,
    /** When true, emits flat HTTP & LLM telemetry events through Kelemetry. */
    val enableTelemetry: Boolean = true,
) {
    /** Normalized base URL without trailing slash (e.g. `https://api.openai.com/v1`). */
    val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    init {
        require(normalizedBaseUrl.isNotBlank()) { "baseUrl must not be blank" }
        require(defaultModel.isNotBlank()) { "defaultModel must not be blank" }
    }
}
