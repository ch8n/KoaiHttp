package io.koaihttp

import io.kelemetry.Kelemetry
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Logs request method, URL, correlation ID, HTTP status, content-type, and
 * time-to-first-byte (TTFB) WITHOUT logging `Authorization` or buffering the
 * response body (which would stall/deadlock SSE streams).
 *
 * When [enableTelemetry] is true, emits a flat `Kelemetry.http(...)` event.
 */
class SafeSseLogInterceptor(
    private val enableTelemetry: Boolean = true,
    private val logger: (String) -> Unit = { println("[koaihttp] $it") },
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val reqId = req.header("X-Request-Id") ?: "-"
        val traceId = req.header("X-Trace-Id")
        val sessionId = req.header("X-Session-Id")
        val startNs = System.nanoTime()
        val label = "${req.method} ${req.url.encodedPath}"

        return try {
            val res = chain.proceed(req)
            val ttfbMs = (System.nanoTime() - startNs) / 1_000_000
            val contentType = res.header("Content-Type") ?: "-"
            logger("${req.method} ${req.url} -> ${res.code} (${ttfbMs}ms, $contentType, id=$reqId)")
            if (enableTelemetry) {
                val attrs = mapOf(
                    "client" to "koaihttp",
                    "requestId" to reqId,
                    "host" to req.url.host,
                    "contentType" to contentType,
                )
                if (traceId != null) {
                    Kelemetry.tag(traceId, sessionId).http(
                        name = label,
                        durationMs = ttfbMs,
                        statusCode = res.code,
                        attrs = attrs,
                    )
                } else {
                    Kelemetry.http(
                        name = label,
                        durationMs = ttfbMs,
                        statusCode = res.code,
                        attrs = attrs,
                    )
                }
            }
            res
        } catch (t: Throwable) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            logger("${req.method} ${req.url} -> FAILED ${t::class.simpleName}: ${t.message} (${elapsedMs}ms, id=$reqId)")
            if (enableTelemetry) {
                val errAttrs = mapOf(
                    "client" to "koaihttp",
                    "requestId" to reqId,
                    "host" to req.url.host,
                    "error" to (t::class.simpleName ?: "Throwable"),
                )
                val log = if (traceId != null) Kelemetry.tag(traceId, sessionId) else null
                if (log != null) {
                    log.e("koaihttp.http.failed $label", message = t.message, attrs = errAttrs)
                } else {
                    Kelemetry.e("koaihttp.http.failed $label", message = t.message, attrs = errAttrs)
                }
            }
            throw t
        }
    }
}
