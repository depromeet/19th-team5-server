package com.depromeet.core.notification

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 실제 서버의 SSE 응답을 줄 단위로 읽는다. 연결이 끝나면 [CLOSED]가 들어온다 */
class SseClient(
    port: Int,
    token: String?,
) : AutoCloseable {
    private val lines = LinkedBlockingQueue<String>()
    private val response: HttpResponse<java.io.InputStream>

    init {
        val request =
            HttpRequest
                .newBuilder(URI("http://localhost:$port/api/v1/notifications/stream"))
                .apply { token?.let { header("Authorization", "Bearer $it") } }
                .build()
        response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        Thread.ofVirtual().start {
            runCatching { response.body().bufferedReader().forEachLine { lines.put(it) } }
            lines.put(CLOSED)
        }
    }

    val status: Int get() = response.statusCode()

    /** [line]이 올 때까지 기다린다. [seconds] 안에 안 오면 false */
    fun awaits(
        line: String,
        seconds: Double = 5.0,
    ): Boolean {
        val deadline = System.nanoTime() + (seconds * 1_000_000_000).toLong()
        while (true) {
            val next = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return false
            if (next == line) return true
            if (next == CLOSED) {
                lines.put(CLOSED)
                return false
            }
        }
    }

    /** 연결이 끝날 때까지 받은 본문. 오류 응답을 읽는 데 쓴다 */
    fun body(): String = generateSequence { lines.poll(5, TimeUnit.SECONDS)?.takeIf { it != CLOSED } }.joinToString("\n")

    override fun close() {
        response.body().close()
    }

    companion object {
        const val CLOSED = "<closed>"
        const val NOTIFICATION = "event:notification"

        private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    }
}
