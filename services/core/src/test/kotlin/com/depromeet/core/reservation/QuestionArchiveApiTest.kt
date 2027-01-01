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
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 설계: docs/design/question.md 「내 질문 보관함」.
 * 내가 면접관으로 쓴 질문을 방·면접자별로 묶어 최근 방부터 준다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class QuestionArchiveApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var token: String
    private var me = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE interview_question, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        token = signup("me@example.com")
        me = memberId("me@example.com")
    }

    @Test
    fun `방별로 묶어 최근 방부터 주고 면접자는 구분하지 않는다`() {
        val recent = insertRoom(daysAgo(10))
        val older = insertRoom(daysAgo(30))
        val recentMine = insertReservation(recent, me, "INTERVIEWER")
        val olderMine = insertReservation(older, me, "INTERVIEWER")
        val recentA = insertReservation(recent, insertMember("a@example.com", "수달"), "INTERVIEWEE")
        val recentB = insertReservation(recent, insertMember("b@example.com", "토끼"), "INTERVIEWEE")
        val olderA = insertReservation(older, insertMember("c@example.com", "고래"), "INTERVIEWEE")
        insertQuestion(recentMine, recentA, 0, "Q-a1", "의도 a1", "방향 a1")
        insertQuestion(recentMine, recentA, 1, "Q-a2", "의도 a2", null)
        insertQuestion(recentMine, recentB, 0, "Q-b1", "의도 b1", null)
        insertQuestion(olderMine, olderA, 0, "Q-c1", "의도 c1", null)

        mockMvc
            .get("/api/v1/members/me/questions") { bearer(token) }
            .andExpect {
                status { isOk() }
                jsonPath("$.groups.length()") { value(2) }
                jsonPath("$.groups[0].roomId") { value(recent) }
                jsonPath("$.groups[0].intervieweeLabel") { doesNotExist() }
                jsonPath("$.groups[0].intervieweeNickname") { doesNotExist() }
                jsonPath("$.groups[0].questions.length()") { value(3) }
                jsonPath("$.groups[0].questions[0].question") { value("Q-a1") }
                jsonPath("$.groups[0].questions[0].intent") { value("의도 a1") }
                jsonPath("$.groups[0].questions[0].answerGuide") { value("방향 a1") }
                jsonPath("$.groups[0].questions[1].question") { value("Q-a2") }
                jsonPath("$.groups[0].questions[1].answerGuide") { value(null) }
                jsonPath("$.groups[0].questions[2].question") { value("Q-b1") }
                jsonPath("$.groups[1].roomId") { value(older) }
                jsonPath("$.groups[1].questions.length()") { value(1) }
            }
    }

    @Test
    fun `면접자의 닉네임과 이메일과 회원 ID는 내리지 않는다`() {
        val room = insertRoom(daysAgo(1))
        val mine = insertReservation(room, me, "INTERVIEWER")
        val target = insertReservation(room, insertMember("a@example.com", "조용한 고래"), "INTERVIEWEE")
        insertQuestion(mine, target, 0, "질문", "의도", null)

        val body =
            mockMvc
                .get("/api/v1/members/me/questions") { bearer(token) }
                .andReturn()
                .response.contentAsString

        org.assertj.core.api.Assertions
            .assertThat(body)
            .doesNotContain("a@example.com", "memberId", "nickname", "조용한 고래")
    }

    @Test
    fun `기본은 3개월이고 months로 넓힐 수 있다`() {
        val old = insertRoom(daysAgo(120))
        val mine = insertReservation(old, me, "INTERVIEWER")
        val target = insertReservation(old, insertMember("a@example.com"), "INTERVIEWEE")
        insertQuestion(mine, target, 0, "오래된 질문", "의도", null)

        mockMvc.get("/api/v1/members/me/questions") { bearer(token) }.andExpect { jsonPath("$.groups.length()") { value(0) } }
        mockMvc.get("/api/v1/members/me/questions?months=3") { bearer(token) }.andExpect { jsonPath("$.groups.length()") { value(0) } }
        mockMvc.get("/api/v1/members/me/questions?months=5") { bearer(token) }.andExpect { jsonPath("$.groups.length()") { value(1) } }
    }

    @Test
    fun `months가 1~12가 아니면 400이다`() {
        listOf("0", "13", "-1").forEach { months ->
            mockMvc
                .get("/api/v1/members/me/questions?months=$months") { bearer(token) }
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("INVALID_REQUEST") }
                }
        }
    }

    @Test
    fun `아직 열리지 않은 방에서 미리 쓴 질문도 보인다`() {
        val future = insertRoom(Instant.now().plus(Duration.ofDays(5)))
        val mine = insertReservation(future, me, "INTERVIEWER")
        val target = insertReservation(future, insertMember("a@example.com"), "INTERVIEWEE")
        insertQuestion(mine, target, 0, "미리 쓴 질문", "의도", null)

        mockMvc
            .get("/api/v1/members/me/questions") { bearer(token) }
            .andExpect {
                jsonPath("$.groups.length()") { value(1) }
                jsonPath("$.groups[0].questions[0].question") { value("미리 쓴 질문") }
            }
    }

    @Test
    fun `다른 면접관이 쓴 질문은 섞이지 않는다`() {
        val room = insertRoom(daysAgo(2))
        val mine = insertReservation(room, me, "INTERVIEWER")
        val other = insertReservation(room, insertMember("other@example.com"), "INTERVIEWER")
        val target = insertReservation(room, insertMember("a@example.com"), "INTERVIEWEE")
        insertQuestion(mine, target, 0, "내 질문", "의도", null)
        insertQuestion(other, target, 0, "남의 질문", "의도", null)

        mockMvc
            .get("/api/v1/members/me/questions") { bearer(token) }
            .andExpect {
                jsonPath("$.groups.length()") { value(1) }
                jsonPath("$.groups[0].questions.length()") { value(1) }
                jsonPath("$.groups[0].questions[0].question") { value("내 질문") }
            }
    }

    @Test
    fun `면접자로 참가한 회원이나 질문이 없는 회원은 빈 배열이다`() {
        val room = insertRoom(daysAgo(2))
        insertReservation(room, me, "INTERVIEWEE")

        mockMvc
            .get("/api/v1/members/me/questions") { bearer(token) }
            .andExpect {
                status { isOk() }
                jsonPath("$.groups.length()") { value(0) }
            }
    }

    @Test
    fun `취소된 방, 취소한 내 예약, 취소·탈퇴한 면접자의 질문은 빠진다`() {
        val canceledRoom = insertRoom(daysAgo(2))
        val canceledRoomMine = insertReservation(canceledRoom, me, "INTERVIEWER")
        val canceledRoomTarget = insertReservation(canceledRoom, insertMember("a@example.com"), "INTERVIEWEE")
        insertQuestion(canceledRoomMine, canceledRoomTarget, 0, "취소된 방 질문", "의도", null)
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", canceledRoom)

        val canceledMineRoom = insertRoom(daysAgo(3))
        val canceledMine = insertReservation(canceledMineRoom, me, "INTERVIEWER")
        val canceledMineTarget = insertReservation(canceledMineRoom, insertMember("b@example.com"), "INTERVIEWEE")
        insertQuestion(canceledMine, canceledMineTarget, 0, "내가 취소한 예약 질문", "의도", null)
        cancel(canceledMine)

        val room = insertRoom(daysAgo(4))
        val mine = insertReservation(room, me, "INTERVIEWER")
        val canceledTarget = insertReservation(room, insertMember("c@example.com"), "INTERVIEWEE")
        val withdrawnMember = insertMember("d@example.com")
        val withdrawnTarget = insertReservation(room, withdrawnMember, "INTERVIEWEE")
        val keptTarget = insertReservation(room, insertMember("e@example.com", "남는 곰"), "INTERVIEWEE")
        insertQuestion(mine, canceledTarget, 0, "취소한 면접자 질문", "의도", null)
        insertQuestion(mine, withdrawnTarget, 0, "탈퇴한 면접자 질문", "의도", null)
        insertQuestion(mine, keptTarget, 0, "남는 질문", "의도", null)
        cancel(canceledTarget)
        jdbc.update(
            "UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL, nickname = NULL, avatar_id = NULL, " +
                "career_level = NULL WHERE id = ?",
            withdrawnMember,
        )

        // 취소·탈퇴한 면접자의 질문은 빠지고 남는 질문만 내려간다
        mockMvc
            .get("/api/v1/members/me/questions") { bearer(token) }
            .andExpect {
                jsonPath("$.groups.length()") { value(1) }
                jsonPath("$.groups[0].questions[0].question") { value("남는 질문") }
            }
    }

    @Test
    fun `토큰이 없으면 401이다`() {
        mockMvc.get("/api/v1/members/me/questions").andExpect { status { isUnauthorized() } }
    }

    private fun daysAgo(days: Long): Instant = Instant.now().minus(Duration.ofDays(days))

    private fun cancel(reservationId: Long) {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", reservationId)
    }

    private fun signup(email: String): String {
        val response =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email)
                }.andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(response)!!.groupValues[1]
    }

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun insertMember(
        email: String,
        nickname: String = email.substringBefore('@'),
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'Y1_TO_3', now(), now()) RETURNING id",
            Long::class.java,
            email,
            nickname,
        )!!

    private fun insertRoom(startsAt: Instant): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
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

    private fun insertQuestion(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        position: Int,
        question: String,
        intent: String,
        answerGuide: String?,
    ) {
        jdbc.update(
            "INSERT INTO interview_question (interviewer_reservation_id, interviewee_reservation_id, position, question, intent, " +
                "answer_guide, created_at) VALUES (?, ?, ?, ?, ?, ?, now())",
            interviewerReservation,
            intervieweeReservation,
            position,
            question,
            intent,
            answerGuide,
        )
    }

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }
}
