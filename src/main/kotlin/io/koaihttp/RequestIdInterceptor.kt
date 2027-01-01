package io.koaihttp

import okhttp3.Interceptor
import okhttp3.Response
import java.util.UUID

/**
 * Adds a correlation `X-Request-Id` header so logs, Kelemetry traces, and
 * provider support tickets can be matched to individual calls.
 */
class RequestIdInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (req.header("X-Request-Id") != null) {
            return chain.proceed(req)
        }
        val updated = req.newBuilder()
            .header("X-Request-Id", UUID.randomUUID().toString())
            .build()
        return chain.proceed(updated)
    }
}
