package io.koaihttp.playground

import io.kelemetry.Kelemetry
import io.kelemetry.KelemetryConfig
import io.koaihttp.KoaiHttpClient
import io.koaihttp.KoaiHttpConfig
import io.koaihttp.KoaiHttpFactory
import io.koaihttp.Message
import io.koaihttp.StreamEvent
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit

/**
 * Interactive playground for testing [KoaiHttpClient] with Kelemetry logging against:
 *  - Any real OpenAI-compatible API via env vars:
 *      AI_BASE_URL  (default: https://api.openai.com/v1)
 *      AI_API_KEY   (optional for local Ollama / LM Studio)
 *      AI_MODEL     (default: gpt-4o-mini)
 *  - Built-in local MockWebServer SSE demo:
 *      gradle playground --args="--mock"
 */
fun main(args: Array<String>): Unit = runBlocking {
    val useMock = args.contains("--mock")
    val useNonStreaming = args.contains("--no-stream")

    // Initialize Kelemetry (flat Timber-style telemetry, in-memory only for playground)
    Kelemetry.init(
        KelemetryConfig(
            dbPath = null,
            jsonlPath = null,
            dashboardPort = null,
        )
    )

    var mockServer: MockWebServer? = null
    val config = if (useMock) {
        mockServer = MockWebServer().apply {
            enqueue(buildMockSseResponse(nonStreaming = useNonStreaming))
            start()
        }
        KoaiHttpConfig(
            baseUrl = mockServer.url("/v1").toString(),
            apiKey = "mock-key",
            defaultModel = "mock-gpt-4o-mini",
            enableTelemetry = true,
        )
    } else {
        KoaiHttpConfig(
            baseUrl = System.getenv("AI_BASE_URL") ?: "https://api.openai.com/v1",
            apiKey = System.getenv("AI_API_KEY") ?: "",
            defaultModel = System.getenv("AI_MODEL") ?: "gpt-4o-mini",
            enableTelemetry = true,
        )
    }

    val httpClient = KoaiHttpFactory.create(config)
    val client = KoaiHttpClient(config, httpClient)
    val traceId = Kelemetry.newTraceId()

    println("=== KoaiHttp Playground ===")
    println("mode     : ${if (useMock) "MOCK (MockWebServer)" else "LIVE"}")
    println("baseUrl  : ${config.normalizedBaseUrl}")
    println("model    : ${config.defaultModel}")
    println("streaming: ${!useNonStreaming}")
    println("traceId  : $traceId")
    println("---------------------------")

    val defaultPrompt = "Explain how KoaiHttp streams OpenAI SSE responses in Kotlin."
    val prompt = if (useMock) {
        defaultPrompt
    } else {
        print("Prompt [Enter for default]: ")
        readlnOrNull()?.takeIf { it.isNotBlank() } ?: defaultPrompt
    }

    val messages = listOf(
        Message(role = "system", content = "Be concise and technical."),
        Message(role = "user", content = prompt),
    )

    try {
        if (useNonStreaming) {
            val response = client.chat(messages, traceId = traceId, sessionId = "playground")
            println("\nResponse:\n${response.choices.firstOrNull()?.message?.content.orEmpty()}")
            response.usage?.let {
                println("\n[usage] prompt=${it.promptTokens}, completion=${it.completionTokens}, total=${it.totalTokens}")
            }
        } else {
            println("\nStreaming:")
            client.streamChat(messages, traceId = traceId, sessionId = "playground")
                .catch { err ->
                    println("\n[error] ${err::class.simpleName}: ${err.message}")
                }
                .collect { event ->
                    when (event) {
                        is StreamEvent.Reasoning -> print("[think] ${event.text}")
                        is StreamEvent.Delta -> {
                            print(event.text)
                            System.out.flush()
                        }
                        is StreamEvent.Finish -> println("\n\n[finish] reason=${event.reason}")
                        is StreamEvent.Usage -> println(
                            "[usage] prompt=${event.promptTokens}, completion=${event.completionTokens}, total=${event.totalTokens}"
                        )
                        is StreamEvent.Done -> println("[done]")
                    }
                }
        }
    } finally {
        mockServer?.shutdown()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
        Kelemetry.shutdown()
    }
}

private fun buildMockSseResponse(nonStreaming: Boolean): MockResponse {
    if (nonStreaming) {
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json")
            .setBody(
                """
                {
                  "id": "chatcmpl-mock-1",
                  "model": "mock-gpt-4o-mini",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "content": "KoaiHttp opens a chunked HTTP response and streams each SSE data frame lazily via BufferedSource.readUtf8Line()."
                      },
                      "finish_reason": "stop"
                    }
                  ],
                  "usage": { "prompt_tokens": 18, "completion_tokens": 22, "total_tokens": 40 }
                }
                """.trimIndent()
            )
    }

    val sseBody = buildString {
        appendLine(": mock keep-alive comment")
        appendLine()
        appendLine("""data: {"id":"chatcmpl-mock-1","choices":[{"index":0,"delta":{"role":"assistant"}}]}""")
        appendLine()
        appendLine("""data: {"id":"chatcmpl-mock-1","choices":[{"index":0,"delta":{"reasoning_content":"Framing SSE lines..."}}]}""")
        appendLine()
        val words = listOf("KoaiHttp ", "streams ", "OpenAI ", "SSE ", "tokens ", "lazily ", "via ", "BufferedSource ", "and ", "callbackFlow!")
        words.forEach { w ->
            appendLine("""data: {"id":"chatcmpl-mock-1","choices":[{"index":0,"delta":{"content":"$w"}}]}""")
            appendLine()
        }
        appendLine("""data: {"id":"chatcmpl-mock-1","choices":[{"index":0,"finish_reason":"stop"}],"usage":{"prompt_tokens":18,"completion_tokens":10,"total_tokens":28}}""")
        appendLine()
        appendLine("data: [DONE]")
        appendLine()
    }

    return MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "text/event-stream; charset=utf-8")
        .throttleBody(48, 40, TimeUnit.MILLISECONDS)
        .setBody(sseBody)
}
