package com.depromeet.core.reservation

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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors

/** 설계: docs/design/service-review.md. 끝난 방에 출석한 예약 수가 참여 합계다. */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ServiceReviewApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var token: String
    private var me = 0L
    private var roomsMade = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE service_review, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        token = signup("me@example.com")
        me = jdbc.queryForObject("SELECT id FROM member WHERE email = 'me@example.com'", Long::class.java)!!
        roomsMade = 0
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc
            .post(PATH) {
                contentType = MediaType.APPLICATION_JSON
                content = """{"rating":5}"""
            }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `2회면 409다`() {
        attend(2)

        assertNotDue()
        assertThat(rows()).isEmpty()
    }

    @Test
    fun `3회면 201이고 구간 1로 저장한다`() {
        attend(3)

        submit("""{"rating":4,"comment":"매칭이 편했어요"}""").andExpect {
            status { isCreated() }
            content { string("") }
        }

        assertThat(rows()).containsExactly(Row(1, 4, "매칭이 편했어요"))
    }

    @Test
    fun `한 줄 평은 생략할 수 있다`() {
        attend(3)

        submit("""{"rating":5}""").andExpect { status { isCreated() } }

        assertThat(rows()).containsExactly(Row(1, 5, null))
    }

    @Test
    fun `같은 구간에 다시 내면 409다`() {
        attend(5)
        submit("""{"rating":5}""").andExpect { status { isCreated() } }

        assertNotDue()
        assertThat(rows()).hasSize(1)
    }

    @Test
    fun `다음 구간이 되면 다시 낼 수 있다`() {
        attend(3)
        submit("""{"rating":2}""").andExpect { status { isCreated() } }
        attend(3)

        submit("""{"rating":3}""").andExpect { status { isCreated() } }

        assertThat(rows()).containsExactly(Row(1, 2, null), Row(2, 3, null))
    }

    @Test
    fun `낸 적 없이 7회면 구간 2로 한 번만 받는다`() {
        attend(7)
        submit("""{"rating":5}""").andExpect { status { isCreated() } }

        assertNotDue()
        assertThat(rows()).containsExactly(Row(2, 5, null))
    }

    @Test
    fun `노쇼와 취소, 끝나지 않은 방은 세지 않는다`() {
        attend(2)
        reserve(Instant.now().minus(Duration.ofDays(10)), "INTERVIEWEE", "NO_SHOW")
        reserve(Instant.now().minus(Duration.ofDays(11)), "INTERVIEWEE", "CANCELED")
        reserve(Instant.now(), "INTERVIEWEE", "ATTENDED")

        assertNotDue()
    }

    @Test
    fun `별점이 없거나 범위 밖이면 400이다`() {
        attend(3)

        listOf("{}", """{"rating":null}""", """{"rating":0}""", """{"rating":6}""", """{"rating":4.5}""")
            .forEach { assertInvalid(it) }
    }

    @Test
    fun `한 줄 평이 100자를 넘거나 줄바꿈이 있으면 400이다`() {
        attend(3)

        assertInvalid("""{"rating":5,"comment":"${"가".repeat(101)}"}""")
        assertInvalid("""{"rating":5,"comment":"좋아요\n또 올게요"}""")
        assertInvalid("""{"rating":5,"comment":"좋아요\u2028또 올게요"}""")
        assertInvalid("""{"rating":5,"comment":"좋아요\u2029또 올게요"}""")
    }

    @Test
    fun `이모지 100자는 저장한다`() {
        attend(3)

        submit("""{"rating":5,"comment":"${"👨‍👩‍👧‍👦".repeat(100)}"}""").andExpect { status { isCreated() } }
    }

    @Test
    fun `공백뿐인 한 줄 평은 null로 저장한다`() {
        attend(3)

        submit("""{"rating":5,"comment":"   "}""").andExpect { status { isCreated() } }

        assertThat(rows()).containsExactly(Row(1, 5, null))
    }

    @Test
    fun `동시에 보내도 한 건만 저장한다`() {
        attend(3)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val statuses =
                (1..8)
                    .map { pool.submit<Int> { submit("""{"rating":5}""").andReturn().response.status } }
                    .map { it.get() }

            assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409, 409, 409, 409, 409)
        } finally {
            pool.shutdown()
        }

        assertThat(rows()).hasSize(1)
    }

    private fun assertInvalid(body: String) {
        submit(body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(rows()).isEmpty()
    }

    private data class Row(
        val milestone: Int,
        val rating: Int,
        val comment: String?,
    )

    private fun rows(): List<Row> =
        jdbc.query("SELECT milestone, rating, comment FROM service_review ORDER BY milestone") { rs, _ ->
            Row(rs.getInt("milestone"), rs.getInt("rating"), rs.getString("comment"))
        }

    private fun submit(body: String) =
        mockMvc.post(PATH) {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun assertNotDue() {
        submit("""{"rating":5}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SERVICE_REVIEW_NOT_DUE") }
        }
    }

    /** 서로 다른 날의 끝난 방에 출석한 예약을 [times]개 더 넣는다. 면접자와 면접관을 번갈아 넣는다 */
    private fun attend(times: Int) {
        repeat(times) {
            val role = if (roomsMade % 2 == 0) "INTERVIEWER" else "INTERVIEWEE"
            reserve(Instant.now().minus(Duration.ofDays(roomsMade + 20L)), role, "ATTENDED")
        }
    }

    private fun reserve(
        startsAt: Instant,
        role: String,
        status: String,
    ) {
        roomsMade++
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                Timestamp.from(startsAt),
                Timestamp.from(startsAt.minus(Duration.ofDays(2))),
            )!!
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, now(), now())",
            room,
            me,
            role,
            status,
            if (status == "CANCELED") "MEMBER" else null,
        )
    }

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

    private companion object {
        const val PATH = "/api/v1/service-reviews"
    }
}
