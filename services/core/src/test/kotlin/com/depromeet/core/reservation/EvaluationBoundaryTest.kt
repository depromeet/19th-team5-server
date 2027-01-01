package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.EvaluationInput
import com.depromeet.core.reservation.service.EvaluationService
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
 * 시각을 고정해 제출 구간의 경계를 정확히 본다. 설계: docs/design/evaluation.md 「제출 시간」.
 * 낼 수 있는 시간은 `endsAt <= now <= endsAt + 5분`이다. DB는 마이크로초까지만 저장하므로 1마이크로초로 경계를 가른다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class EvaluationBoundaryTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var evaluationRepository: EvaluationRepository

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private var interviewerId = 0L
    private var room = 0L
    private var target = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        interviewerId = insertMember("interviewer@example.com")
        val intervieweeId = insertMember("interviewee@example.com")
        room = insertRoom(START)
        insertReservation(room, interviewerId, "INTERVIEWER")
        target = insertReservation(room, intervieweeId, "INTERVIEWEE")
    }

    @Test
    fun `면접이 끝나기 1마이크로초 전에는 낼 수 없고 끝나는 정각부터 낼 수 있다`() {
        assertThatThrownBy { submitAt(ENDS.minus(MICRO)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.EVALUATION_CLOSED) }
        assertThat(evaluationCount()).isZero()

        assertThatCode { submitAt(ENDS) }.doesNotThrowAnyException()
        assertThat(evaluationCount()).isEqualTo(1)
    }

    @Test
    fun `마감 정각까지 낼 수 있고 1마이크로초 뒤부터 낼 수 없다`() {
        assertThatCode { submitAt(DEADLINE) }.doesNotThrowAnyException()
        assertThat(evaluationCount()).isEqualTo(1)

        // 같은 방에서 다시 내려는 시도가 아니라 새 면접자로 확인한다
        val late = insertReservation(room, insertMember("late@example.com"), "INTERVIEWEE")
        assertThatThrownBy { submitAt(DEADLINE.plus(MICRO), late) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.EVALUATION_CLOSED) }
        assertThat(evaluationCount()).isEqualTo(1)
    }

    @Test
    fun `시간 검사를 통과한 제출은 권한 검사가 늦은 시각을 읽어도 통과한다`() {
        // 서비스는 마감 정각에 구간을 확인했고, 권한 판단은 같은 시각을 받아야 한다. 판단이 자기 시계(마감 1시간 뒤)를 읽으면 403이 된다
        assertThatCode { submitAt(DEADLINE, authorizationNow = DEADLINE.plus(Duration.ofHours(1))) }.doesNotThrowAnyException()
        assertThat(evaluationCount()).isEqualTo(1)
    }

    @Test
    fun `마감 뒤에는 다음 날이어도 낼 수 없다`() {
        assertThatThrownBy { submitAt(DEADLINE.plus(Duration.ofDays(1))) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.EVALUATION_CLOSED) }
    }

    @Test
    fun `현황의 마감은 면접 당일 23시 59분 59초(KST)다`() {
        assertThat(serviceAt(ENDS).status(interviewerId, MEMBER, room).deadline).isEqualTo(DEADLINE)
    }

    private fun submitAt(
        now: Instant,
        intervieweeReservation: Long = target,
        authorizationNow: Instant = now,
    ) = serviceAt(now, authorizationNow).submit(
        interviewerId,
        MEMBER,
        room,
        EvaluationInput(
            intervieweeReservation,
            listOf(EvaluationKeyword.SPECIFIC_EXAMPLE),
            listOf(EvaluationKeyword.LACKS_EVIDENCE),
            null,
        ),
    )

    private fun serviceAt(
        now: Instant,
        authorizationNow: Instant = now,
    ): EvaluationService {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return EvaluationService(
            evaluationRepository,
            reservationRepository,
            roomRepository,
            memberService,
            AuthorizationService(Clock.fixed(authorizationNow, ZoneOffset.UTC)),
            clock,
            transactionManager,
        )
    }

    private fun evaluationCount(): Int = jdbc.queryForObject("SELECT count(*) FROM evaluation", Int::class.java)!!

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
        val ENDS: Instant = START.plus(Duration.ofMinutes(50))

        // 면접 당일 23:59:59 KST (START는 20:00 KST)
        val DEADLINE: Instant = Instant.parse("2026-12-10T14:59:59Z")
        val MICRO: Duration = Duration.ofNanos(1000)
    }
}
