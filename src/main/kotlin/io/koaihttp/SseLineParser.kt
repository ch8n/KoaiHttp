package io.koaihttp

/**
 * Pure, stateful SSE line-to-event framer following the WHATWG / OpenAI convention:
 * - Lines starting with `:` are keep-alive comments and are ignored.
 * - Multiple consecutive `data:` lines are joined with `\n`.
 * - A blank line flushes the buffered `data:` payload.
 * - `[DONE]` emits [SseFrame.Done].
 */
class SseLineParser {
    private val dataBuffer = StringBuilder()

    sealed interface SseFrame {
        data class Data(val payload: String) : SseFrame
        data object Done : SseFrame
    }

    /** Feed one line (without trailing LF/CRLF). Returns a frame only on event boundary. */
    fun feedLine(line: String): SseFrame? {
        return when {
            line.startsWith(":") -> null
            line.startsWith("data:") -> {
                val value = line.removePrefix("data:").let {
                    if (it.startsWith(" ")) it.substring(1) else it
                }
                if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                dataBuffer.append(value)
                null
            }
            line.isEmpty() -> flush()
            else -> null
        }
    }

    /** Flush any trailing event if the stream ended cleanly without a final blank line. */
    fun flush(): SseFrame? {
        if (dataBuffer.isEmpty()) return null
        val payload = dataBuffer.toString()
        dataBuffer.setLength(0)
        return if (payload == "[DONE]") SseFrame.Done else SseFrame.Data(payload)
    }
}
