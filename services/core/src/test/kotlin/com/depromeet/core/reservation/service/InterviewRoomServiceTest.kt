package com.depromeet.core.reservation.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.RoomType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** 설계: docs/design/reservation.md. 시각은 지금 기준 상대값이다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class InterviewRoomServiceTest {
    @Autowired
    lateinit var service: InterviewRoomService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private var adminId = 0L
    private var memberId = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        adminId = insertMember("admin@example.com", "ADMIN")
        memberId = insertMember("user@example.com", "MEMBER")
    }

    private fun insertMember(
        email: String,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES ('$email', '{bcrypt}h', '$role', 'ACTIVE', now(), now()) RETURNING id",
            Long::class.java,
        )!!

    /** [days]일 뒤 한국 날짜의 20:00 고정 슬롯 */
    private fun inDays(days: Long): Instant =
        InterviewRoomPolicy
            .today(Instant.now())
            .plusDays(days)
            .atTime(20, 0)
            .atZone(InterviewRoomPolicy.ZONE)
            .toInstant()

    private fun insertRoom(
        startsAt: Instant,
        opensAt: Instant,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('직접 넣은 방', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            java.sql.Timestamp.from(startsAt),
            java.sql.Timestamp.from(opensAt),
        )!!

    private fun request(
        startsAt: Instant = inDays(3),
        opensAt: Instant? = null,
        title: String = "인성면접",
        intervieweeSeats: Int = 2,
        interviewerSeats: Int = 1,
    ) = NewRoom(title, RoomType.PERSONALITY, startsAt, opensAt, intervieweeSeats, interviewerSeats)

    private fun dateOf(instant: Instant): LocalDate = instant.atZone(InterviewRoomPolicy.ZONE).toLocalDate()

    private fun reserve(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String = "RESERVED",
    ) = jdbc.update(
        "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, now(), now())",
        roomId,
        memberId,
        role,
        status,
        if (status == "CANCELED") "ROOM_CANCELED" else null,
    )

    /** 이미 시작한 방은 서비스로 만들 수 없으니 직접 넣는다 */
    private fun insertStartedRoom(): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('시작한 방', 'PERSONALITY', now() - interval '10 minutes', now() - interval '1 day', 2, 2, now(), now()) RETURNING id",
            Long::class.java,
        )!!

    @Test
    fun `등록하면 기본 공개 시각이 정해지고 방이 OPEN이다`() {
        val startsAt = inDays(3)
        val view = service.create(adminId, request(startsAt))

        assertThat(view.room.opensAt).isEqualTo(InterviewRoomPolicy.defaultOpensAt(startsAt))
        assertThat(view.status).isEqualTo(RoomStatus.OPEN)
        assertThat(view.intervieweeSeatsLeft).isEqualTo(2)
        assertThat(view.interviewerSeatsLeft).isEqualTo(1)
    }

    @Test
    fun `기본 공개 시각은 시작 날 한국 시각 00시다`() {
        val startsAt = inDays(3)
        val view = service.create(adminId, request(startsAt))

        assertThat(
            view.room.opensAt,
        ).isEqualTo(
            startsAt
                .atZone(InterviewRoomPolicy.ZONE)
                .toLocalDate()
                .atStartOfDay(InterviewRoomPolicy.ZONE)
                .toInstant(),
        )
    }

    @Test
    fun `보낸 공개 시각은 그대로 쓴다 - 지난 시각도 된다`() {
        val opensAt = Instant.now().minus(Duration.ofDays(1))
        val view = service.create(adminId, request(opensAt = opensAt))

        assertThat(view.room.opensAt.toEpochMilli()).isEqualTo(opensAt.toEpochMilli())
    }

    @Test
    fun `틀린 입력은 INVALID_REQUEST이고 방이 만들어지지 않는다`() {
        val bad =
            listOf(
                request(title = "  "),
                request(title = "가".repeat(31)),
                request(intervieweeSeats = 0),
                request(interviewerSeats = 3),
                request(startsAt = Instant.now().minusSeconds(1)),
                request(startsAt = inDays(3).plusSeconds(60)),
                request(startsAt = inDays(3).plusSeconds(1800)),
                request(startsAt = inDays(3), opensAt = inDays(3)),
                request(startsAt = inDays(3), opensAt = inDays(4)),
            )
        for (r in bad) {
            assertThatThrownBy { service.create(adminId, r) }.extracting("errorCode").isEqualTo(ErrorCode.INVALID_REQUEST)
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM interview_room", Int::class.java)).isZero()
    }

    @Test
    fun `취소하면 CANCELED이고 다시 취소해도 처음 시각이 남는다`() {
        val id = service.create(adminId, request(opensAt = Instant.now().minusSeconds(60))).room.id!!

        service.cancel(adminId, id)
        val first = jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = $id", java.sql.Timestamp::class.java)
        service.cancel(adminId, id)
        val second = jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = $id", java.sql.Timestamp::class.java)

        assertThat(first).isNotNull().isEqualTo(second)
        assertThat(service.detail(memberId, id).status).isEqualTo(RoomStatus.CANCELED)
    }

    @Test
    fun `이미 시작한 방은 취소할 수 없다 409`() {
        val id = insertStartedRoom()

        assertThatThrownBy { service.cancel(adminId, id) }.extracting("errorCode").isEqualTo(ErrorCode.RESERVATION_LOCKED)
        assertThat(jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = $id", java.sql.Timestamp::class.java)).isNull()
    }

    @Test
    fun `없는 방 취소는 404`() {
        assertThatThrownBy { service.cancel(adminId, 999) }.extracting("errorCode").isEqualTo(ErrorCode.NOT_FOUND)
    }

    @Test
    fun `공개 전 방의 상세는 없는 방과 같은 404`() {
        val id = service.create(adminId, request(opensAt = inDays(1))).room.id!!

        assertThatThrownBy { service.detail(memberId, id) }.extracting("errorCode").isEqualTo(ErrorCode.NOT_FOUND)
        assertThatThrownBy { service.detail(memberId, 999) }.extracting("errorCode").isEqualTo(ErrorCode.NOT_FOUND)
    }

    @Test
    fun `상세는 남은 자리를 역할별로 보여 주고 노쇼도 자리를 차지한다 취소는 아니다`() {
        val id = service.create(adminId, request(opensAt = Instant.now().minusSeconds(60))).room.id!!
        reserve(id, memberId, "INTERVIEWEE")
        reserve(id, adminId, "INTERVIEWEE", "NO_SHOW")
        val other = insertMember("o@example.com", "MEMBER")
        reserve(id, other, "INTERVIEWER", "CANCELED")

        val view = service.detail(memberId, id)

        assertThat(view.intervieweeSeatsLeft).isZero()
        assertThat(view.interviewerSeatsLeft).isEqualTo(1)
    }

    @Test
    fun `탈퇴한 회원이 잡았던 자리는 다시 남는다`() {
        val id = service.create(adminId, request(opensAt = Instant.now().minusSeconds(60), intervieweeSeats = 1)).room.id!!
        reserve(id, memberId, "INTERVIEWEE")
        assertThat(service.detail(adminId, id).intervieweeSeatsLeft).isZero()

        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", memberId)

        assertThat(service.detail(adminId, id).intervieweeSeatsLeft).isEqualTo(1)
        assertThat(service.list(adminId, ReservationRole.INTERVIEWEE, dateOf(inDays(3))).map { it.room.id }).contains(id)
    }

    @Test
    fun `목록은 고른 역할에 자리가 남은 방만 준다`() {
        // 같은 한국 날짜 안의 고정 시각. 지금 시각에 따라 다음 날로 넘어가지 않는다
        val startsAt = dateOf(inDays(3)).atTime(10, 0).atZone(InterviewRoomPolicy.ZONE).toInstant()
        val full = service.create(adminId, request(startsAt, opensAt = Instant.now().minusSeconds(60), intervieweeSeats = 1)).room.id!!
        val open = service.create(adminId, request(startsAt.plusSeconds(3600), opensAt = Instant.now().minusSeconds(60))).room.id!!
        reserve(full, memberId, "INTERVIEWEE")

        val interviewee = service.list(memberId, ReservationRole.INTERVIEWEE, dateOf(startsAt)).map { it.room.id }
        val interviewer = service.list(memberId, ReservationRole.INTERVIEWER, dateOf(startsAt)).map { it.room.id }

        assertThat(interviewee).containsExactly(open)
        assertThat(interviewer).containsExactly(full, open)
    }

    @Test
    fun `날짜를 안 보내면 오늘 한국 날짜다`() {
        val soon = Instant.now().plus(Duration.ofHours(2))
        insertRoom(soon, Instant.now().minusSeconds(60))
        val farther = service.create(adminId, request(inDays(5), opensAt = Instant.now().minusSeconds(60))).room.id!!

        val todayBefore = InterviewRoomPolicy.today(Instant.now())
        val today = service.list(memberId, ReservationRole.INTERVIEWER, null).map { it.room.id }
        val todayAfter = InterviewRoomPolicy.today(Instant.now())

        // 호출 중에 한국 날짜가 바뀌었으면 기대값을 정할 수 없어서 건너뛴다
        assumeTrue(todayBefore == todayAfter)
        assertThat(today).doesNotContain(farther)
        // 2시간 뒤가 오늘이 아닐 수 있는 시각(자정 직전)에는 비어 있다
        assertThat(today.size).isEqualTo(if (dateOf(soon) == todayBefore) 1 else 0)
    }

    @Test
    fun `탈퇴한 회원의 토큰은 모든 API가 401`() {
        val id = service.create(adminId, request(opensAt = Instant.now().minusSeconds(60))).room.id!!
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", memberId)
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", adminId)

        for (call in listOf<() -> Unit>(
            { service.list(memberId, ReservationRole.INTERVIEWEE, null) },
            { service.detail(memberId, id) },
            { service.create(adminId, request()) },
            { service.cancel(adminId, id) },
        )) {
            assertThatThrownBy { call() }.extracting("errorCode").isEqualTo(ErrorCode.INVALID_TOKEN)
        }
    }
}
