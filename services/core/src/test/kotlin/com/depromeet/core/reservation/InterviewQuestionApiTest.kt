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
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 설계: docs/design/question.md. 질문은 (내 면접관 예약, 면접자 예약) 쌍에 걸리고, 저장은 목록 전체를 바꾼다.
 * 저장은 대기실이 열린 때부터 면접이 시작되기 전까지 받고, 면접자당 3개까지다 (QST-01).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class InterviewQuestionApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var interviewerToken: String
    private lateinit var interviewer2Token: String
    private lateinit var intervieweeToken: String
    private lateinit var outsiderToken: String
    private var room = 0L
    private var interviewee1 = 0L
    private var interviewee2 = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE interview_question, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        interviewerToken = signup("interviewer@example.com")
        interviewer2Token = signup("interviewer2@example.com")
        intervieweeToken = signup("a@example.com")
        outsiderToken = signup("outsider@example.com")
        room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        insertReservation(room, memberId("interviewer@example.com"), "INTERVIEWER")
        insertReservation(room, memberId("interviewer2@example.com"), "INTERVIEWER")
        interviewee1 = insertReservation(room, memberId("a@example.com"), "INTERVIEWEE")
        interviewee2 = insertReservation(room, insertMember("b@example.com"), "INTERVIEWEE")
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.get(path(room, interviewee1)).andExpect { status { isUnauthorized() } }
        mockMvc.put(path(room, interviewee1)) { json(body(item("질문", "의도"))) }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `저장한 적이 없으면 빈 배열이다`() {
        mockMvc
            .get(path(room, interviewee1)) { bearer(interviewerToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(0) }
            }
    }

    @Test
    fun `저장한 질문을 같은 순서로 돌려주고 조회도 같다`() {
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("예약 완료율을 어떤 지표로 확인했나요?", "성과를 판단한 근거를 확인한다", "지표 정의, 측정 방법, 결과를 설명한다"), item("둘째", "둘째 의도")))
            }.andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].question") { value("예약 완료율을 어떤 지표로 확인했나요?") }
                jsonPath("$.items[0].intent") { value("성과를 판단한 근거를 확인한다") }
                jsonPath("$.items[0].answerGuide") { value("지표 정의, 측정 방법, 결과를 설명한다") }
                jsonPath("$.items[1].question") { value("둘째") }
                jsonPath("$.items[1].answerGuide") { value(null) }
            }

        mockMvc
            .get(path(room, interviewee1)) { bearer(interviewerToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].question") { value("예약 완료율을 어떤 지표로 확인했나요?") }
                jsonPath("$.items[1].question") { value("둘째") }
            }
    }

    @Test
    fun `같은 내용을 다시 보내도 저장 결과가 같다`() {
        repeat(3) {
            mockMvc
                .put(path(room, interviewee1)) {
                    bearer(interviewerToken)
                    json(body(item("하나", "의도"), item("둘", "의도")))
                }.andExpect { status { isOk() } }
        }

        assertThat(count()).isEqualTo(2)
    }

    @Test
    fun `목록을 줄이면 빠진 질문은 지워지고 순서가 다시 매겨진다`() {
        save(interviewerToken, interviewee1, item("하나", "의도"), item("둘", "의도"), item("셋", "의도"))
        save(interviewerToken, interviewee1, item("셋", "의도"), item("하나", "의도"))

        mockMvc
            .get(path(room, interviewee1)) { bearer(interviewerToken) }
            .andExpect {
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].question") { value("셋") }
                jsonPath("$.items[1].question") { value("하나") }
            }
        assertThat(jdbc.queryForList("SELECT position FROM interview_question ORDER BY position", Int::class.java)).containsExactly(0, 1)
    }

    @Test
    fun `빈 배열을 저장하면 목록이 비워진다`() {
        save(interviewerToken, interviewee1, item("하나", "의도"))

        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json("""{"items":[]}""")
            }.andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(0) }
            }
        assertThat(count()).isZero()
    }

    @Test
    fun `면접관마다 같은 면접자에게 각자 질문을 가진다`() {
        save(interviewerToken, interviewee1, item("1번 면접관 질문", "의도"))
        save(interviewer2Token, interviewee1, item("2번 면접관 질문", "의도"), item("2번 면접관 둘째", "의도"))

        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].question") { value("1번 면접관 질문") }
        }
        mockMvc.get(path(room, interviewee1)) { bearer(interviewer2Token) }.andExpect {
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].question") { value("2번 면접관 질문") }
        }
    }

    @Test
    fun `면접자마다 질문이 따로다`() {
        save(interviewerToken, interviewee1, item("첫 면접자용", "의도"))
        save(interviewerToken, interviewee2, item("둘째 면접자용", "의도"))

        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].question") { value("첫 면접자용") }
        }
    }

    @Test
    fun `모범 답변 방향이 비어 있거나 공백이면 없는 것으로 저장한다`() {
        save(interviewerToken, interviewee1, item("하나", "의도", ""), item("둘", "의도", "   "))

        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect {
            jsonPath("$.items[0].answerGuide") { value(null) }
            jsonPath("$.items[1].answerGuide") { value(null) }
        }
    }

    @Test
    fun `모범 답변 방향은 여러 줄을 받고 질문은 한 줄만 받는다`() {
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("하나", "의도", "첫 줄\\n둘째 줄")))
            }.andExpect { status { isOk() } }
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("두\\n줄", "의도")))
            }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `면접이 시작되면 저장은 409이고 조회는 된다`() {
        val waiting = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(19)))
        insertReservation(waiting, memberId("interviewer@example.com"), "INTERVIEWER")
        val target = insertReservation(waiting, memberId("a@example.com"), "INTERVIEWEE")
        save(interviewerToken, target, item("시작 전", "의도"), roomId = waiting)
        jdbc.update("UPDATE interview_room SET starts_at = starts_at - interval '1 minute' WHERE id = ?", waiting)

        mockMvc
            .put(path(waiting, target)) {
                bearer(interviewerToken)
                json(body(item("시작 뒤", "의도")))
            }.andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("QUESTION_CLOSED") }
            }
        mockMvc.get(path(waiting, target)) { bearer(interviewerToken) }.andExpect { jsonPath("$.items[0].question") { value("시작 전") } }
    }

    @Test
    fun `대기실이 열리기 전에는 저장이 409이고 조회는 된다`() {
        val upcoming = insertRoom(startsAt = Instant.now().plus(Duration.ofMinutes(1)))
        insertReservation(upcoming, memberId("interviewer@example.com"), "INTERVIEWER")
        val target = insertReservation(upcoming, memberId("a@example.com"), "INTERVIEWEE")

        mockMvc
            .put(path(upcoming, target)) {
                bearer(interviewerToken)
                json(body(item("열리기 전", "의도")))
            }.andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("QUESTION_NOT_OPEN") }
            }
        mockMvc.get(path(upcoming, target)) { bearer(interviewerToken) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
        assertThat(count()).isZero()
    }

    @Test
    fun `면접자당 3개까지 저장하고 4개부터는 400이며 기존 목록은 그대로다`() {
        save(interviewerToken, interviewee1, item("하나", "의도"), item("둘", "의도"), item("셋", "의도"))

        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("1", "의도"), item("2", "의도"), item("3", "의도"), item("4", "의도")))
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        // 상한은 면접자마다 따로 센다
        save(interviewerToken, interviewee2, item("하나", "의도"), item("둘", "의도"), item("셋", "의도"))
        assertThat(count()).isEqualTo(6)
    }

    @Test
    fun `필드 규칙을 어기면 400이다`() {
        val long200 = "가".repeat(200)
        val tooLong = "가".repeat(201)
        val invalidBodies =
            listOf(
                "{}",
                """{"items":null}""",
                """{"items":[null]}""",
                """{"items":[{"intent":"의도"}]}""",
                """{"items":[{"question":"질문"}]}""",
                body(item("", "의도")),
                body(item("   ", "의도")),
                body(item("질문", "")),
                body(item(tooLong, "의도")),
                body(item("질문", tooLong)),
                body(item("질문", "의도", "가".repeat(501))),
                body(item("질문\\u0007", "의도")),
            )

        invalidBodies.forEach { invalid ->
            mockMvc
                .put(path(room, interviewee1)) {
                    bearer(interviewerToken)
                    json(invalid)
                }.andExpect { status { isBadRequest() } }
        }
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item(long200, long200, "가".repeat(500))))
            }.andExpect { status { isOk() } }
        assertThat(count()).isEqualTo(1)
    }

    @Test
    fun `한 항목이라도 규칙을 어기면 아무것도 저장하지 않고 기존 목록은 그대로다`() {
        save(interviewerToken, interviewee1, item("기존", "의도"))

        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("새것", "의도"), item("", "의도")))
            }.andExpect { status { isBadRequest() } }

        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].question") { value("기존") }
        }
    }

    @Test
    fun `면접자와 이 방과 상관없는 회원은 403이다`() {
        listOf(intervieweeToken, outsiderToken).forEach { token ->
            mockMvc.get(path(room, interviewee1)) { bearer(token) }.andExpect { status { isForbidden() } }
            mockMvc
                .put(path(room, interviewee1)) {
                    bearer(token)
                    json(body(item("질문", "의도")))
                }.andExpect { status { isForbidden() } }
        }
        assertThat(count()).isZero()
    }

    @Test
    fun `취소된 면접관 예약은 403이다`() {
        jdbc.update(
            "UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE member_id = ? AND role = 'INTERVIEWER'",
            memberId("interviewer@example.com"),
        )

        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect { status { isForbidden() } }
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("질문", "의도")))
            }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `없는 방과 취소된 방은 404다`() {
        mockMvc.get(path(999999, interviewee1)) { bearer(interviewerToken) }.andExpect { status { isNotFound() } }
        mockMvc
            .put(path(999999, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("질문", "의도")))
            }.andExpect { status { isNotFound() } }

        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", room)
        mockMvc.get(path(room, interviewee1)) { bearer(interviewerToken) }.andExpect { status { isNotFound() } }
        mockMvc
            .put(path(room, interviewee1)) {
                bearer(interviewerToken)
                json(body(item("질문", "의도")))
            }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `맡은 면접자가 아닌 ID는 404다`() {
        val otherRoom = insertRoom(startsAt = Instant.now().plus(Duration.ofMinutes(30)))
        val otherRoomInterviewee = insertReservation(otherRoom, memberId("outsider@example.com"), "INTERVIEWEE")
        val interviewerReservation =
            jdbc.queryForObject(
                "SELECT id FROM reservation WHERE role = 'INTERVIEWER' LIMIT 1",
                Long::class.java,
            )!!
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", interviewee2)

        listOf(otherRoomInterviewee, interviewerReservation, interviewee2, 999999L).forEach { target ->
            mockMvc.get(path(room, target)) { bearer(interviewerToken) }.andExpect { status { isNotFound() } }
            mockMvc
                .put(path(room, target)) {
                    bearer(interviewerToken)
                    json(body(item("질문", "의도")))
                }.andExpect { status { isNotFound() } }
        }
        assertThat(count()).isZero()
    }

    @Test
    fun `탈퇴한 면접자는 404다`() {
        jdbc.update(
            "UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL, career_level = NULL, email = NULL, " +
                "password_hash = NULL WHERE email = 'b@example.com'",
        )

        mockMvc.get(path(room, interviewee2)) { bearer(interviewerToken) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `응답에 면접자의 회원 정보가 없다`() {
        save(interviewerToken, interviewee1, item("질문", "의도"))

        val response =
            mockMvc
                .get(path(room, interviewee1)) { bearer(interviewerToken) }
                .andReturn()
                .response.contentAsString

        assertThat(response).doesNotContain("a@example.com", "memberId", "nickname")
    }

    private fun item(
        question: String,
        intent: String,
        answerGuide: String? = null,
    ): String = """{"question":"$question","intent":"$intent"${if (answerGuide != null) ""","answerGuide":"$answerGuide"""" else ""}}"""

    private fun body(vararg items: String): String = """{"items":[${items.joinToString(",")}]}"""

    private fun save(
        token: String,
        target: Long,
        vararg items: String,
        roomId: Long = room,
    ) {
        mockMvc
            .put(path(roomId, target)) {
                bearer(token)
                json(body(*items))
            }.andExpect { status { isOk() } }
    }

    private fun count(): Int = jdbc.queryForObject("SELECT count(*) FROM interview_question", Int::class.java)!!

    private fun path(
        roomId: Long,
        intervieweeId: Long,
    ) = "/api/v1/interview-rooms/$roomId/interviewees/$intervieweeId/questions"

    private fun MockHttpServletRequestDsl.json(text: String) {
        contentType = MediaType.APPLICATION_JSON
        content = text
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

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', '조용한 고래', 1, 'Y1_TO_3', now(), now()) RETURNING id",
            Long::class.java,
            email,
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

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }
}
