package io.koaihttp

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Attaches `Authorization: Bearer <key>` only when [apiKey] is non-blank
 * (local servers like Ollama / LM Studio require no auth header), plus any
 * provider-specific [extraHeaders] (e.g. OpenRouter `HTTP-Referer`, `X-Title`).
 */
class AuthInterceptor(
    private val apiKey: String,
    private val extraHeaders: Map<String, String> = emptyMap(),
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val builder = chain.request().newBuilder()
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        extraHeaders.forEach { (key, value) ->
            builder.header(key, value)
        }
        return chain.proceed(builder.build())
    }
}
