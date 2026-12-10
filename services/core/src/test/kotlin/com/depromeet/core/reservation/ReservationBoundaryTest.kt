package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.ReservationService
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
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 시각을 고정해 마감 경계를 정확히 본다. 설계: docs/design/reservation.md 「예약과 면접권」 정한 것 1.
 * 경계 시각은 뒤 상태에 넣는다. 시작 1시간 전 정각부터 새 예약과 취소는 409다. DB는 마이크로초까지만 저장하므로 1마이크로초로 경계를 가른다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ReservationBoundaryTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var memberRepository: MemberRepository

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var experienceService: ExperienceService

    @Autowired lateinit var coverLetterService: CoverLetterService

    @Autowired lateinit var portfolioService: PortfolioService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private var memberId = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE reservation, interview_room, experience, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        memberId =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                    "VALUES ('user@example.com', '{bcrypt}h', 'MEMBER', 'ACTIVE', '노을', 1, 'UNDER_1Y', now(), now()) RETURNING id",
                Long::class.java,
            )!!
    }

    @Test
    fun `시작 1시간 전 정각에는 예약할 수 없고 1마이크로초 전에는 된다`() {
        val start = START
        val atBoundary = insertRoom(start)

        assertThatThrownBy { serviceAt(start.minus(LOCK)).create(memberId, atBoundary, ReservationRole.INTERVIEWER) }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.RESERVATION_LOCKED)
        assertThatCode { serviceAt(start.minus(LOCK).minus(MICRO)).create(memberId, atBoundary, ReservationRole.INTERVIEWER) }
            .doesNotThrowAnyException()
    }

    @Test
    fun `시작 1시간 전 정각에는 취소할 수 없고 1마이크로초 전에는 된다`() {
        val room = insertRoom(START)
        val atBoundary = insertReservation(room)
        val justBefore = insertReservation(insertRoom(START))

        assertThatThrownBy { serviceAt(START.minus(LOCK)).cancel(memberId, atBoundary) }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.RESERVATION_LOCKED)
        assertThat(statusOf(atBoundary)).isEqualTo("RESERVED")

        serviceAt(START.minus(LOCK).minus(MICRO)).cancel(memberId, justBefore)
        assertThat(statusOf(justBefore)).isEqualTo("CANCELED")
    }

    @Test
    fun `공개 시각 정각부터 예약할 수 있다`() {
        val opensAt = START.minus(Duration.ofDays(1))
        val room = insertRoom(START, opensAt = opensAt)

        assertThatThrownBy { serviceAt(opensAt.minus(MICRO)).create(memberId, room, ReservationRole.INTERVIEWER) }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.NOT_FOUND)
        assertThatCode { serviceAt(opensAt).create(memberId, room, ReservationRole.INTERVIEWER) }.doesNotThrowAnyException()
    }

    @Test
    fun `예약 취소는 시작한 방과 시작 이후의 예약 상태를 거절한다`() {
        val id = insertReservation(insertRoom(START))

        assertThatThrownBy { serviceAt(START.plus(Duration.ofMinutes(5))).cancel(memberId, id) }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode")
            .isEqualTo(ErrorCode.RESERVATION_LOCKED)
    }

    @Test
    fun `ATTENDED와 NO_SHOW 예약은 취소할 수 없다`() {
        val attended = insertReservation(insertRoom(START), status = "ATTENDED")
        val noShow = insertReservation(insertRoom(START.plus(Duration.ofHours(2))), status = "NO_SHOW")

        for (id in listOf(attended, noShow)) {
            assertThatThrownBy { serviceAt(START.minus(Duration.ofDays(1))).cancel(memberId, id) }
                .extracting("errorCode")
                .isEqualTo(ErrorCode.RESERVATION_LOCKED)
        }
    }

    private fun serviceAt(now: Instant) =
        ReservationService(
            reservationRepository,
            roomRepository,
            memberRepository,
            memberService,
            experienceService,
            coverLetterService,
            portfolioService,
            Clock.fixed(now, ZoneOffset.UTC),
            transactionManager,
        )

    private fun insertRoom(
        startsAt: Instant,
        opensAt: Instant = startsAt.minus(Duration.ofDays(2)),
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(opensAt),
        )!!

    private fun insertReservation(
        roomId: Long,
        status: String = "RESERVED",
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, 'INTERVIEWER', ?, now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            status,
        )!!

    private fun statusOf(id: Long): String = jdbc.queryForObject("SELECT status FROM reservation WHERE id = $id", String::class.java)!!

    private companion object {
        val START: Instant = Instant.parse("2026-12-10T11:00:00Z")
        val LOCK: Duration = Duration.ofHours(1)
        val MICRO: Duration = Duration.ofNanos(1000)
    }
}
