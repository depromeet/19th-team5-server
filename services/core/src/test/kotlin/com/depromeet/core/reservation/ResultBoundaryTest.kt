package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.ParticipationService
import com.depromeet.core.reservation.service.ResultService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 시각을 고정해 결과 공개 경계를 정확히 본다. 설계: docs/design/evaluation.md 「결과 봉투」.
 * 평가표가 하나라도 제출됐으면 바로 열리고(정책 EVL-03), 하나도 없으면 평가 마감 정각까지 닫혀 있다가 마감을 1마이크로초 넘긴 순간부터 열린다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ResultBoundaryTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var evaluationRepository: EvaluationRepository

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private var intervieweeId = 0L
    private var reservation = 0L
    private var room = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        intervieweeId = insertMember("me@example.com")
        room = insertRoom(START)
        reservation = insertReservation(room, intervieweeId, "INTERVIEWEE")
    }

    @Test
    fun `평가표가 제출되면 마감 전이어도 바로 열린다`() {
        val interviewer = insertReservation(room, insertMember("i@example.com"), "INTERVIEWER")
        jdbc.update(
            "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, created_at) VALUES (?, ?, now())",
            interviewer,
            reservation,
        )

        assertThatCode { resultAt(ENDS) }.doesNotThrowAnyException()
        assertThatCode { resultAt(DEADLINE) }.doesNotThrowAnyException()
    }

    @Test
    fun `평가표가 없으면 마감 정각에는 아직 닫혀 있다`() {
        assertThatThrownBy { resultAt(DEADLINE) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.RESULT_NOT_READY) }
    }

    @Test
    fun `평가표가 없어도 마감을 1마이크로초 넘긴 순간부터 열린다`() {
        assertThatCode { resultAt(DEADLINE.plus(MICRO)) }.doesNotThrowAnyException()
    }

    @Test
    fun `평가표가 없으면 면접이 끝나는 순간과 마감 직전에도 닫혀 있다`() {
        assertThatThrownBy { resultAt(ENDS) }.isInstanceOf(BusinessException::class.java)
        assertThatThrownBy { resultAt(DEADLINE.minus(MICRO)) }.isInstanceOf(BusinessException::class.java)
    }

    @Test
    fun `마감이 지나면 며칠이 지나도 볼 수 있다`() {
        assertThatCode { resultAt(DEADLINE.plus(Duration.ofDays(30))) }.doesNotThrowAnyException()
    }

    private fun resultAt(now: Instant) = serviceAt(now).result(intervieweeId, MEMBER, reservation)

    private fun serviceAt(now: Instant): ResultService {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return ResultService(
            reservationRepository,
            evaluationRepository,
            memberService,
            ParticipationService(reservationRepository, clock),
            AuthorizationService(clock),
            clock,
            transactionManager,
        )
    }

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', '노을', 1, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
        )!!

    private fun insertRoom(startsAt: Instant): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(2))),
        )!!

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'RESERVED', now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
        )!!

    private companion object {
        val MEMBER = setOf(MemberRole.MEMBER)
        val START: Instant = Instant.parse("2026-12-10T11:00:00Z")
        val ENDS: Instant = START.plus(Duration.ofMinutes(30))

        // 면접 당일 23:59:59 KST (START는 20:00 KST)
        val DEADLINE: Instant = Instant.parse("2026-12-10T14:59:59Z")
        val MICRO: Duration = Duration.ofNanos(1000)
    }
}
