package com.depromeet.core.notification

import com.depromeet.core.notification.web.StreamConnection
import com.depromeet.core.notification.web.StreamSignal
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** 읽지 않는 연결에 보낼 것이 쌓이지 않는지 본다 */
class StreamConnectionTest {
    private val connection = StreamConnection(SseEmitter())

    @Test
    fun `보내는 중에 온 신호는 종류별로 하나로 묶고 보내는 쪽을 더 만들지 않는다`() {
        assertThat(connection.request(StreamSignal.NOTIFICATION)).isTrue()
        assertThat(connection.take()).isEqualTo(StreamSignal.NOTIFICATION)

        repeat(100) { assertThat(connection.request(StreamSignal.NOTIFICATION)).isFalse() }
        assertThat(connection.request(StreamSignal.HEARTBEAT)).isFalse()

        assertThat(connection.take()).isEqualTo(StreamSignal.NOTIFICATION)
        assertThat(connection.take()).isEqualTo(StreamSignal.HEARTBEAT)
        assertThat(connection.take()).isNull()
    }

    @Test
    fun `다 보낸 뒤에 온 신호는 다시 보내는 쪽을 만든다`() {
        connection.request(StreamSignal.HEARTBEAT)
        connection.take()
        connection.take()

        assertThat(connection.request(StreamSignal.NOTIFICATION)).isTrue()
    }
}
