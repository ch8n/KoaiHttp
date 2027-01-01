package io.koaihttp

sealed interface StreamEvent {
    data class Delta(val text: String) : StreamEvent
    data class Reasoning(val text: String) : StreamEvent
    data class Finish(val reason: String) : StreamEvent
    data class Usage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int,
    ) : StreamEvent
    data object Done : StreamEvent
}

sealed class KoaiHttpException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Auth(message: String) : KoaiHttpException(message)
    class RateLimit(val retryAfterMs: Long?, message: String = "HTTP 429 rate limited") : KoaiHttpException(message)
    class Http(val statusCode: Int, message: String) : KoaiHttpException("HTTP $statusCode: $message")
    class Network(cause: Throwable) : KoaiHttpException("Network I/O error: ${cause.message}", cause)
    class Parse(message: String, cause: Throwable? = null) : KoaiHttpException(message, cause)
}
