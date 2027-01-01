package io.koaihttp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class KoaiHttpClientMockTest {

    private lateinit var server: MockWebServer
    private lateinit var client: KoaiHttpClient

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        val config = KoaiHttpConfig(
            baseUrl = server.url("/v1").toString(),
            apiKey = "sk-test-secret",
            defaultModel = "test-model",
            extraHeaders = mapOf("X-App" to "koaihttp"),
            enableTelemetry = true,
        )
        client = KoaiHttpClient(config, KoaiHttpFactory.create(config, logger = {}))
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `streamChat emits delta, finish, usage, and done and sends auth headers`() = runTest {
        val sse = """
            : keep-alive

            data: {"choices":[{"index":0,"delta":{"content":"Hello "}}]}

            data: {"choices":[{"index":0,"delta":{"content":"world!"}}]}

            data: {"choices":[{"index":0,"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}

            data: [DONE]

        """.trimIndent() + "\n"

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody(sse)
        )

        val events = client.streamChat(listOf(Message("user", "hi")), traceId = "trace-1").toList()

        assertEquals(
            listOf(
                StreamEvent.Delta("Hello "),
                StreamEvent.Delta("world!"),
                StreamEvent.Finish("stop"),
                StreamEvent.Usage(5, 2, 7),
                StreamEvent.Done,
            ),
            events
        )

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer sk-test-secret", recorded.getHeader("Authorization"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertEquals("identity", recorded.getHeader("Accept-Encoding"))
        assertEquals("koaihttp", recorded.getHeader("X-App"))
        assertEquals("trace-1", recorded.getHeader("X-Trace-Id"))
    }

    @Test
    fun `chat returns non-streaming response`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "id": "chatcmpl-1",
                      "choices": [{"index": 0, "message": {"role": "assistant", "content": "pong"}, "finish_reason": "stop"}],
                      "usage": {"prompt_tokens": 2, "completion_tokens": 1, "total_tokens": 3}
                    }
                    """.trimIndent()
                )
        )

        val res = client.chat(listOf(Message("user", "ping")))
        assertEquals("pong", res.choices.first().message.content)
        assertEquals(3, res.usage?.totalTokens)
    }

    @Test
    fun `streamChat fails fast on 401 without retrying`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Invalid API key"}}""")
        )

        val err = assertFailsWith<KoaiHttpException.Auth> {
            client.streamChat(listOf(Message("user", "hi"))).toList()
        }
        assertIs<KoaiHttpException.Auth>(err)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `streamChat retries pre-stream 503 then succeeds`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("overloaded"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n")
        )

        val events = client.streamChat(listOf(Message("user", "hi")), maxPreStreamRetries = 2).toList()
        assertEquals(listOf(StreamEvent.Delta("ok"), StreamEvent.Done), events)
        assertEquals(2, server.requestCount)
    }
}
