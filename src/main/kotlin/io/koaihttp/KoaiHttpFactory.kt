package io.koaihttp

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Creates a single, shareable [OkHttpClient] tuned for OpenAI-compatible SSE streaming.
 *
 * Key decisions:
 * - `connectTimeout = 10s`: fail fast if offline / DNS fails.
 * - `writeTimeout = 30s`: allow larger context/vision JSON request bodies.
 * - `readTimeout = 60s` (or `0` for long reasoning pauses): idle gap BETWEEN chunks.
 * - `callTimeout = 0s`: total stream duration is unbounded; use coroutine `withTimeout()` instead.
 */
object KoaiHttpFactory {
    fun create(
        config: KoaiHttpConfig,
        logger: (String) -> Unit = { println("[koaihttp] $it") },
    ): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = config.maxRequests
            maxRequestsPerHost = config.maxRequestsPerHost
        }

        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(maxIdleConnections = 8, keepAliveDuration = 5, TimeUnit.MINUTES))
            .connectTimeout(config.connectTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(config.writeTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(config.readTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor(AuthInterceptor(config.apiKey, config.extraHeaders))
            .addInterceptor(RequestIdInterceptor())
            .addInterceptor(SafeSseLogInterceptor(enableTelemetry = config.enableTelemetry, logger = logger))
            .build()
    }
}
