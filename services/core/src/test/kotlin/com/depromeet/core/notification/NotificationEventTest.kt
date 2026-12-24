package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.notification.domain.RoomCancelReason
import com.depromeet.core.notification.service.NotificationCreated
import com.depromeet.core.notification.service.NotificationScheduleService
import com.depromeet.core.notification.service.NotificationService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/** 설계: docs/design/notification.md 「실시간 전달 (SSE)」. 커밋된 알림만 신호를 낸다 */
@Import(TestcontainersConfiguration::class, NotificationEventTest.Recorder::class)
@SpringBootTest
class NotificationEventTest {
    @TestConfiguration(proxyBeanMethods = false)
    class Recorder {
        val events = mutableListOf<NotificationCreated>()

        @TransactionalEventListener
        fun record(event: NotificationCreated) {
            events += event
        }
    }

    @Autowired lateinit var recorder: Recorder

    @Autowired lateinit var notificationService: NotificationService

    @Autowired lateinit var scheduleService: NotificationScheduleService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        recorder.events.clear()
    }

    @Test
    fun `방 취소가 커밋되면 알림을 만든 회원을 알린다`() {
        val room = room(Duration.ofMinutes(30))
        val members = listOf(member(), member())
        members.forEach { reserve(room, it) }

        transaction { notificationService.notifyRoomCanceled(room, RoomCancelReason.OPERATOR, Instant.now()) }

        assertThat(recorder.events.flatMap { it.memberIds }).containsExactlyInAnyOrderElementsOf(members)
    }

    @Test
    fun `롤백된 방 취소는 알리지 않는다`() {
        val room = room(Duration.ofMinutes(30))
        reserve(room, member())

        TransactionTemplate(transactionManager).executeWithoutResult {
            notificationService.notifyRoomCanceled(room, RoomCancelReason.OPERATOR, Instant.now())
            it.setRollbackOnly()
        }

        assertThat(recorder.events).isEmpty()
    }

    @Test
    fun `시간 알림과 결과 알림도 알리고 이미 만든 알림은 다시 알리지 않는다`() {
        val expected =
            listOf(Duration.ofMinutes(30), Duration.ofMinutes(5), Duration.ofMinutes(-1), Duration.ofDays(-1)).map { startsIn ->
                val room = room(startsIn)
                member().also { reserve(room, it, if (startsIn == Duration.ofMinutes(-1)) "INTERVIEWER" else "INTERVIEWEE") }
            }

        scheduleService.createTimed()
        scheduleService.createResults()

        assertThat(jdbc.queryForList("SELECT DISTINCT type FROM notification", String::class.java))
            .containsExactlyInAnyOrder("RESERVATION_LOCKED", "WAITING_ROOM_SOON", "DOCUMENTS_ARRIVED", "RESULT_ARRIVED")
        assertThat(recorder.events.flatMap { it.memberIds }).containsExactlyInAnyOrderElementsOf(expected)

        recorder.events.clear()
        scheduleService.createTimed()
        scheduleService.createResults()

        assertThat(recorder.events).isEmpty()
    }

    private fun transaction(block: () -> Unit) = TransactionTemplate(transactionManager).executeWithoutResult { block() }

    private fun room(startsIn: Duration): Long {
        val startsAt = Timestamp.from(Instant.now().plus(startsIn))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, capacity_checked_at, " +
                "created_at, updated_at) " +
                "VALUES ('알림 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, now(), now(), now()) RETURNING id",
            Long::class.java,
            startsAt,
            startsAt,
        )!!
    }

    private fun member(): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
            Long::class.java,
            "e${sequence++}@example.com",
        )!!

    private fun reserve(
        room: Long,
        member: Long,
        role: String = "INTERVIEWEE",
    ) {
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'RESERVED', now(), now())",
            room,
            member,
            role,
        )
    }
}
