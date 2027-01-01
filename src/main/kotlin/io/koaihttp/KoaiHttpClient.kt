package io.koaihttp

import io.kelemetry.Kelemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * Pure Kotlin/JVM OpenAI-compatible Chat Completions client built directly on OkHttp
 * with built-in **Kelemetry** observability logging.
 *
 * Supports both non-streaming [chat] and streaming SSE [streamChat].
 */
class KoaiHttpClient(
    private val config: KoaiHttpConfig,
    private val client: OkHttpClient = KoaiHttpFactory.create(config),
    private val json: Json = KoaiJson,
) {
    /**
     * Non-streaming Chat Completions request.
     */
    suspend fun chat(
        messages: List<Message>,
        model: String = config.defaultModel,
        temperature: Double? = null,
        maxTokens: Int? = null,
        traceId: String? = null,
        sessionId: String? = null,
    ): ChatResponse {
        val startNs = System.nanoTime()
        val resolvedTraceId = traceId ?: if (config.enableTelemetry) Kelemetry.newTraceId() else null
        val payload = ChatRequest(
            model = model,
            messages = messages,
            stream = false,
            temperature = temperature,
            maxTokens = maxTokens,
            streamOptions = null,
        )
        val reqBuilder = Request.Builder()
            .url("${config.normalizedBaseUrl}/chat/completions")
            .header("Accept", "application/json")
            .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE))
        if (resolvedTraceId != null) reqBuilder.header("X-Trace-Id", resolvedTraceId)
        if (sessionId != null) reqBuilder.header("X-Session-Id", sessionId)

        val call = client.newCall(reqBuilder.build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return
                    val err = KoaiHttpException.Network(e)
                    logError(resolvedTraceId, sessionId, model, stream = false, startNs, err)
                    cont.resumeWithException(err)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            val err = mapHttpError(res)
                            logError(resolvedTraceId, sessionId, model, stream = false, startNs, err)
                            cont.resumeWithException(err)
                            return
                        }
                        val bodyText = res.body?.string().orEmpty()
                        try {
                            val decoded = json.decodeFromString<ChatResponse>(bodyText)
                            val durMs = (System.nanoTime() - startNs) / 1_000_000
                            if (config.enableTelemetry && resolvedTraceId != null) {
                                val usage = decoded.usage
                                Kelemetry.tag(resolvedTraceId, sessionId).llm(
                                    model = decoded.model ?: model,
                                    promptTokens = usage?.promptTokens ?: 0,
                                    completionTokens = usage?.completionTokens ?: 0,
                                    durationMs = durMs,
                                    attrs = mapOf(
                                        "client" to "koaihttp",
                                        "stream" to "false",
                                        "finishReason" to (decoded.choices.firstOrNull()?.finishReason ?: "-"),
                                    ),
                                )
                            }
                            cont.resume(decoded)
                        } catch (e: Exception) {
                            val err = KoaiHttpException.Parse("Invalid JSON response: ${e.message}", e)
                            logError(resolvedTraceId, sessionId, model, stream = false, startNs, err)
                            cont.resumeWithException(err)
                        }
                    }
                }
            })
        }
    }

    /**
     * Streaming Chat Completions over SSE (`text/event-stream`).
     * Cancelling the collecting coroutine immediately calls `call.cancel()`.
     */
    fun streamChat(
        messages: List<Message>,
        model: String = config.defaultModel,
        temperature: Double? = null,
        maxTokens: Int? = null,
        includeUsage: Boolean = true,
        maxPreStreamRetries: Int = 2,
        traceId: String? = null,
        sessionId: String? = null,
    ): Flow<StreamEvent> {
        val emittedAnyContent = AtomicBoolean(false)
        val usageRef = AtomicReference<StreamEvent.Usage?>(null)
        val finishReasonRef = AtomicReference<String?>(null)
        val startNs = System.nanoTime()
        val resolvedTraceId = traceId ?: if (config.enableTelemetry) Kelemetry.newTraceId() else null

        val baseFlow = callbackFlow {
            if (config.enableTelemetry && resolvedTraceId != null) {
                Kelemetry.tag(resolvedTraceId, sessionId).i(
                    name = "koaihttp.stream.start",
                    attrs = mapOf(
                        "client" to "koaihttp",
                        "model" to model,
                        "messages" to messages.size.toString(),
                    ),
                )
            }

            val payload = ChatRequest(
                model = model,
                messages = messages,
                stream = true,
                temperature = temperature,
                maxTokens = maxTokens,
                streamOptions = if (includeUsage) StreamOptions(includeUsage = true) else null,
            )

            val reqBuilder = Request.Builder()
                .url("${config.normalizedBaseUrl}/chat/completions")
                .header("Accept", "text/event-stream")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-cache")
                .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE))
            if (resolvedTraceId != null) reqBuilder.header("X-Trace-Id", resolvedTraceId)
            if (sessionId != null) reqBuilder.header("X-Session-Id", sessionId)

            val call = client.newCall(reqBuilder.build())
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!call.isCanceled()) {
                        val err = KoaiHttpException.Network(e)
                        logError(resolvedTraceId, sessionId, model, stream = true, startNs, err)
                        close(err)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            val err = mapHttpError(res)
                            logError(resolvedTraceId, sessionId, model, stream = true, startNs, err)
                            close(err)
                            return
                        }
                        val source = res.body?.source() ?: run {
                            logStreamComplete(resolvedTraceId, sessionId, model, startNs, usageRef.get(), finishReasonRef.get())
                            trySend(StreamEvent.Done)
                            close()
                            return
                        }

                        val parser = SseLineParser()
                        try {
                            while (!call.isCanceled()) {
                                val line = source.readUtf8Line()
                                if (line == null) {
                                    parser.flush()?.let { frame ->
                                        if (dispatchFrame(frame)) return@use
                                    }
                                    break
                                }
                                parser.feedLine(line)?.let { frame ->
                                    if (dispatchFrame(frame)) {
                                        logStreamComplete(resolvedTraceId, sessionId, model, startNs, usageRef.get(), finishReasonRef.get())
                                        trySend(StreamEvent.Done)
                                        close()
                                        return
                                    }
                                }
                            }
                            if (!call.isCanceled()) {
                                logStreamComplete(resolvedTraceId, sessionId, model, startNs, usageRef.get(), finishReasonRef.get())
                                trySend(StreamEvent.Done)
                                close()
                            }
                        } catch (e: Exception) {
                            if (!call.isCanceled()) {
                                val mapped = if (e is IOException) KoaiHttpException.Network(e) else e
                                logError(resolvedTraceId, sessionId, model, stream = true, startNs, mapped)
                                close(mapped)
                            }
                        }
                    }
                }

                /** Returns true when `[DONE]` was received. */
                private fun dispatchFrame(frame: SseLineParser.SseFrame): Boolean {
                    return when (frame) {
                        is SseLineParser.SseFrame.Done -> true
                        is SseLineParser.SseFrame.Data -> {
                            val chunk = try {
                                json.decodeFromString<ChatChunk>(frame.payload)
                            } catch (e: Exception) {
                                throw KoaiHttpException.Parse("Invalid SSE JSON chunk: ${frame.payload}", e)
                            }
                            emitChunkEvents(chunk)
                            false
                        }
                    }
                }

                private fun emitChunkEvents(chunk: ChatChunk) {
                    chunk.choices.firstOrNull()?.let { choice ->
                        choice.delta.reasoning?.takeIf { it.isNotEmpty() }?.let {
                            trySend(StreamEvent.Reasoning(it))
                        }
                        choice.delta.content?.takeIf { it.isNotEmpty() }?.let {
                            trySend(StreamEvent.Delta(it))
                        }
                        choice.finishReason?.let {
                            finishReasonRef.set(it)
                            trySend(StreamEvent.Finish(it))
                        }
                    }
                    chunk.usage?.let { u ->
                        val usageEvent = StreamEvent.Usage(
                            promptTokens = u.promptTokens,
                            completionTokens = u.completionTokens,
                            totalTokens = u.totalTokens,
                        )
                        usageRef.set(usageEvent)
                        trySend(usageEvent)
                    }
                }
            })

            awaitClose { call.cancel() }
        }

        // Safe pre-stream retry gate: NEVER auto-retry once the first token arrived.
        return baseFlow
            .onEach { event ->
                if (event is StreamEvent.Delta || event is StreamEvent.Reasoning) {
                    emittedAnyContent.set(true)
                }
            }
            .retryWhen { cause, attempt ->
                val canRetry = !emittedAnyContent.get() &&
                    attempt < maxPreStreamRetries &&
                    when (cause) {
                        is KoaiHttpException.RateLimit -> true
                        is KoaiHttpException.Network -> true
                        is KoaiHttpException.Http -> cause.statusCode in listOf(500, 502, 503, 504)
                        else -> false
                    }
                if (canRetry) {
                    val waitMs = (cause as? KoaiHttpException.RateLimit)?.retryAfterMs
                        ?: (500L * (1L shl attempt.toInt()))
                    if (config.enableTelemetry && resolvedTraceId != null) {
                        Kelemetry.tag(resolvedTraceId, sessionId).w(
                            name = "koaihttp.stream.retry",
                            attrs = mapOf(
                                "client" to "koaihttp",
                                "model" to model,
                                "attempt" to "${attempt + 1}/$maxPreStreamRetries",
                                "waitMs" to waitMs.toString(),
                                "reason" to (cause::class.simpleName ?: "Throwable"),
                            ),
                        )
                    }
                    delay(waitMs)
                }
                canRetry
            }
            .flowOn(Dispatchers.IO)
    }

    private fun logStreamComplete(
        traceId: String?,
        sessionId: String?,
        model: String,
        startNs: Long,
        usage: StreamEvent.Usage?,
        finishReason: String?,
    ) {
        if (!config.enableTelemetry || traceId == null) return
        val durMs = (System.nanoTime() - startNs) / 1_000_000
        Kelemetry.tag(traceId, sessionId).llm(
            model = model,
            promptTokens = usage?.promptTokens ?: 0,
            completionTokens = usage?.completionTokens ?: 0,
            durationMs = durMs,
            attrs = mapOf(
                "client" to "koaihttp",
                "stream" to "true",
                "finishReason" to (finishReason ?: "-"),
            ),
        )
    }

    private fun logError(
        traceId: String?,
        sessionId: String?,
        model: String,
        stream: Boolean,
        startNs: Long,
        error: Throwable,
    ) {
        if (!config.enableTelemetry || traceId == null) return
        val durMs = (System.nanoTime() - startNs) / 1_000_000
        Kelemetry.tag(traceId, sessionId).e(
            name = if (stream) "koaihttp.stream.error" else "koaihttp.chat.error",
            error = error,
            attrs = mapOf(
                "client" to "koaihttp",
                "model" to model,
                "durationMs" to durMs.toString(),
                "error" to (error::class.simpleName ?: "Throwable"),
            ),
        )
    }

    private fun mapHttpError(response: Response): KoaiHttpException {
        val code = response.code
        val rawBody = try {
            response.body?.string().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val parsedMsg = try {
            json.decodeFromString<ErrorEnvelope>(rawBody).error?.message
        } catch (_: Exception) {
            null
        }
        val message = parsedMsg ?: rawBody.ifBlank { response.message }

        return when (code) {
            401, 403 -> KoaiHttpException.Auth("HTTP $code: $message")
            429 -> {
                val retryAfterSec = response.header("Retry-After")?.toLongOrNull()
                KoaiHttpException.RateLimit(retryAfterMs = retryAfterSec?.times(1000L), message = "HTTP 429: $message")
            }
            else -> KoaiHttpException.Http(code, message)
        }
    }
}
