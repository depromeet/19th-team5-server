package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.repository.AskedQuestionRepository
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.InterviewerLikeRepository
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
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 시각을 고정해 결과 공개 경계를 정확히 본다. 설계: docs/design/evaluation.md 「결과 봉투」.
 * 유효한 면접관 전원이 평가표를 냈으면 바로 열리고(정책 EVL-03), 아니면 면접 당일 24시(다음 날 00:00 KST) 정각부터 열린다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ResultBoundaryTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var evaluationRepository: EvaluationRepository

    @Autowired lateinit var askedQuestionRepository: AskedQuestionRepository

    @Autowired lateinit var likeRepository: InterviewerLikeRepository

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private var intervieweeId = 0L
    private var reservation = 0L
    private var room = 0L
    private var interviewer1 = 0L
    private var interviewer2 = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        intervieweeId = insertMember("me@example.com")
        room = insertRoom(START)
        reservation = insertReservation(room, intervieweeId, "INTERVIEWEE")
        interviewer1 = insertReservation(room, insertMember("i1@example.com"), "INTERVIEWER")
        interviewer2 = insertReservation(room, insertMember("i2@example.com"), "INTERVIEWER")
    }

    @Test
    fun `면접관 전원이 평가표를 내면 마감 전이어도 바로 열린다`() {
        submit(interviewer1)
        submit(interviewer2)

        assertThatCode { resultAt(ENDS) }.doesNotThrowAnyException()
        assertThatCode { resultAt(DEADLINE) }.doesNotThrowAnyException()
    }

    @Test
    fun `일부만 냈으면 마감 정각과 마감 직후에도 닫혀 있고 24시 정각부터 열린다`() {
        submit(interviewer1)

        assertThatThrownBy { resultAt(ENDS) }.isInstanceOf(BusinessException::class.java)
        assertThatThrownBy { resultAt(DEADLINE) }.isInstanceOf(BusinessException::class.java)
        assertThatThrownBy { resultAt(DEADLINE.plus(MICRO)) }.isInstanceOf(BusinessException::class.java)
        assertThatThrownBy { resultAt(MIDNIGHT.minus(MICRO)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.RESULT_NOT_READY) }
        assertThatCode { resultAt(MIDNIGHT) }.doesNotThrowAnyException()
    }

    @Test
    fun `평가표가 하나도 없어도 24시 정각부터 열린다`() {
        assertThatThrownBy { resultAt(MIDNIGHT.minus(MICRO)) }.isInstanceOf(BusinessException::class.java)
        assertThatCode { resultAt(MIDNIGHT) }.doesNotThrowAnyException()
    }

    @Test
    fun `취소하거나 노쇼한 면접관은 기다리지 않는다`() {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", interviewer2)
        submit(interviewer1)

        assertThatCode { resultAt(ENDS) }.doesNotThrowAnyException()

        jdbc.update("UPDATE reservation SET status = 'RESERVED', cancel_reason = NULL WHERE id = ?", interviewer2)
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE id = ?", interviewer2)

        assertThatCode { resultAt(ENDS) }.doesNotThrowAnyException()
    }

    @Test
    fun `자정을 걸쳐 마감이 늦춰진 방은 마감 정각에는 아직 닫혀 있고 그 뒤부터 열린다`() {
        // 시작 23:09:59.500 KST → 종료 23:59:59.500. 마감은 종료의 다음 정각 초인 00:00:00이고 공개 시각과 같다
        val lateStart = Instant.parse("2026-12-10T14:09:59.500Z")
        val lateRoom = insertRoom(lateStart)
        val lateReservation = insertReservation(lateRoom, intervieweeId, "INTERVIEWEE")
        insertReservation(lateRoom, insertMember("late@example.com"), "INTERVIEWER")
        val midnight = Instant.parse("2026-12-10T15:00:00Z")

        assertThatThrownBy {
            serviceAt(
                midnight,
            ).result(intervieweeId, MEMBER, lateReservation)
        }.isInstanceOf(BusinessException::class.java)
        assertThatCode { serviceAt(midnight.plus(MICRO)).result(intervieweeId, MEMBER, lateReservation) }.doesNotThrowAnyException()
    }

    @Test
    fun `공개 시각이 지나면 며칠이 지나도 볼 수 있다`() {
        assertThatCode { resultAt(MIDNIGHT.plus(Duration.ofDays(30))) }.doesNotThrowAnyException()
    }

    @Test
    fun `방을 읽은 뒤에 저장된 조기 종료도 결과에 반영한다`() {
        submit(interviewer1)
        submit(interviewer2)
        val finishedAt = START.plus(Duration.ofMinutes(32))
        // 권한 검사는 방을 읽은 뒤, 평가를 읽기 전에 시각을 확인한다. 그 사이에 종료 통지가 저장되는 상황을 만든다
        val finishDuringRead =
            object : Clock() {
                override fun getZone() = ZoneOffset.UTC

                override fun withZone(zone: ZoneId) = this

                override fun instant(): Instant {
                    jdbc.update("UPDATE interview_room SET finished_at = ? WHERE id = ?", Timestamp.from(finishedAt), room)
                    return ENDS
                }
            }

        val result = serviceAt(ENDS, AuthorizationService(finishDuringRead)).result(intervieweeId, MEMBER, reservation)

        assertThat(result.endedAt).isEqualTo(finishedAt)
        assertThat(result.durationMinutes).isEqualTo(12)
    }

    private fun submit(interviewer: Long) {
        jdbc.update(
            "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, created_at) VALUES (?, ?, now())",
            interviewer,
            reservation,
        )
    }

    private fun resultAt(now: Instant) = serviceAt(now).result(intervieweeId, MEMBER, reservation)

    private fun serviceAt(
        now: Instant,
        authorizationService: AuthorizationService = AuthorizationService(Clock.fixed(now, ZoneOffset.UTC)),
    ): ResultService {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return ResultService(
            reservationRepository,
            roomRepository,
            evaluationRepository,
            askedQuestionRepository,
            likeRepository,
            memberService,
            ParticipationService(reservationRepository, clock),
            authorizationService,
            clock,
            transactionManager,
        )
    }

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
            email.substringBefore('@'),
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

        // 면접 당일 24시 = 다음 날 00:00 KST
        val MIDNIGHT: Instant = Instant.parse("2026-12-10T15:00:00Z")
        val MICRO: Duration = Duration.ofNanos(1000)
    }
}
