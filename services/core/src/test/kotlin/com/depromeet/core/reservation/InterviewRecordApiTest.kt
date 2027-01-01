package com.depromeet.core.reservation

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
import java.util.UUID

/** 설계: docs/design/interview-record.md. `GET /api/v1/members/me/interview-records` */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class InterviewRecordApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var token: String
    private var me = 0L
    private var other = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE asked_question, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        token = signup("me@example.com")
        me = memberId("me@example.com")
        other = insertMember("other@example.com")
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.get(URL).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `기록이 없으면 빈 배열이다`() {
        records().andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `출석한 예약만 최신순으로 주고 취소·노쇼·3개월 이전은 뺀다`() {
        val older = insertRoom("인성면접 A룸", daysAgo = 10)
        val newer = insertRoom("인성면접 B룸", daysAgo = 2)
        val old = insertRoom("옛날 방", daysAgo = 120)
        val noShow = insertRoom("노쇼 방", daysAgo = 5)
        insertReservation(older, me, "INTERVIEWEE", "ATTENDED")
        insertReservation(newer, me, "INTERVIEWER", "ATTENDED")
        insertReservation(old, me, "INTERVIEWEE", "ATTENDED")
        insertReservation(noShow, me, "INTERVIEWEE", "NO_SHOW")

        records().andExpect {
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].roomTitle") { value("인성면접 B룸") }
            jsonPath("$.items[0].role") { value("INTERVIEWER") }
            jsonPath("$.items[1].roomTitle") { value("인성면접 A룸") }
            jsonPath("$.items[1].role") { value("INTERVIEWEE") }
        }
        mockMvc.get("$URL?months=6") { bearer() }.andExpect { jsonPath("$.items.length()") { value(3) } }
    }

    @Test
    fun `면접자 기록은 받은 키워드와 질문 수를 준다`() {
        val room = insertRoom("인성면접 A룸", daysAgo = 2)
        val mine = insertReservation(room, me, "INTERVIEWEE", "ATTENDED")
        val i1 = insertReservation(room, other, "INTERVIEWER", "ATTENDED")
        evaluate(i1, mine, "SPECIFIC_EXAMPLE", "CLEAR_DELIVERY", "LACKS_EVIDENCE")
        repeat(3) { askedQuestion(i1, mine) }

        records().andExpect {
            jsonPath("$.items[0].reservationId") { value(mine.toInt()) }
            jsonPath("$.items[0].questionCount") { value(3) }
            jsonPath("$.items[0].resultOpen") { value(true) }
            jsonPath("$.items[0].keywords.length()") { value(3) }
            jsonPath("$.items[0].keywords[0].code") { value("SPECIFIC_EXAMPLE") }
            jsonPath("$.items[0].keywords[0].label") { value("구체적인 사례") }
            jsonPath("$.items[0].keywords[0].type") { value("GOOD") }
            jsonPath("$.items[0].keywords[2].code") { value("LACKS_EVIDENCE") }
            jsonPath("$.items[0].keywords[2].type") { value("IMPROVEMENT") }
        }
    }

    @Test
    fun `키워드는 많이 받은 순서로 최대 3개이고 NONE은 뺀다`() {
        val room = insertRoom("인성면접 A룸", daysAgo = 2)
        val mine = insertReservation(room, me, "INTERVIEWEE", "ATTENDED")
        val i1 = insertReservation(room, other, "INTERVIEWER", "ATTENDED")
        val i2 = insertReservation(room, insertMember("i2@example.com"), "INTERVIEWER", "ATTENDED")
        evaluate(i1, mine, "LOGICAL_ANSWER", "CLEAR_DELIVERY", "JOB_UNDERSTANDING", "CONFIDENT_ATTITUDE", "NONE")
        evaluate(i2, mine, "CLEAR_DELIVERY", "NONE")

        records().andExpect {
            jsonPath("$.items[0].keywords.length()") { value(3) }
            jsonPath("$.items[0].keywords[0].code") { value("CLEAR_DELIVERY") }
            jsonPath("$.items[0].keywords[1].code") { value("LOGICAL_ANSWER") }
            jsonPath("$.items[0].keywords[2].code") { value("CONFIDENT_ATTITUDE") }
        }
    }

    @Test
    fun `면접관 기록은 내가 낸 키워드와 질문 수를 준다`() {
        val room = insertRoom("인성면접 A룸", daysAgo = 2)
        val mine = insertReservation(room, me, "INTERVIEWER", "ATTENDED")
        val target = insertReservation(room, other, "INTERVIEWEE", "ATTENDED")
        evaluate(mine, target, "LOGICAL_ANSWER", "CLEAR_DELIVERY")
        repeat(4) { askedQuestion(mine, target) }

        records().andExpect {
            jsonPath("$.items[0].role") { value("INTERVIEWER") }
            jsonPath("$.items[0].questionCount") { value(4) }
            jsonPath("$.items[0].resultOpen") { value(true) }
            jsonPath("$.items[0].keywords[0].code") { value("LOGICAL_ANSWER") }
            jsonPath("$.items[0].keywords[1].code") { value("CLEAR_DELIVERY") }
        }
    }

    @Test
    fun `결과가 아직 안 열렸으면 면접자 기록의 키워드는 비어 있다`() {
        val room = insertRoom("방금 끝난 방", daysAgo = 0)
        val mine = insertReservation(room, me, "INTERVIEWEE", "ATTENDED")
        val i1 = insertReservation(room, other, "INTERVIEWER", "ATTENDED")
        insertReservation(room, insertMember("i2@example.com"), "INTERVIEWER", "ATTENDED")
        evaluate(i1, mine, "SPECIFIC_EXAMPLE") // 면접관 한 명만 냈다

        records().andExpect {
            jsonPath("$.items[0].resultOpen") { value(false) }
            jsonPath("$.items[0].keywords.length()") { value(0) }
        }
    }

    @Test
    fun `다른 회원의 기록은 섞이지 않는다`() {
        val room = insertRoom("인성면접 A룸", daysAgo = 2)
        insertReservation(room, other, "INTERVIEWEE", "ATTENDED")

        records().andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    @Test
    fun `months가 범위 밖이면 400이다`() {
        listOf("0", "13", "abc").forEach { months ->
            mockMvc.get("$URL?months=$months") { bearer() }.andExpect { status { isBadRequest() } }
        }
    }

    private fun records(): ResultActionsDsl = mockMvc.get(URL) { bearer() }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.bearer() {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun evaluate(
        interviewer: Long,
        interviewee: Long,
        vararg keywords: String,
    ) {
        val id =
            jdbc.queryForObject(
                "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, comment, created_at) " +
                    "VALUES (?, ?, NULL, now()) RETURNING id",
                Long::class.java,
                interviewer,
                interviewee,
            )!!
        keywords.forEach { jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, ?)", id, it) }
    }

    private fun askedQuestion(
        interviewer: Long,
        interviewee: Long,
    ) {
        jdbc.update(
            "INSERT INTO asked_question (interviewer_reservation_id, interviewee_reservation_id, text, asked_at, request_id, created_at) " +
                "VALUES (?, ?, '질문', now(), ?, now())",
            interviewer,
            interviewee,
            UUID.randomUUID(),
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

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
            email.substringBefore('@'),
        )!!

    private fun insertRoom(
        title: String,
        daysAgo: Long,
    ): Long {
        val startsAt = if (daysAgo == 0L) Instant.now().minus(Duration.ofMinutes(30)) else Instant.now().minus(Duration.ofDays(daysAgo))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES (?, 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            title,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(2))),
        )!!
    }

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, NULL, now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
            status,
        )!!

    private companion object {
        const val URL = "/api/v1/members/me/interview-records"
    }
}
