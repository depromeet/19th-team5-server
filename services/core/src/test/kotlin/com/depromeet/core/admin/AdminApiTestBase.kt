package com.depromeet.core.admin

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.insertSignupTickets
import com.depromeet.core.signupBody
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 운영자 API 테스트가 함께 쓰는 준비와 요청 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
abstract class AdminApiTestBase {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    protected lateinit var admin: String
    protected val adminId: Long get() = longOf("SELECT id FROM member WHERE email = 'admin@example.com'")

    @BeforeEach
    fun setUpAdmin() {
        jdbc.execute("TRUNCATE audit_log, notice, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        signup("admin@example.com")
        jdbc.update("UPDATE member SET role = 'ADMIN', nickname = '운영', avatar_id = 1 WHERE email = 'admin@example.com'")
        // 역할은 토큰에 들어 있어서 바꾼 뒤 다시 로그인한다
        admin =
            tokenOf(
                mockMvc.post("/api/v1/auth/login") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"email":"admin@example.com","password":"abcd1234!"}"""
                },
            )
    }

    protected fun signup(email: String): String =
        tokenOf(
            mockMvc.post("/api/v1/auth/signup") {
                contentType = MediaType.APPLICATION_JSON
                content = mockMvc.signupBody(email)
            },
        )

    protected fun adminGet(
        path: String,
        token: String = admin,
    ): ResultActionsDsl = mockMvc.get("/api/v1/admin$path") { bearer(token) }

    protected fun adminPost(
        path: String,
        body: String,
        token: String = admin,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/admin$path") {
            bearer(token)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    protected fun ResultActionsDsl.isNoContent() = andExpect { status { isNoContent() } }

    protected fun ResultActionsDsl.isConflict(code: String = "ADMIN_ACTION_CONFLICT") =
        andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(code) }
        }

    protected fun ResultActionsDsl.isNotFound() = andExpect { status { isNotFound() } }

    protected fun ResultActionsDsl.isBadRequest() = andExpect { status { isBadRequest() } }

    protected fun nextPageTokenOf(result: ResultActionsDsl): String {
        val body = result.andReturn().response.contentAsString
        return Regex("\"nextPageToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    /** 가입 면접권 2장이 있는 회원 */
    protected fun member(
        nickname: String?,
        warningCount: Int = 0,
        restrictedUntil: Instant? = null,
    ): Long {
        val id =
            longOf(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, warning_count, restricted_until, " +
                    "created_at, updated_at) VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, ?, ?, ?, now(), now()) RETURNING id",
                "m${longOf("SELECT count(*) FROM member")}@example.com",
                nickname,
                if (nickname == null) null else 1,
                warningCount,
                restrictedUntil?.let(Timestamp::from),
            )
        jdbc.insertSignupTickets(id)
        return id
    }

    protected fun room(
        startsAt: Instant = Instant.now() + Duration.ofDays(1),
        opensAt: Instant = startsAt - Duration.ofDays(2),
        cancelReason: String? = null,
    ): Long =
        longOf(
            "INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
                "canceled_at, cancel_reason, created_at, updated_at) " +
                "VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, ?, ?, now(), now()) RETURNING id",
            Timestamp.from(startsAt),
            Timestamp.from(opensAt),
            cancelReason?.let { Timestamp.from(startsAt) },
            cancelReason,
        )

    /** 취소되지 않은 면접자 예약이면 면접권도 쓴다 */
    protected fun reserve(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String = "RESERVED",
        cancelReason: String? = null,
        droppedOut: Boolean = false,
    ): Long {
        val id =
            longOf(
                "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, " +
                    "attended_at, dropped_out_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END, CASE WHEN ? THEN now() END, now(), now()) RETURNING id",
                roomId,
                memberId,
                role,
                status,
                cancelReason,
                status == "ATTENDED" || droppedOut,
                droppedOut,
            )
        jdbc.insertReserveTicket(id)
        return id
    }

    protected fun chatMessage(
        senderId: Long,
        text: String,
        replyTargetId: Long? = null,
        age: Duration = Duration.ofMinutes(1),
    ): Long =
        longOf(
            "INSERT INTO lobby_chat_message (sender_member_id, text, reply_target_message_id, request_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?) RETURNING id",
            senderId,
            text,
            replyTargetId,
            UUID.randomUUID(),
            Timestamp.from(Instant.now() - age),
        )

    /** 면접권 잔액 */
    protected fun balanceOf(memberId: Long): Long = longOf("SELECT sum(amount) FROM ticket_transaction WHERE member_id = ?", memberId)

    protected fun warningCountOf(memberId: Long): Long = longOf("SELECT warning_count FROM member WHERE id = ?", memberId)

    protected fun auditCount(): Long = longOf("SELECT count(*) FROM audit_log")

    protected fun longOf(
        sql: String,
        vararg args: Any?,
    ): Long = jdbc.queryForObject(sql, Long::class.java, *args)!!

    protected fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun tokenOf(result: ResultActionsDsl): String {
        val body = result.andReturn().response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }
}
