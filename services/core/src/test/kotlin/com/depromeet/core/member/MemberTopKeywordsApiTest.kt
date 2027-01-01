package com.depromeet.core.member

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.signupBody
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/** 설계: docs/design/evaluation.md 「내가 받은 키워드」. `GET /api/v1/members/me`의 `topKeywords` */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberTopKeywordsApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var token: String
    private var room = 0L
    private var myReservation = 0L
    private var interviewer = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        token = signup("me@example.com")
        room = insertRoom()
        myReservation = insertReservation(room, memberId("me@example.com"), "INTERVIEWEE")
        interviewer = insertReservation(room, insertMember("i@example.com"), "INTERVIEWER")
    }

    @Test
    fun `받은 키워드가 없으면 빈 배열이다`() {
        me().andExpect {
            status { isOk() }
            jsonPath("$.topKeywords.length()") { value(0) }
        }
    }

    @Test
    fun `받은 횟수가 많은 순서로 코드와 라벨과 횟수를 준다`() {
        evaluate(myReservation, "SPECIFIC_EXAMPLE", "LACKS_EVIDENCE")
        evaluate(myReservation, "SPECIFIC_EXAMPLE", "TOO_FAST")
        evaluate(myReservation, "SPECIFIC_EXAMPLE")

        me().andExpect {
            jsonPath("$.topKeywords.length()") { value(3) }
            jsonPath("$.topKeywords[0].code") { value("SPECIFIC_EXAMPLE") }
            jsonPath("$.topKeywords[0].label") { value("구체적인 사례") }
            jsonPath("$.topKeywords[0].type") { value("GOOD") }
            jsonPath("$.topKeywords[0].count") { value(3) }
            jsonPath("$.topKeywords[1].code") { value("LACKS_EVIDENCE") }
            jsonPath("$.topKeywords[1].type") { value("IMPROVEMENT") }
            jsonPath("$.topKeywords[1].count") { value(1) }
        }
    }

    @Test
    fun `최대 5개만 주고 5위 경계의 동률은 좋았던 점 먼저 목록 순서로 자른다`() {
        // 모두 1번씩 받았다: 좋았던 점 5개 + 개선점 3개 → 좋았던 점 5개만 남는다
        evaluate(
            myReservation,
            "SPECIFIC_EXAMPLE", "LOGICAL_ANSWER", "CLEAR_DELIVERY", "CONFIDENT_ATTITUDE", "JOB_UNDERSTANDING",
            "TOO_LONG", "LACKS_EVIDENCE", "TOO_FAST",
        )
        // 개선점 하나를 더 받으면 2번 받은 키워드가 맨 앞이다
        evaluate(myReservation, "TOO_FAST")

        me().andExpect {
            jsonPath("$.topKeywords.length()") { value(5) }
            jsonPath("$.topKeywords[0].code") { value("TOO_FAST") }
            jsonPath("$.topKeywords[0].count") { value(2) }
            jsonPath("$.topKeywords[1].code") { value("SPECIFIC_EXAMPLE") }
            jsonPath("$.topKeywords[4].code") { value("CONFIDENT_ATTITUDE") }
        }
    }

    @Test
    fun `NONE과 취소된 예약의 평가는 세지 않는다`() {
        evaluate(myReservation, "NONE")
        val canceled = insertReservation(room, memberId("me@example.com"), "INTERVIEWEE", "CANCELED")
        evaluate(canceled, "LOGICAL_ANSWER")

        me().andExpect { jsonPath("$.topKeywords.length()") { value(0) } }
    }

    @Test
    fun `다른 회원이 받은 키워드는 섞이지 않는다`() {
        val other = insertReservation(room, insertMember("o@example.com"), "INTERVIEWEE")
        evaluate(other, "CLEAR_DELIVERY")
        evaluate(myReservation, "JOB_UNDERSTANDING")

        me().andExpect {
            jsonPath("$.topKeywords.length()") { value(1) }
            jsonPath("$.topKeywords[0].code") { value("JOB_UNDERSTANDING") }
        }
    }

    @Test
    fun `면접관으로 참여한 예약은 키워드를 받지 않는다`() {
        val token2 = signup("i2@example.com")
        mockMvc.get("/api/v1/members/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token2") }.andExpect {
            jsonPath("$.topKeywords.length()") { value(0) }
        }
    }

    private fun me(): ResultActionsDsl = mockMvc.get("/api/v1/members/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }

    /** [target] 면접자 예약에 면접관이 평가표 한 장을 낸다. 같은 쌍은 한 장뿐이라 면접관 예약을 새로 만든다 */
    private fun evaluate(
        target: Long,
        vararg keywords: String,
    ) {
        val from = insertReservation(room, insertMember("e${System.nanoTime()}@example.com"), "INTERVIEWER")
        val id =
            jdbc.queryForObject(
                "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, comment, created_at) " +
                    "VALUES (?, ?, NULL, now()) RETURNING id",
                Long::class.java,
                from,
                target,
            )!!
        keywords.forEach { jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, ?)", id, it) }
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

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
            email.substringBefore('@'),
        )!!

    private fun insertRoom(): Long {
        val startsAt = Instant.now().minus(Duration.ofDays(2))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(2))),
        )!!
    }

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String = "RESERVED",
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
            status,
            if (status == "CANCELED") "MEMBER" else null,
        )!!
}
