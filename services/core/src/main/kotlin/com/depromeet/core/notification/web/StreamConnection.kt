package com.depromeet.core.notification.web

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.EnumSet

enum class StreamSignal { NOTIFICATION, HEARTBEAT }

/**
 * 연결 하나와 아직 보내지 않은 신호. 연결마다 보내는 스레드는 하나뿐이고, 보내는 동안 온 같은 신호는 하나로 묶는다.
 * 신호에는 내용이 없어 묶어도 잃는 것이 없다. 읽지 않는 연결에 보낼 것이 쌓이지 않는다
 */
class StreamConnection(
    val emitter: SseEmitter,
) {
    private val pending = EnumSet.noneOf(StreamSignal::class.java)
    private var sending = false

    /** 보낼 신호를 적는다. true면 부른 쪽이 [take]가 null을 줄 때까지 보내야 한다 */
    @Synchronized
    fun request(signal: StreamSignal): Boolean {
        pending.add(signal)
        if (sending) return false
        sending = true
        return true
    }

    @Synchronized
    fun take(): StreamSignal? {
        val next = pending.firstOrNull()
        if (next == null) sending = false else pending.remove(next)
        return next
    }
}
