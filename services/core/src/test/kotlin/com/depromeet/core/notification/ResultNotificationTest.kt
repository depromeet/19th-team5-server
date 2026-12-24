package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.notification.repository.NotificationRepository
import com.depromeet.core.notification.service.NotificationScheduleService
import com.depromeet.core.reservation.service.InterviewLifecycleService
import com.depromeet.core.reservation.service.ResultService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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

/** 설계: docs/design/notification.md 「시간 알림과 결과 도착」. 공개 판정은 EVL-03 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ResultNotificationTest {
    @Autowired lateinit var repository: NotificationRepository

    @Autowired lateinit var resultService: ResultService

    @Autowired lateinit var events: ApplicationEventPublisher

    @Autowired lateinit var lifecycleService: InterviewLifecycleService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    // 한국 시각 19시. 당일 24시는 15:00Z다
    private val now: Instant = Instant.parse("2026-12-10T10:00:00Z")
    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @Test
    fun `면접관 전원이 내면 바로 면접자에게 만든다`() {
        val room = room(hoursAgo(2))
        val member = member()
        val interviewee = reserve(room, member, "INTERVIEWEE")
        repeat(2) { evaluate(reserve(room, member(), "INTERVIEWER"), interviewee) }

        assertThat(create()).isEqualTo(1)

        assertThat(recipients()).containsExactly(member)
    }

    @Test
    fun `일부만 냈으면 당일 24시에 만든다`() {
        val room = room(hoursAgo(2))
        val interviewee = reserve(room, member(), "INTERVIEWEE")
        evaluate(reserve(room, member(), "INTERVIEWER"), interviewee)
        reserve(room, member(), "INTERVIEWER")

        assertThat(create()).isZero()
        assertThat(create(at = Instant.parse("2026-12-10T15:00:00Z"))).isEqualTo(1)
    }

    @Test
    fun `평가표가 한 장도 없어도 당일 24시 뒤에는 만든다`() {
        val room = room(Duration.ofDays(1))
        reserve(room, member(), "INTERVIEWEE")
        reserve(room, member(), "INTERVIEWER")

        assertThat(create()).isEqualTo(1)
    }

    @Test
    fun `시작하고 3일이 지난 방은 만들지 않는다`() {
        val inside = room(Duration.ofDays(3).minusSeconds(1))
        val outside = room(Duration.ofDays(3))
        val member = member()
        reserve(inside, member, "INTERVIEWEE")
        reserve(outside, member(), "INTERVIEWEE")

        create()

        assertThat(recipients()).containsExactly(member)
    }

    @Test
    fun `취소된 방과 노쇼와 탈퇴 회원과 면접관에게는 만들지 않는다`() {
        val room = room(Duration.ofDays(1))
        reserve(room, member(), "INTERVIEWEE", "NO_SHOW")
        reserve(room, member("WITHDRAWN"), "INTERVIEWEE")
        reserve(room, member(), "INTERVIEWER")
        val canceled = room(Duration.ofDays(1))
        reserve(canceled, member(), "INTERVIEWEE")
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", canceled)

        assertThat(create()).isZero()
    }

    @Test
    fun `판정 뒤 노쇼가 된 예약에는 넣지 않는다`() {
        val room = room(Duration.ofDays(1))
        val interviewee = reserve(room, member(), "INTERVIEWEE", "NO_SHOW")

        val inserted = TransactionTemplate(transactionManager).execute { repository.insertResultArrived(interviewee, now) }

        assertThat(inserted).isEmpty()
    }

    @Test
    fun `판정 뒤 방이 취소됐거나 회원이 탈퇴했으면 넣지 않는다`() {
        val canceled = room(Duration.ofDays(1))
        val inCanceled = reserve(canceled, member(), "INTERVIEWEE")
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", canceled)
        val withdrawn = reserve(room(Duration.ofDays(1)), member("WITHDRAWN"), "INTERVIEWEE")

        val inserted =
            TransactionTemplate(transactionManager).execute {
                repository.insertResultArrived(inCanceled, now) + repository.insertResultArrived(withdrawn, now)
            }

        assertThat(inserted).isEmpty()
    }

    @Test
    fun `이탈 처리가 커밋되는 중이면 기다렸다가 노쇼가 된 예약에 넣지 않는다`() {
        val room = room(hoursAgo(2))
        val member = member()
        val interviewee = reserve(room, member, "INTERVIEWEE")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val inserted =
                TransactionTemplate(transactionManager).execute {
                    lifecycleService.reportDropout(room, member, now)
                    val future =
                        executor.submit<List<Long>> {
                            TransactionTemplate(transactionManager).execute { repository.insertResultArrived(interviewee, now) }
                        }
                    awaitLockWait()
                    future
                }!!
            assertThat(inserted.get(10, TimeUnit.SECONDS)).isEmpty()
        } finally {
            executor.shutdownNow()
        }
    }

    private fun awaitLockWait() {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Long::class.java)!! == 0L) {
            check(System.nanoTime() < deadline) { "잠금 대기가 생기지 않았다" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `한 방이 실패해도 다른 방은 만든다`() {
        val failing = room(Duration.ofDays(1))
        reserve(failing, member(), "INTERVIEWEE")
        val other = room(Duration.ofDays(1))
        val member = member()
        reserve(other, member, "INTERVIEWEE")
        jdbc.execute(
            "CREATE FUNCTION fail_room() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''blocked''; END'",
        )
        jdbc.execute(
            "CREATE TRIGGER fail_room BEFORE INSERT ON notification FOR EACH ROW " +
                "WHEN (NEW.room_id = $failing) EXECUTE FUNCTION fail_room()",
        )
        try {
            assertThat(create()).isEqualTo(1)
        } finally {
            jdbc.execute("DROP TRIGGER fail_room ON notification")
            jdbc.execute("DROP FUNCTION fail_room()")
        }

        assertThat(recipients()).containsExactly(member)
    }

    @Test
    fun `다시 돌아도 늘지 않는다`() {
        val room = room(Duration.ofDays(1))
        reserve(room, member(), "INTERVIEWEE")

        assertThat(create()).isEqualTo(1)
        assertThat(create()).isZero()
    }

    private fun create(at: Instant = now): Int =
        NotificationScheduleService(repository, resultService, Clock.fixed(at, ZoneOffset.UTC), events, transactionManager).createResults()

    private fun recipients(): List<Long?> =
        jdbc.queryForList("SELECT member_id FROM notification WHERE type = 'RESULT_ARRIVED'", Long::class.java)

    private fun hoursAgo(hours: Long): Duration = Duration.ofHours(hours)

    private fun room(startedAgo: Duration): Long {
        val startsAt = Timestamp.from(now.minus(startedAgo))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('알림 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            startsAt,
            startsAt,
        )!!
    }

    private fun member(status: String = "ACTIVE"): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, now(), now()) RETURNING id",
            Long::class.java,
            "r${sequence++}@example.com",
            status,
        )!!

    private fun reserve(
        room: Long,
        member: Long,
        role: String,
        status: String = "ATTENDED",
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, now(), now()) RETURNING id",
            Long::class.java,
            room,
            member,
            role,
            status,
        )!!

    private fun evaluate(
        interviewer: Long,
        interviewee: Long,
    ) {
        jdbc.update(
            "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, created_at) VALUES (?, ?, now())",
            interviewer,
            interviewee,
        )
    }
}
