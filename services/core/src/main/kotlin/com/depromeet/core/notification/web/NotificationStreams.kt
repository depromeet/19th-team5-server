package com.depromeet.core.notification.web

import com.depromeet.core.notification.service.NotificationCreated
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * 회원별 SSE 연결 목록 (docs/design/notification.md 「실시간 전달 (SSE)」). core가 한 대라는 전제로 메모리에 둔다.
 * 전송과 닫기는 연결마다 가상 스레드에서 한다. 읽지 않는 연결이 알림을 만든 요청이나 스케줄러, 다른 연결을 붙잡지 않는다
 */
@Component
class NotificationStreams(
    private val clock: Clock,
    @Value("\${notification.stream.heartbeat:PT30S}") heartbeat: Duration,
) {
    private val connections = ConcurrentHashMap<Long, List<StreamConnection>>()

    @Volatile private var closing = false
    private val sender = Executors.newVirtualThreadPerTaskExecutor()
    private val timer =
        Executors.newSingleThreadScheduledExecutor(
            Thread
                .ofPlatform()
                .name("notification-heartbeat")
                .daemon()
                .factory(),
        )

    init {
        timer.scheduleWithFixedDelay(
            { connections.forEach { (memberId, list) -> list.forEach { send(memberId, it, StreamSignal.HEARTBEAT) } } },
            heartbeat.toMillis(),
            heartbeat.toMillis(),
            TimeUnit.MILLISECONDS,
        )
    }

    /** [expiresAt](액세스 토큰 만료 시각)에 닫히는 연결을 연다. 회원의 연결이 [MAX_PER_MEMBER]개를 넘으면 오래된 것을 닫는다 */
    fun open(
        memberId: Long,
        expiresAt: Instant,
    ): SseEmitter {
        val lifetime = Duration.between(clock.instant(), expiresAt).toMillis().coerceAtLeast(1)
        val emitter = SseEmitter(lifetime)
        // 완료하지 않으면 AsyncRequestTimeoutException이 되어 오류로 처리된다
        emitter.onTimeout { emitter.complete() }
        val connection = StreamConnection(emitter)
        emitter.onError { remove(memberId, connection) }
        emitter.onCompletion { remove(memberId, connection) }
        var evicted = emptyList<StreamConnection>()
        connections.compute(memberId) { _, current ->
            val next = current.orEmpty() + connection
            evicted = next.dropLast(MAX_PER_MEMBER)
            next.takeLast(MAX_PER_MEMBER)
        }
        // 밀려난 연결은 이미 목록에 없어 shutdown이 보지 못한다. 종료 확인보다 먼저 닫는다
        evicted.forEach(::close)
        // 목록에 넣은 뒤에 본다. shutdown이 목록을 읽는 시점과 어느 순서로 겹쳐도 한쪽이 닫는다
        if (closing) {
            remove(memberId, connection)
            emitter.complete()
            return emitter
        }
        // 첫 줄을 보내야 브라우저가 연결됐음을 바로 안다
        emitter.send(SseEmitter.event().comment("connected"))
        return emitter
    }

    /** 내용은 싣지 않는다. 받은 쪽이 목록을 다시 조회한다. 데이터가 비면 브라우저가 이벤트를 버려 빈 객체를 보낸다 */
    @TransactionalEventListener
    fun on(event: NotificationCreated) {
        event.memberIds.distinct().forEach { memberId ->
            connections[memberId]?.forEach { send(memberId, it, StreamSignal.NOTIFICATION) }
        }
    }

    /** 웹 서버가 진행 중인 요청을 기다리기 전에 닫는다. 열어 두면 종료가 그만큼 늘어진다 */
    @EventListener(ContextClosedEvent::class)
    fun shutdown() {
        closing = true
        timer.shutdownNow()
        connections.values.flatten().forEach(::close)
        sender.shutdown()
        sender.awaitTermination(SHUTDOWN_WAIT.toMillis(), TimeUnit.MILLISECONDS)
    }

    private fun send(
        memberId: Long,
        connection: StreamConnection,
        signal: StreamSignal,
    ) {
        if (!connection.request(signal)) return
        submit {
            // 끊긴 연결이다. 완료 처리는 서블릿 컨테이너가 하므로 목록에서만 뺀다
            runCatching {
                generateSequence { connection.take() }.forEach { connection.emitter.send(event(it)) }
            }.onFailure { remove(memberId, connection) }
        }
    }

    private fun event(signal: StreamSignal): SseEmitter.SseEventBuilder =
        when (signal) {
            StreamSignal.NOTIFICATION -> SseEmitter.event().name("notification").data("{}", MediaType.APPLICATION_JSON)
            StreamSignal.HEARTBEAT -> SseEmitter.event().comment("heartbeat")
        }

    /** 읽지 않는 연결이 부른 쪽을 붙잡지 않게 실행기에서 닫는다. 종료와 겹쳐 실행기가 닫혔으면 여기서 닫는다 */
    private fun close(connection: StreamConnection) {
        if (!submit { connection.emitter.complete() }) connection.emitter.complete()
    }

    /** 종료와 겹치면 실행기가 이미 닫혔을 수 있다. 그때는 false */
    private fun submit(task: () -> Unit): Boolean =
        try {
            sender.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }

    private fun remove(
        memberId: Long,
        connection: StreamConnection,
    ) {
        connections.computeIfPresent(memberId) { _, current -> (current - connection).ifEmpty { null } }
    }

    private companion object {
        const val MAX_PER_MEMBER = 5
        val SHUTDOWN_WAIT: Duration = Duration.ofSeconds(5)
    }
}
