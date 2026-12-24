package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** 설계: docs/design/notification.md 「API」. 정책 NTF-01. 알림 행은 SQL로 직접 넣는다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class NotificationApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var token: String
    private var me = 0L
    private var other = 0L
    private val startsAt: Instant = Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS)

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        token = signup("me@example.com")
        me = jdbc.queryForObject("SELECT id FROM member WHERE email = 'me@example.com'", Long::class.java)!!
        other = insertMember("other@example.com")
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.get(PATH).andExpect { status { isUnauthorized() } }
        mockMvc.put("$PATH/1/read").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `내 알림만 최신순으로 준다`() {
        val old = notification(me, age = Duration.ofHours(2), read = true)
        val new = notification(me, age = Duration.ofHours(1))
        notification(other)

        mockMvc.get(PATH) { bearer(token) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].notificationId") { value(new) }
            jsonPath("$.items[1].notificationId") { value(old) }
            jsonPath("$.unreadCount") { value(1) }
        }
    }

    @Test
    fun `항목에 방 제목과 시각과 취소 정보를 담는다`() {
        val id = notification(me)
        val roomId = longOf("SELECT room_id FROM notification WHERE id = $id")
        val reservationId = longOf("SELECT reservation_id FROM notification WHERE id = $id")

        mockMvc.get(PATH) { bearer(token) }.andExpect {
            jsonPath("$.items[0].type") { value("ROOM_CANCELED") }
            jsonPath("$.items[0].roomId") { value(roomId) }
            jsonPath("$.items[0].reservationId") { value(reservationId) }
            jsonPath("$.items[0].roomTitle") { value("저녁 인성 면접") }
            jsonPath("$.items[0].startsAt") { value(startsAt.toString()) }
            jsonPath("$.items[0].cancelReason") { value("UNDERSTAFFED") }
            jsonPath("$.items[0].ticketRefunded") { value(true) }
            jsonPath("$.items[0].read") { value(false) }
            jsonPath("$.items[0].createdAt") { exists() }
        }
    }

    @Test
    fun `알림이 없으면 빈 목록`() {
        mockMvc.get(PATH) { bearer(token) }.andExpect {
            status { isOk() }
            jsonPath("$.items") { isEmpty() }
            jsonPath("$.unreadCount") { value(0) }
        }
    }

    @Test
    fun `읽음 처리하면 204이고 다시 해도 204`() {
        val id = notification(me)

        mockMvc.put("$PATH/$id/read") { bearer(token) }.andExpect { status { isNoContent() } }
        val firstReadAt = readAt(id)
        mockMvc.put("$PATH/$id/read") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(firstReadAt).isNotNull()
        assertThat(readAt(id)).isEqualTo(firstReadAt)
        mockMvc.get(PATH) { bearer(token) }.andExpect {
            jsonPath("$.items[0].read") { value(true) }
            jsonPath("$.unreadCount") { value(0) }
        }
    }

    @Test
    fun `남의 알림과 없는 알림은 404`() {
        val others = notification(other)

        for (id in listOf(others, 999_999L)) {
            mockMvc.put("$PATH/$id/read") { bearer(token) }.andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("NOT_FOUND") }
            }
        }
        assertThat(readAt(others)).isNull()
    }

    @Test
    fun `30일이 지난 알림은 보이지 않는다`() {
        val expired = notification(me, age = Duration.ofDays(30).plusMinutes(1))

        mockMvc.get(PATH) { bearer(token) }.andExpect {
            jsonPath("$.items") { isEmpty() }
            jsonPath("$.unreadCount") { value(0) }
        }
        mockMvc.put("$PATH/$expired/read") { bearer(token) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `30일이 되기 전 알림은 보이고 읽을 수 있다`() {
        val id = notification(me, age = Duration.ofDays(30).minusMinutes(1))

        mockMvc.get(PATH) { bearer(token) }.andExpect { jsonPath("$.items[0].notificationId") { value(id) } }
        mockMvc.put("$PATH/$id/read") { bearer(token) }.andExpect { status { isNoContent() } }
    }

    @Test
    fun `탈퇴하면 내 알림만 지운다`() {
        notification(me)
        notification(other)

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(jdbc.queryForList("SELECT member_id FROM notification", Long::class.java)).containsExactly(other)
    }

    /** 방·예약을 새로 만들어 방 취소 알림 한 건을 넣는다 */
    private fun notification(
        memberId: Long,
        age: Duration = Duration.ZERO,
        read: Boolean = false,
    ): Long {
        val roomId =
            longOf(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
                    "canceled_at, cancel_reason, created_at, updated_at) " +
                    "VALUES ('저녁 인성 면접', 'PERSONALITY', ?, ?, 2, 2, now(), 'UNDERSTAFFED', now(), now()) RETURNING id",
                Timestamp.from(startsAt),
                Timestamp.from(startsAt.minus(Duration.ofDays(2))),
            )
        val reservationId =
            longOf(
                "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                    "VALUES (?, ?, 'INTERVIEWEE', 'CANCELED', 'ROOM_CANCELED', now(), now()) RETURNING id",
                roomId,
                memberId,
            )
        val createdAt = Timestamp.from(Instant.now().minus(age))
        return longOf(
            "INSERT INTO notification " +
                "(member_id, type, room_id, reservation_id, read_at, created_at) " +
                "VALUES (?, 'ROOM_CANCELED', ?, ?, ?, ?) RETURNING id",
            memberId,
            roomId,
            reservationId,
            createdAt.takeIf { read },
            createdAt,
        )
    }

    private fun longOf(
        sql: String,
        vararg args: Any?,
    ): Long = jdbc.queryForObject(sql, Long::class.java, *args)!!

    private fun readAt(id: Long): Timestamp? =
        jdbc.queryForObject("SELECT read_at FROM notification WHERE id = ?", Timestamp::class.java, id)

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email)
                }.andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun insertMember(email: String): Long =
        longOf(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
            email,
        )

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private companion object {
        const val PATH = "/api/v1/notifications"
    }
}
