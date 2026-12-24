package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.signupBody
import com.jayway.jsonpath.JsonPath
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
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 설계: docs/design/evaluation.md 「결과 봉투」. 방은 40분 전에 시작해 평가 마감(35분 뒤)이 지난 것으로 둔다.
 * 정확한 경계는 시각을 고정한 ResultBoundaryTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ResultApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var intervieweeToken: String
    private var room = 0L
    private var interviewee = 0L
    private var otherInterviewee = 0L
    private var interviewer1 = 0L
    private var interviewer2 = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        intervieweeToken = signup("me@example.com")
        jdbc.update("UPDATE member SET nickname = '차분한 수달', avatar_id = 1, career_level = 'UNDER_1Y' WHERE email = 'me@example.com'")
        room = insertRoom(startsAt = Instant.now().minus(Duration.ofDays(2))) // 평가 마감(면접 당일 23:59 KST)이 지난 방
        interviewee = insertReservation(room, memberId("me@example.com"), "INTERVIEWEE")
        otherInterviewee = insertReservation(room, insertMember("other@example.com", "조용한 고래"), "INTERVIEWEE")
        interviewer1 = insertReservation(room, insertMember("i1@example.com", "첫째 면접관"), "INTERVIEWER")
        interviewer2 = insertReservation(room, insertMember("i2@example.com", "둘째 면접관"), "INTERVIEWER")
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.get(result(interviewee)).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `키워드는 합치지 않고 면접관별로 좋았던 점 먼저 준다`() {
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE", "JOB_UNDERSTANDING"), listOf("LACKS_EVIDENCE"), "사례가 구체적이었어요.")
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("TOO_FAST", "LACKS_EVIDENCE"), null)

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.room.title") { value("인성면접 A룸") }
                jsonPath("$.keywords") { doesNotExist() }
                jsonPath("$.comments") { doesNotExist() }
                jsonPath("$.interviewers.length()") { value(2) }
                jsonPath("$.interviewers[0].label") { doesNotExist() }
                jsonPath("$.interviewers[0].nickname") { value("첫째 면접관") }
                jsonPath("$.interviewers[0].keywords.length()") { value(3) }
                jsonPath("$.interviewers[0].keywords[0].code") { value("SPECIFIC_EXAMPLE") }
                jsonPath("$.interviewers[0].keywords[0].label") { value("구체적인 사례") }
                jsonPath("$.interviewers[0].keywords[0].type") { value("GOOD") }
                jsonPath("$.interviewers[0].keywords[0].count") { doesNotExist() }
                jsonPath("$.interviewers[0].keywords[1].code") { value("JOB_UNDERSTANDING") }
                jsonPath("$.interviewers[0].keywords[2].code") { value("LACKS_EVIDENCE") }
                jsonPath("$.interviewers[0].keywords[2].type") { value("IMPROVEMENT") }
                jsonPath("$.interviewers[1].nickname") { value("둘째 면접관") }
                jsonPath("$.interviewers[1].keywords.length()") { value(3) }
                jsonPath("$.interviewers[1].keywords[0].code") { value("SPECIFIC_EXAMPLE") }
                jsonPath("$.interviewers[1].keywords[1].code") { value("LACKS_EVIDENCE") }
                jsonPath("$.interviewers[1].keywords[2].code") { value("TOO_FAST") }
            }
    }

    @Test
    fun `한 줄 평은 그 면접관 아래에 있고 없으면 null이다`() {
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), null)
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "구조만 다듬으면 좋겠어요.")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                jsonPath("$.interviewers[0].nickname") { value("첫째 면접관") }
                jsonPath("$.interviewers[0].comment") { value(null) }
                jsonPath("$.interviewers[1].nickname") { value("둘째 면접관") }
                jsonPath("$.interviewers[1].comment") { value("구조만 다듬으면 좋겠어요.") }
            }
    }

    @Test
    fun `면접관의 닉네임과 아바타는 보이지만 이메일과 회원 ID와 예약 ID는 없다`() {
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "좋아요")
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), null)

        val body =
            mockMvc
                .get(result(interviewee)) { bearer(intervieweeToken) }
                .andExpect {
                    jsonPath("$.interviewers[0].nickname") { value("첫째 면접관") }
                    jsonPath("$.interviewers[0].avatarId") { value(1) }
                }.andReturn()
                .response.contentAsString

        assertThat(body).doesNotContain("i1@example.com", "interviewerReservationId", "reservationId", "memberId")
    }

    @Test
    fun `탈퇴한 면접관은 닉네임과 아바타가 null이다`() {
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "남긴 한 줄 평")
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL WHERE email = 'i1@example.com'")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.interviewers[0].nickname") { value(null) }
                jsonPath("$.interviewers[0].avatarId") { value(null) }
                jsonPath("$.interviewers[0].comment") { value("남긴 한 줄 평") }
            }
    }

    @Test
    fun `평가가 하나도 없으면 200에 빈 키워드와 빈 한 줄 평이다`() {
        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.interviewers.length()") { value(0) }
            }
    }

    @Test
    fun `questions는 빈 배열이고 참여 횟수가 있고 활동 레벨은 없고 면접권 잔액은 조회 시점 값이다`() {
        // 가입 2장 - 면접자 예약 1장 = 1장. setUp의 방은 이틀 전에 시작했으니 출석했으면 면접자 참여 1번이다
        jdbc.update("UPDATE reservation SET status = 'ATTENDED' WHERE id = ?", interviewee)
        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                jsonPath("$.questions.length()") { value(0) }
                jsonPath("$.intervieweeCount") { value(1) }
                jsonPath("$.interviewerCount") { value(0) }
                jsonPath("$.activityLevel") { doesNotExist() }
                jsonPath("$.ticketBalance") { value(1) }
            }
    }

    @Test
    fun `참여 횟수는 끝난 방의 출석한 예약만 면접자와 면접관 역할별로 센다`() {
        val me = memberId("me@example.com")
        // setUp: 이틀 전 시작한 방의 면접자 예약 1건이 이미 있다. 출석으로 바꿔 면접자 1
        jdbc.update("UPDATE reservation SET status = 'ATTENDED' WHERE id = ?", interviewee)
        insertReservation(insertRoom(startsAt = minutesAgo(120)), me, "INTERVIEWER", status = "ATTENDED") // 면접관 1
        insertReservation(insertRoom(startsAt = minutesAgo(360)), me, "INTERVIEWER", status = "ATTENDED") // 면접관 2
        insertReservation(insertRoom(startsAt = minutesAgo(180)), me, "INTERVIEWEE", status = "CANCELED") // 취소
        insertReservation(insertRoom(startsAt = minutesAgo(240)), me, "INTERVIEWEE", status = "NO_SHOW") // 노쇼
        insertReservation(insertRoom(startsAt = minutesAgo(10)), me, "INTERVIEWEE") // 아직 끝나지 않음
        insertReservation(insertRoom(startsAt = Instant.now().plus(Duration.ofDays(1))), me, "INTERVIEWEE") // 시작 전
        insertReservation(insertRoom(startsAt = minutesAgo(300)), insertMember("x@example.com", "다른 사람"), "INTERVIEWEE") // 남의 예약

        mockMvc
            .get("/api/v1/members/me") { bearer(intervieweeToken) }
            .andExpect {
                jsonPath("$.intervieweeCount") { value(1) }
                jsonPath("$.interviewerCount") { value(2) }
            }
    }

    @Test
    fun `다른 면접자가 받은 평가는 섞이지 않는다`() {
        evaluate(interviewer1, otherInterviewee, listOf("JOB_UNDERSTANDING"), listOf("LATE_CONCLUSION"), "남의 한 줄 평")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                jsonPath("$.interviewers.length()") { value(0) }
            }
    }

    @Test
    fun `평가표가 없고 평가 마감 전이면 409 RESULT_NOT_READY`() {
        jdbc.update(
            "UPDATE interview_room SET starts_at = ? WHERE id = ?",
            Timestamp.from(EvaluationTestTimes.startOfRoomEndedToday()),
            room,
        )

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("RESULT_NOT_READY") }
            }
    }

    @Test
    fun `면접관이 일부만 냈으면 공개 시각 전에는 409이고 전원이 내면 바로 열린다`() {
        endRoomToday()
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "첫 평가")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("RESULT_NOT_READY") }
            }

        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("TOO_FAST"), "둘째 평가")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.interviewers.length()") { value(2) }
            }
    }

    @Test
    fun `면접관 전원이 내면 마지막 제출 시각이 resultOpenedAt이다`() {
        val startsAt = moveRoomToPastEvening()
        val first = startsAt.plus(Duration.ofMinutes(55))
        val last = startsAt.plus(Duration.ofMinutes(61))
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "첫 평가")
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("TOO_FAST"), "둘째 평가")
        setSubmittedAt(interviewer1, interviewee, first)
        setSubmittedAt(interviewer2, interviewee, last)

        assertThat(resultOpenedAt()).isEqualTo(last)
    }

    @Test
    fun `일부만 냈거나 아무도 안 냈으면 당일 24시가 resultOpenedAt이다`() {
        val startsAt = roomStartsAt()
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "혼자 평가")
        setSubmittedAt(interviewer1, interviewee, startsAt.plus(Duration.ofMinutes(55)))

        assertThat(resultOpenedAt()).isEqualTo(EvaluationPolicy.publicationAt(startsAt))
    }

    @Test
    fun `노쇼한 면접관의 평가표는 열린 시각에 세지 않는다`() {
        val startsAt = moveRoomToPastEvening()
        val counted = startsAt.plus(Duration.ofMinutes(55))
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "센 평가")
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("TOO_FAST"), "세지 않는 평가")
        setSubmittedAt(interviewer1, interviewee, counted)
        setSubmittedAt(interviewer2, interviewee, startsAt.plus(Duration.ofMinutes(61)))
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE id = ?", interviewer2)

        assertThat(resultOpenedAt()).isEqualTo(counted)
    }

    @Test
    fun `종료 통지가 없으면 endedAt은 시작 50분 뒤이고 면접은 30분이다`() {
        val startsAt = roomStartsAt()

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.room.durationMinutes") { value(30) }
            }
        assertThat(roomEndedAt()).isEqualTo(startsAt.plus(Duration.ofMinutes(50)))
    }

    @Test
    fun `조기 종료를 알렸으면 endedAt과 면접 길이에 반영한다`() {
        val startsAt = roomStartsAt()
        jdbc.update("UPDATE interview_room SET finished_at = ? WHERE id = ?", Timestamp.from(startsAt.plus(Duration.ofMinutes(32))), room)

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect { jsonPath("$.room.durationMinutes") { value(12) } }
        assertThat(roomEndedAt()).isEqualTo(startsAt.plus(Duration.ofMinutes(32)))
    }

    @Test
    fun `면접 시작 전에 끝났다고 알려도 면접 길이는 0분이다`() {
        val startsAt = roomStartsAt()
        jdbc.update("UPDATE interview_room SET finished_at = ? WHERE id = ?", Timestamp.from(startsAt.plus(Duration.ofMinutes(5))), room)

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect { jsonPath("$.room.durationMinutes") { value(0) } }
    }

    @Test
    fun `면접관 순서는 제출 순서와 상관없이 방의 면접관 순서로 고정이다`() {
        endRoomToday()
        evaluate(interviewer2, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("TOO_FAST"), "둘째가 먼저")
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "첫째가 나중")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                jsonPath("$.interviewers[0].nickname") { value("첫째 면접관") }
                jsonPath("$.interviewers[0].comment") { value("첫째가 나중") }
                jsonPath("$.interviewers[1].nickname") { value("둘째 면접관") }
                jsonPath("$.interviewers[1].comment") { value("둘째가 먼저") }
            }
    }

    @Test
    fun `노쇼한 면접관은 기다리지 않고 나머지가 다 내면 바로 열린다`() {
        endRoomToday()
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE id = ?", interviewer2)
        evaluate(interviewer1, interviewee, listOf("SPECIFIC_EXAMPLE"), listOf("LACKS_EVIDENCE"), "혼자 평가")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.interviewers.length()") { value(1) }
                jsonPath("$.interviewers[0].nickname") { value("첫째 면접관") }
            }
    }

    @Test
    fun `남의 예약과 없는 예약과 면접관 예약과 취소된 예약은 같은 404다`() {
        val canceled = insertReservation(room, memberId("me@example.com"), "INTERVIEWEE", status = "CANCELED")
        val myInterviewerSeat = insertReservation(insertRoom(minutesAgo(60)), memberId("me@example.com"), "INTERVIEWER")

        val bodies =
            listOf(otherInterviewee, 9999L, myInterviewerSeat, canceled).map {
                mockMvc
                    .get(result(it)) { bearer(intervieweeToken) }
                    .andExpect {
                        status { isNotFound() }
                        jsonPath("$.code") { value("NOT_FOUND") }
                    }.andReturn()
                    .response.contentAsString
            }

        assertThat(bodies.map { it.replace(Regex("\"instance\":\"[^\"]*\""), "") }.toSet()).hasSize(1)
    }

    @Test
    fun `방이 취소돼 예약도 취소됐으면 404다`() {
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", room)
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'ROOM_CANCELED' WHERE id = ?", interviewee)

        mockMvc.get(result(interviewee)) { bearer(intervieweeToken) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `내가 받은 실시간 질문이 출제 시각 순으로 담기고 다른 면접자 질문은 빠지며 탈퇴한 면접관 질문도 남는다`() {
        val t1 = Instant.parse("2026-12-19T10:25:00Z")
        val t2 = Instant.parse("2026-12-19T10:30:00Z")
        val q2 = insertAskedQuestion(interviewer2, interviewee, "둘째 질문", t2)
        val q1 = insertAskedQuestion(interviewer1, interviewee, "첫째 질문", t1)
        insertAskedQuestion(interviewer1, otherInterviewee, "다른 면접자 질문", t1)
        // 첫째 면접관이 탈퇴해도 면접자가 받은 질문은 남는다 (ACC-13)
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL WHERE email = 'i1@example.com'")

        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.questions.length()") { value(2) }
                jsonPath("$.questions[0].questionId") { value(q1.toString()) }
                jsonPath("$.questions[0].text") { value("첫째 질문") }
                jsonPath("$.questions[0].askedAt") { value(t1.toString()) }
                jsonPath("$.questions[1].questionId") { value(q2.toString()) }
                jsonPath("$.questions[1].text") { value("둘째 질문") }
                jsonPath("$.questions[1].askedAt") { value(t2.toString()) }
            }
    }

    private fun insertAskedQuestion(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        text: String,
        askedAt: Instant,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO asked_question (interviewer_reservation_id, interviewee_reservation_id, text, asked_at, request_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?, now()) RETURNING id",
            Long::class.java,
            interviewerReservation,
            intervieweeReservation,
            text,
            Timestamp.from(askedAt),
            UUID.randomUUID(),
        )!!

    private fun roomStartsAt(): Instant =
        jdbc.queryForObject("SELECT starts_at FROM interview_room WHERE id = ?", Timestamp::class.java, room)!!.toInstant()

    /** 제출 시각을 직접 넣는 테스트용. 20:00 KST에 시작한 과거 방이라 시작 뒤 몇 시간까지는 공개 시각(24시)보다 앞선다 */
    private fun moveRoomToPastEvening(): Instant {
        val startsAt = Instant.parse("2026-12-10T11:00:00Z")
        jdbc.update(
            "UPDATE interview_room SET starts_at = ?, opens_at = ? WHERE id = ?",
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(2))),
            room,
        )
        return startsAt
    }

    private fun setSubmittedAt(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        at: Instant,
    ) {
        jdbc.update(
            "UPDATE evaluation SET created_at = ? WHERE interviewer_reservation_id = ? AND interviewee_reservation_id = ?",
            Timestamp.from(at),
            interviewerReservation,
            intervieweeReservation,
        )
    }

    private fun body(): String =
        mockMvc
            .get(result(interviewee)) { bearer(intervieweeToken) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString

    private fun resultOpenedAt(): Instant = Instant.parse(JsonPath.read<String>(body(), "$.resultOpenedAt"))

    private fun roomEndedAt(): Instant = Instant.parse(JsonPath.read<String>(body(), "$.room.endedAt"))

    private fun endRoomToday() {
        jdbc.update(
            "UPDATE interview_room SET starts_at = ? WHERE id = ?",
            Timestamp.from(EvaluationTestTimes.startOfRoomEndedToday()),
            room,
        )
    }

    private fun evaluate(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        good: List<String>,
        improvement: List<String>,
        comment: String?,
    ) {
        val id =
            jdbc.queryForObject(
                "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, comment, created_at) " +
                    "VALUES (?, ?, ?, now()) RETURNING id",
                Long::class.java,
                interviewerReservation,
                intervieweeReservation,
                comment,
            )!!
        (good + improvement).forEach {
            jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, ?)", id, it)
        }
    }

    private fun result(reservationId: Long) = "/api/v1/reservations/$reservationId/result"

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

    private fun insertMember(
        email: String,
        nickname: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'UNDER_1Y', now(), now()) RETURNING id",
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
        status: String = "RESERVED",
    ): Long =
        jdbc
            .queryForObject(
                "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, now(), now()) RETURNING id",
                Long::class.java,
                roomId,
                memberId,
                role,
                status,
                if (status == "CANCELED") "MEMBER" else null,
            )!!
            .also(jdbc::insertReserveTicket)

    private fun minutesAgo(minutes: Long): Instant = Instant.now().minus(Duration.ofMinutes(minutes))

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }
}
