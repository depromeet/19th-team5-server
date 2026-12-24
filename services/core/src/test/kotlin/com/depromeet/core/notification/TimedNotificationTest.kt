package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.schedule.NotificationScheduler
import com.depromeet.core.notification.repository.NotificationRepository
import com.depromeet.core.notification.service.NotificationScheduleService
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.service.InterviewLifecycleService
import com.depromeet.core.reservation.service.InterviewRoomService
import com.depromeet.core.reservation.service.ResultService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 설계: docs/design/notification.md 「시간 알림과 결과 도착」. 정책 NTF-02 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class TimedNotificationTest {
    @Autowired lateinit var repository: NotificationRepository

    @Autowired lateinit var scheduleService: NotificationScheduleService

    @Autowired lateinit var resultService: ResultService

    @Autowired lateinit var events: ApplicationEventPublisher

    @Autowired lateinit var roomService: InterviewRoomService

    @Autowired lateinit var lifecycleService: InterviewLifecycleService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    private val now: Instant = Instant.parse("2026-12-10T10:00:00Z")
    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @Test
    fun `예약 잠금은 시작 60분 전부터 10분 전 사이의 방에 만든다`() {
        val inside = listOf(minutes(60), minutes(10).plusSeconds(1)).map { roomWithInterviewee(it) }
        listOf(minutes(60).plusSeconds(1), minutes(10)).forEach { roomWithInterviewee(it) }

        create()

        assertThat(roomsOf("RESERVATION_LOCKED")).containsExactlyInAnyOrderElementsOf(inside)
    }

    @Test
    fun `대기실 안내는 시작 10분 전부터 시작 전까지의 방에 만든다`() {
        val inside = listOf(minutes(10), Duration.ofSeconds(1)).map { roomWithInterviewee(it) }
        listOf(minutes(10).plusSeconds(1), Duration.ZERO).forEach { roomWithInterviewee(it) }

        create()

        assertThat(roomsOf("WAITING_ROOM_SOON")).containsExactlyInAnyOrderElementsOf(inside)
    }

    @Test
    fun `서류 도착은 시작부터 20분 사이에 면접관에게만 만든다`() {
        val inside = listOf(Duration.ZERO, minutes(-20).plusSeconds(1)).map { room(it) }
        val outside = listOf(Duration.ofSeconds(1), minutes(-20)).map { room(it) }
        val interviewers =
            (inside + outside).associateWith { room ->
                reserve(room, member(), "INTERVIEWEE")
                member().also { reserve(room, it, "INTERVIEWER") }
            }

        create()

        assertThat(jdbc.queryForList("SELECT member_id FROM notification WHERE type = 'DOCUMENTS_ARRIVED'", Long::class.java))
            .containsExactlyInAnyOrderElementsOf(inside.map { interviewers.getValue(it) })
    }

    @Test
    fun `인원 검사 전인 방에는 예약 잠금을 만들지 않는다`() {
        val room = room(minutes(30), checked = false)
        reserve(room, member(), "INTERVIEWEE")

        create()

        assertThat(count()).isZero()
    }

    @ParameterizedTest
    @ValueSource(longs = [30, 5, 0])
    fun `어느 유형이든 취소한 예약과 노쇼와 탈퇴 회원과 취소된 방은 뺀다`(startsInMinutes: Long) {
        val room = room(minutes(startsInMinutes))
        reserve(room, member(), "INTERVIEWER", "CANCELED")
        reserve(room, member(), "INTERVIEWER", "NO_SHOW")
        reserve(room, member("WITHDRAWN"), "INTERVIEWER")
        val canceled = room(minutes(startsInMinutes))
        reserve(canceled, member(), "INTERVIEWER")
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", canceled)

        create()

        assertThat(count()).isZero()
    }

    @ParameterizedTest
    @CsvSource("30, RESERVATION_LOCKED", "5, WAITING_ROOM_SOON", "0, DOCUMENTS_ARRIVED")
    fun `출석한 면접관도 받는다`(
        startsInMinutes: Long,
        type: String,
    ) {
        val room = room(minutes(startsInMinutes))
        val member = member()
        reserve(room, member, "INTERVIEWER", "ATTENDED")

        create()

        assertThat(jdbc.queryForList("SELECT member_id FROM notification WHERE type = ?", Long::class.java, type))
            .containsExactly(member)
    }

    @ParameterizedTest
    @ValueSource(longs = [5, 0])
    fun `인원 검사 전인 방에는 대기실 안내와 서류 도착도 만들지 않는다`(startsInMinutes: Long) {
        val room = room(minutes(startsInMinutes), checked = false)
        reserve(room, member(), "INTERVIEWER")

        create()

        assertThat(count()).isZero()
    }

    @Test
    fun `다시 돌아도 늘지 않는다`() {
        roomWithInterviewee(minutes(5))

        assertThat(create()).isEqualTo(1)
        assertThat(create()).isZero()
        assertThat(count()).isEqualTo(1)
    }

    @Test
    fun `한 유형이 실패해도 다른 유형은 만든다`() {
        roomWithInterviewee(minutes(30))
        val soon = roomWithInterviewee(minutes(5))
        jdbc.execute(
            "CREATE FUNCTION fail_locked() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''blocked''; END'",
        )
        jdbc.execute(
            "CREATE TRIGGER fail_locked BEFORE INSERT ON notification FOR EACH ROW " +
                "WHEN (NEW.type = 'RESERVATION_LOCKED') EXECUTE FUNCTION fail_locked()",
        )
        try {
            create()
        } finally {
            jdbc.execute("DROP TRIGGER fail_locked ON notification")
            jdbc.execute("DROP FUNCTION fail_locked()")
        }

        assertThat(roomsOf("WAITING_ROOM_SOON")).containsExactly(soon)
    }

    @ParameterizedTest
    @CsvSource("30, RESERVATION_LOCKED", "5, WAITING_ROOM_SOON")
    fun `운영자 취소가 커밋되는 중이면 기다렸다가 만들지 않는다`(
        startsInMinutes: Long,
        type: String,
    ) {
        val room = room(minutes(startsInMinutes), base = Instant.now())
        reserve(room, member(), "INTERVIEWEE")
        val admin = member()

        createWhileUncommitted { roomService.cancel(admin, room, "점검") }

        assertThat(roomsOf(type)).isEmpty()
    }

    @Test
    fun `진행 중 취소가 커밋되는 중이면 서류 도착을 만들지 않는다`() {
        val room = room(minutes(-1), base = Instant.now())
        reserve(room, member(), "INTERVIEWER")

        createWhileUncommitted { lifecycleService.cancel(room, Instant.now()) }

        assertThat(roomsOf("DOCUMENTS_ARRIVED")).isEmpty()
    }

    @Test
    fun `이탈 처리가 커밋되는 중이면 노쇼가 된 면접관에게 서류 도착을 만들지 않는다`() {
        val room = room(minutes(-1), base = Instant.now())
        val interviewer = member()
        reserve(room, interviewer, "INTERVIEWER", "ATTENDED")

        createWhileUncommitted { lifecycleService.reportDropout(room, interviewer, Instant.now()) }

        assertThat(roomsOf("DOCUMENTS_ARRIVED")).isEmpty()
    }

    /** [cancel]을 바깥 트랜잭션에 합류시켜 커밋하지 않은 채로 두고 알림을 만든다 */
    private fun createWhileUncommitted(cancel: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val scheduled =
                TransactionTemplate(transactionManager).execute {
                    cancel()
                    val future = executor.submit { scheduleService.createTimed() }
                    awaitLockWait()
                    future
                }!!
            scheduled.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `보관 기간 30일이 지난 알림만 지운다`() {
        val kept = notificationAged(Duration.ofDays(30).minusSeconds(1))
        notificationAged(Duration.ofDays(30))
        notificationAged(Duration.ofDays(31))

        assertThat(service().deleteExpired()).isEqualTo(2)

        assertThat(jdbc.queryForList("SELECT id FROM notification", Long::class.java)).containsExactly(kept)
    }

    @Test
    fun `스케줄러는 시간 알림과 결과 알림을 함께 만든다`() {
        roomWithInterviewee(minutes(5))
        roomWithInterviewee(Duration.ofDays(-1))

        NotificationScheduler(service()).run()

        assertThat(jdbc.queryForList("SELECT type FROM notification", String::class.java))
            .containsExactlyInAnyOrder("WAITING_ROOM_SOON", "RESULT_ARRIVED")
    }

    @Test
    fun `목록에 보이는 알림은 삭제 뒤에도 보인다`() {
        val kept = notificationAged(Duration.ofDays(30).minusSeconds(1))
        notificationAged(Duration.ofDays(30))

        service().deleteExpired()

        val cutoff = now - NotificationService.RETENTION
        val visible =
            jdbc.queryForList("SELECT member_id FROM notification", Long::class.java).flatMap { repository.findRecent(it!!, cutoff) }
        assertThat(visible.map { it.notification.id }).containsExactly(kept)
    }

    private fun notificationAged(age: Duration): Long {
        val room = room(minutes(-60))
        val member = member()
        reserve(room, member, "INTERVIEWEE")
        return jdbc.queryForObject(
            "INSERT INTO notification (member_id, type, room_id, reservation_id, created_at) " +
                "SELECT member_id, 'WAITING_ROOM_SOON', room_id, id, ? FROM reservation WHERE room_id = ? RETURNING id",
            Long::class.java,
            Timestamp.from(now.minus(age)),
            room,
        )!!
    }

    private fun service() =
        NotificationScheduleService(repository, resultService, Clock.fixed(now, ZoneOffset.UTC), events, transactionManager)

    private fun create(): Int =
        NotificationScheduleService(repository, resultService, Clock.fixed(now, ZoneOffset.UTC), events, transactionManager).createTimed()

    private fun minutes(value: Long): Duration = Duration.ofMinutes(value)

    private fun count(): Long = jdbc.queryForObject("SELECT count(*) FROM notification", Long::class.java)!!

    private fun roomsOf(type: String): List<Long?> =
        jdbc.queryForList("SELECT room_id FROM notification WHERE type = ?", Long::class.java, type)

    private fun awaitLockWait() {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Long::class.java)!! == 0L) {
            check(System.nanoTime() < deadline) { "잠금 대기가 생기지 않았다" }
            Thread.sleep(20)
        }
    }

    private fun roomWithInterviewee(startsIn: Duration): Long = room(startsIn).also { reserve(it, member(), "INTERVIEWEE") }

    private fun room(
        startsIn: Duration,
        checked: Boolean = true,
        base: Instant = now,
    ): Long {
        val startsAt = Timestamp.from(base.plus(startsIn))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
                "capacity_checked_at, created_at, updated_at) " +
                "VALUES ('알림 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, " +
                "CASE WHEN ? THEN now() END, now(), now()) RETURNING id",
            Long::class.java,
            startsAt,
            startsAt,
            checked,
        )!!
    }

    private fun member(status: String = "ACTIVE"): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, now(), now()) RETURNING id",
            Long::class.java,
            "t${sequence++}@example.com",
            status,
        )!!

    private fun reserve(
        room: Long,
        member: Long,
        role: String,
        status: String = "RESERVED",
    ) {
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, CASE WHEN ? = 'CANCELED' THEN 'MEMBER' END, now(), now())",
            room,
            member,
            role,
            status,
            status,
        )
    }
}
