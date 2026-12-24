package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate

/** V4 제약을 DB에 직접 넣어 확인한다. 설계: docs/design/reservation.md 「테스트 · 스키마」 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ReservationSchemaTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    private var memberId = 0L
    private var roomId = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        memberId =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                    "VALUES ('user@example.com', '{bcrypt}hash', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
                Long::class.java,
            )!!
        roomId = insertRoom()
    }

    @Test
    fun `자리는 1~2만 된다`() {
        assertThatThrownBy { insertRoom(interviewee = 0) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertRoom(interviewee = 3) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertRoom(interviewer = 0) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertRoom(interviewer = 3) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode {
            insertRoom(interviewee = 1, interviewer = 2)
            insertRoom(interviewee = 2, interviewer = 1)
        }.doesNotThrowAnyException()
    }

    @Test
    fun `공개 시각은 시작보다 앞이어야 한다`() {
        assertThatThrownBy { insertRoom(opensOffsetSeconds = 0) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertRoom(opensOffsetSeconds = 1) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { insertRoom(opensOffsetSeconds = -1) }.doesNotThrowAnyException()
    }

    @Test
    fun `모르는 방 종류는 저장되지 않는다`() {
        assertThatThrownBy { insertRoom(type = "TECH") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `같은 방에서 한 회원의 취소되지 않은 예약은 하나다`() {
        reserve("RESERVED")

        assertThatThrownBy { reserve("RESERVED") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("ATTENDED") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("NO_SHOW") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `취소한 예약이 있어도 다시 예약할 수 있고 취소 예약은 여러 개 남는다`() {
        reserve("CANCELED")
        reserve("CANCELED")

        assertThatCode { reserve("RESERVED") }.doesNotThrowAnyException()
    }

    @Test
    fun `다른 방과 다른 회원은 막지 않는다`() {
        reserve("RESERVED")
        val otherMember =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                    "VALUES ('o@example.com', '{bcrypt}hash', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
                Long::class.java,
            )!!

        assertThatCode {
            reserve("RESERVED", room = insertRoom())
            reserve("RESERVED", member = otherMember)
        }.doesNotThrowAnyException()
    }

    @Test
    fun `취소 사유는 취소된 예약에만 있다`() {
        assertThatThrownBy { reserve("CANCELED", reason = null) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("RESERVED", reason = "ROOM_CANCELED") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { reserve("CANCELED", reason = "ROOM_CANCELED") }.doesNotThrowAnyException()
    }

    @Test
    fun `취소 사유는 MEMBER와 ROOM_CANCELED 두 값뿐이다`() {
        assertThatThrownBy { reserve("CANCELED", reason = "NO_SHOW") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("CANCELED", reason = "") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode {
            reserve("CANCELED", reason = "MEMBER")
            reserve("CANCELED", reason = "ROOM_CANCELED")
        }.doesNotThrowAnyException()
    }

    @Test
    fun `보상 시각은 면접관 예약 행에만 들어간다`() {
        assertThatThrownBy { reserve("RESERVED", role = "INTERVIEWEE", rewarded = true) }
            .isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { reserve("RESERVED", role = "INTERVIEWER", rewarded = true) }.doesNotThrowAnyException()
    }

    @Test
    fun `한 예약의 환불 내역은 한 번만 들어간다`() {
        reserve("CANCELED")

        fun refund() =
            jdbc.update(
                "INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at) " +
                    "SELECT member_id, 'REFUND', 1, id, now() FROM reservation",
            )
        refund()

        assertThatThrownBy { refund() }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `모르는 역할과 상태는 저장되지 않는다`() {
        assertThatThrownBy { reserve("RESERVED", role = "OBSERVER") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("WAITING") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `없는 방과 없는 회원의 예약은 저장되지 않는다`() {
        assertThatThrownBy { reserve("RESERVED", room = roomId + 100) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { reserve("RESERVED", member = memberId + 100) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    /** [opensOffsetSeconds]는 공개 시각이 시작 시각보다 얼마나 뒤인지다. 음수가 앞이다 */
    private fun insertRoom(
        type: String = "PERSONALITY",
        interviewee: Int = 2,
        interviewer: Int = 2,
        opensOffsetSeconds: Int = -86_400,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('방', ?, now() + interval '3 days', now() + interval '3 days' + (? * interval '1 second'), ?, ?, now(), now()) " +
                "RETURNING id",
            Long::class.java,
            type,
            opensOffsetSeconds,
            interviewee,
            interviewer,
        )!!

    private fun reserve(
        status: String,
        room: Long = roomId,
        member: Long = memberId,
        role: String = "INTERVIEWEE",
        reason: String? = if (status == "CANCELED") "ROOM_CANCELED" else null,
        rewarded: Boolean = false,
    ) = jdbc.update(
        "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, rewarded_at, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END, now(), now())",
        room,
        member,
        role,
        status,
        reason,
        rewarded,
    )
}
