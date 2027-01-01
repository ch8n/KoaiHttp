![KoaiHttp Banner](./system-design-canvas/banner.png)

# KoaiHttp

Pure Kotlin/JVM client for **OpenAI-compatible Chat Completions APIs**, built directly on **OkHttp** with full **SSE streaming** support, safe pre-stream retries, and built-in **[Kelemetry](https://github.com/ch8n/kelemetry)** observability logging.

Swap `baseUrl` and `defaultModel` to target **OpenAI**, **OpenRouter**, **Groq**, **Gemini OpenAI-compat**, **Ollama**, **vLLM**, or **LM Studio** with the same lightweight library.

---

## System Design Diagrams

> Interactive HTML source artboards live in [`system-design-canvas/`](./system-design-canvas/).

### 1. Architecture & HTTP Wiring
![KoaiHttp Architecture & HTTP Wiring](./system-design-canvas/01-architecture-http-wiring.png)

### 2. Wire Sequence & SSE Frame Anatomy
![Wire Sequence & SSE Frame Anatomy](./system-design-canvas/02-wire-sequence-sse-anatomy.png)

### 3. OkHttpClient Builder & Interceptors
![OkHttpClient Builder & Interceptors](./system-design-canvas/03-okhttpclient-interceptors.png)

### 4. SSE Parser & `callbackFlow` Streaming
![SSE Parser & callbackFlow Streaming](./system-design-canvas/04-sse-parser-callbackflow.png)

### 5. Errors, Pre-Stream Retry Gate & Checklist
![Errors, Pre-Stream Retry Gate & Checklist](./system-design-canvas/05-errors-retry-checklist.png)

---

## Install

### JitPack

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.ch8n:KoaiHttp:v0.1.0")
}
```

### GitHub Packages

Requires a GitHub Personal Access Token with `read:packages` scope (`gpr.user` / `gpr.key` in `~/.gradle/gradle.properties`), which also resolves the transitive [`io.kelemetry:kelemetry-core`](https://github.com/ch8n/kelemetry) dependency:

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/ch8n/KoaiHttp")
        credentials {
            username = findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR")
            password = findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
        }
    }
    maven {
        url = uri("https://maven.pkg.github.com/ch8n/kelemetry")
        credentials {
            username = findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR")
            password = findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    implementation("io.koaihttp:koaihttp:0.1.0")
}
```

---

## Quick Usage (with Kelemetry Logging)

```kotlin
import io.kelemetry.Kelemetry
import io.kelemetry.KelemetryConfig
import io.koaihttp.*

// Optional: point Kelemetry at your SQLite file & live dashboard (:8790)
Kelemetry.init(
    KelemetryConfig(
        dbPath = "kelemetry.db",
        retentionDays = 30,
        dashboardPort = 8790,
    )
)

val config = KoaiHttpConfig(
    baseUrl = "https://api.openai.com/v1",
    apiKey = System.getenv("OPENAI_API_KEY"),
    defaultModel = "gpt-4o-mini",
    enableTelemetry = true, // emits flat Kelemetry.http() + Kelemetry.llm() logs
)

val client = KoaiHttpClient(config)
val traceId = Kelemetry.newTraceId()

// Streaming SSE
client.streamChat(
    messages = listOf(Message("user", "Explain SSE in one sentence.")),
    traceId = traceId,
    sessionId = "demo-session",
).collect { event ->
    when (event) {
        is StreamEvent.Reasoning -> print("[think] ${event.text}")
        is StreamEvent.Delta -> print(event.text)
        is StreamEvent.Finish -> println("\n[finish] ${event.reason}")
        is StreamEvent.Usage -> println("[usage] total=${event.totalTokens}")
        is StreamEvent.Done -> println("[done]")
    }
}

// Non-streaming
val reply = client.chat(
    messages = listOf(Message("user", "Say pong.")),
    traceId = traceId,
    sessionId = "demo-session",
)
println(reply.choices.first().message.content)
```

---

## What [Kelemetry](https://github.com/ch8n/kelemetry) Logs Automatically

Every call through `KoaiHttpClient` / `SafeSseLogInterceptor` emits flat Timber-style events without buffering SSE bodies or leaking `Authorization`:

- **`HTTP`** (`SafeSseLogInterceptor`): method, path, HTTP status, TTFB (ms), `X-Request-Id`, host, content-type
- **`LLM_CALL`** (`KoaiHttpClient`): model, prompt/completion tokens, total duration (ms), `stream=true|false`, `finishReason`
- **`WARN`** (`koaihttp.stream.retry`): pre-stream retry attempts (`429`, network I/O, `5xx`) before the first token arrives
- **`ERROR`** (`koaihttp.chat.error` / `koaihttp.stream.error` / `koaihttp.http.failed`): error class & message

Set `enableTelemetry = false` on `KoaiHttpConfig` to silence Kelemetry emission.

---

## Project Layout

```text
KoaiHttp/
├── build.gradle.kts                  # Pure JVM library + maven-publish + release task
├── settings.gradle.kts
├── gradle.properties
├── .github/workflows/                # CI & GitHub Packages publish (on v* tags)
├── system-design-canvas/             # Banner, HTML + PNG diagrams, canvas.json
└── src/
    ├── main/kotlin/io/koaihttp/
    │   ├── KoaiHttpConfig.kt
    │   ├── KoaiHttpFactory.kt
    │   ├── AuthInterceptor.kt
    │   ├── RequestIdInterceptor.kt
    │   ├── SafeSseLogInterceptor.kt
    │   ├── KoaiHttpDtos.kt
    │   ├── StreamEvent.kt
    │   ├── SseLineParser.kt
    │   └── KoaiHttpClient.kt
    └── test/kotlin/io/koaihttp/
        ├── SseLineParserTest.kt
        ├── KoaiHttpClientMockTest.kt
        └── playground/PlaygroundMain.kt
```

---

## Local Development & Playground

```bash
# Run unit & MockWebServer SSE tests
gradle test

# Run the playground against built-in mock SSE server (no API key needed)
gradle playground --args="--mock"

# Non-streaming mock
gradle playground --args="--mock --no-stream"

# Live OpenAI-compatible endpoint (OpenAI / Ollama / Groq / OpenRouter)
AI_BASE_URL=http://localhost:11434/v1 AI_MODEL=llama3.1 gradle playground
```

---

## Release & Publish

The root `release` Gradle task runs tests, updates `CHANGELOG.md`, tags & pushes `v<version>`, creates/updates the **GitHub Release**, and logs the release event to your running Kelemetry dashboard:

```bash
gradle release -PreleaseVersion=0.1.0 --no-configuration-cache
```

Pushing a `v*` tag triggers `.github/workflows/publish.yml` to publish `io.koaihttp:koaihttp:<version>` to **GitHub Packages**.
