package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.IntervieweeDocumentService
import com.depromeet.core.reservation.service.ParticipationService
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 시각을 고정해 열람 구간의 경계를 정확히 본다. 설계: docs/design/evaluation.md 「서류 열람」.
 * 볼 수 있는 시간은 `startsAt <= now <= startsAt + 55분`이다. 1마이크로초로 경계를 가른다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class IntervieweeDocumentBoundaryTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var experienceService: ExperienceService

    @Autowired lateinit var coverLetterService: CoverLetterService

    @Autowired lateinit var portfolioService: PortfolioService

    @Autowired lateinit var memberService: MemberService

    private var interviewerId = 0L
    private var room = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE portfolio, cover_letter, experience, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        interviewerId = insertMember("interviewer@example.com")
        val intervieweeId = insertMember("interviewee@example.com")
        room = insertRoom(START)
        insertReservation(room, interviewerId, "INTERVIEWER")
        insertReservation(room, intervieweeId, "INTERVIEWEE")
    }

    @Test
    fun `대기실 오픈(예약 시각) 1마이크로초 전에는 닫혀 있고 정각부터 열린다`() {
        assertThatThrownBy { listAt(OPENS.minus(MICRO)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.DOCUMENTS_NOT_OPEN) }

        assertThat(listAt(OPENS)).hasSize(1)
    }

    @Test
    fun `평가 마감 정각까지 열려 있고 1마이크로초 뒤부터 닫힌다`() {
        assertThat(listAt(DEADLINE)).hasSize(1)

        assertThatThrownBy { listAt(DEADLINE.plus(MICRO)) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.DOCUMENTS_NOT_OPEN) }
    }

    @Test
    fun `면접 중에도 열려 있다`() {
        assertThatCode { listAt(START.plus(Duration.ofMinutes(10))) }.doesNotThrowAnyException()
    }

    @Test
    fun `시간 검사를 통과한 요청은 권한 검사가 늦은 시각을 읽어도 409나 403이 아니라 통과한다`() {
        // 서비스는 마감 정각에 구간을 확인했고, 권한 판단은 같은 시각을 받아야 한다. 판단이 자기 시계(마감 1시간 뒤)를 읽으면 403이 된다
        assertThat(serviceAt(DEADLINE, authorizationNow = DEADLINE.plus(Duration.ofHours(1))).list(interviewerId, MEMBER, room)).hasSize(1)
    }

    private fun listAt(now: Instant) = serviceAt(now).list(interviewerId, MEMBER, room)

    private fun serviceAt(
        now: Instant,
        authorizationNow: Instant = now,
    ): IntervieweeDocumentService {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return IntervieweeDocumentService(
            reservationRepository,
            roomRepository,
            experienceService,
            coverLetterService,
            portfolioService,
            memberService,
            ParticipationService(reservationRepository, clock),
            AuthorizationService(Clock.fixed(authorizationNow, ZoneOffset.UTC)),
            clock,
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
        val OPENS: Instant = START

        // 면접 당일 23:59:59 KST (START는 20:00 KST)
        val DEADLINE: Instant = Instant.parse("2026-12-10T14:59:59Z")
        val MICRO: Duration = Duration.ofNanos(1000)
    }
}
