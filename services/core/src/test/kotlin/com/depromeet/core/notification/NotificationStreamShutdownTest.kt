package com.depromeet.core.notification

import com.depromeet.core.CoreApplication
import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.jwt.AccessTokenIssuer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Duration

/** 앱을 실제로 닫아야 해서 테스트 컨텍스트를 쓰지 않고 따로 띄운다 */
class NotificationStreamShutdownTest {
    @Test
    fun `서버를 종료하면 연결을 닫고 기다리지 않는다`() {
        val context =
            SpringApplicationBuilder(CoreApplication::class.java, TestcontainersConfiguration::class.java)
                .run("--server.port=0", "--notification.stream.heartbeat=PT1H")
        context.use {
            val member =
                context.getBean(JdbcTemplate::class.java).queryForObject(
                    "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                        "VALUES ('shutdown@example.com', '{bcrypt}h', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
                    Long::class.java,
                )!!
            val token = context.getBean(AccessTokenIssuer::class.java).issue(member, listOf("MEMBER")).value
            val port = (context as WebServerApplicationContext).webServer!!.port
            // 끊기면 바로 다시 붙는 클라이언트. 종료 중에 붙은 연결도 서버가 닫아야 한다
            val streams = (1..5).map { SseClient(port, token) }
            streams.forEach { assertThat(it.awaits(":connected")).isTrue() }
            val reconnecting =
                streams.map { first ->
                    Thread.ofVirtual().start {
                        var stream: SseClient? = first
                        while (stream != null && stream.awaits(SseClient.CLOSED, seconds = 60.0)) {
                            stream = runCatching { SseClient(port, token) }.getOrNull()?.takeIf { it.status == 200 }
                        }
                    }
                }
            val started = System.nanoTime()

            context.close()

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10))
            reconnecting.forEach { assertThat(it.join(Duration.ofSeconds(10))).isTrue() }
        }
    }
}
