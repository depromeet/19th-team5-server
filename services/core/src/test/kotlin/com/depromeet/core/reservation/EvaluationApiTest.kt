package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.loginBody
import com.depromeet.core.reservation.domain.EvaluationPolicy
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 설계: docs/design/evaluation.md. 시각은 지금 기준 상대값이다. 제출 구간(면접 종료 ~ 5분 뒤)에 들어가려고
 * 방이 32분 전에 시작한 것으로 둔다(3분 남음). 정확한 경계는 시각을 고정한 EvaluationBoundaryTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class EvaluationApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var interviewer: String
    private var interviewerMemberId = 0L
    private var room = 0L
    private var interviewerReservation = 0L
    private lateinit var intervieweeAToken: String
    private var intervieweeA = 0L
    private var intervieweeB = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
        interviewer = signup("interviewer@example.com")
        interviewerMemberId = memberId("interviewer@example.com")
        room = insertRoom(startsAt = EvaluationTestTimes.startOfRoomEndedToday())
        interviewerReservation = insertReservation(room, interviewerMemberId, "INTERVIEWER")
        intervieweeAToken = signup("a@example.com")
        jdbc.update("UPDATE member SET nickname = '차분한 수달', avatar_id = 1, career_level = 'UNDER_1Y' WHERE email = 'a@example.com'")
        intervieweeA = insertReservation(room, memberId("a@example.com"), "INTERVIEWEE")
        intervieweeB = insertReservation(room, insertMember("b@example.com", "조용한 고래", avatarId = 2), "INTERVIEWEE")
    }

    // 인증

    @Test
    fun `토큰 없이 부르면 두 API 모두 401`() {
        listOf(
            mockMvc.get(evaluations(room)),
            mockMvc.post(evaluations(room)) { json(body(intervieweeA)) },
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    // 현황

    @Test
    fun `현황은 맡은 면접자를 예약 ID 순으로 닉네임과 제출 여부와 함께 준다`() {
        val startsAt = jdbc.queryForObject("SELECT starts_at FROM interview_room WHERE id = $room", Timestamp::class.java)!!.toInstant()

        mockMvc
            .get(evaluations(room)) { bearer(interviewer) }
            .andExpect {
                status { isOk() }
                jsonPath("$.deadline") { value(EvaluationPolicy.deadline(startsAt).toString()) }
                jsonPath("$.interviewees.length()") { value(2) }
                jsonPath("$.interviewees[0].intervieweeId") { value(intervieweeA.toInt()) }
                jsonPath("$.interviewees[0].nickname") { value("차분한 수달") }
                jsonPath("$.interviewees[0].avatarId") { value(1) }
                jsonPath("$.interviewees[0].submitted") { value(false) }
                jsonPath("$.interviewees[1].intervieweeId") { value(intervieweeB.toInt()) }
                jsonPath("$.interviewees[1].nickname") { value("조용한 고래") }
                jsonPath("$.interviewees[1].avatarId") { value(2) }
            }
    }

    @Test
    fun `현황은 낸 면접자를 submitted true로 보여 준다`() {
        submit(interviewer, room, intervieweeA).andExpect { status { isCreated() } }

        mockMvc
            .get(evaluations(room)) { bearer(interviewer) }
            .andExpect {
                jsonPath("$.interviewees[0].submitted") { value(true) }
                jsonPath("$.interviewees[1].submitted") { value(false) }
            }
    }

    @Test
    fun `현황에서 취소된 예약과 탈퇴한 면접자는 빠진다`() {
        val canceled = insertReservation(room, insertMember("c@example.com", "취소한 사람"), "INTERVIEWEE", status = "CANCELED")
        val withdrawn = insertReservation(room, insertMember("w@example.com", "탈퇴한 사람", status = "WITHDRAWN"), "INTERVIEWEE")

        val ids = intervieweeIds(interviewer, room)

        assertThat(ids).containsExactly(intervieweeA, intervieweeB).doesNotContain(canceled, withdrawn)
    }

    @Test
    fun `현황은 시간에 상관없이 볼 수 있다`() {
        val future = insertRoom(startsAt = Instant.now().plus(Duration.ofDays(3)))
        insertReservation(future, interviewerMemberId, "INTERVIEWER")

        mockMvc.get(evaluations(future)) { bearer(interviewer) }.andExpect { status { isOk() } }
    }

    @Test
    fun `면접자나 방과 무관한 회원은 현황을 못 보고 없는 방은 404`() {
        val interviewee = intervieweeAToken
        val outsider = signup("outsider@example.com")

        mockMvc.get(evaluations(room)) { bearer(interviewee) }.andExpect { status { isForbidden() } }
        mockMvc.get(evaluations(room)) { bearer(outsider) }.andExpect { status { isForbidden() } }
        mockMvc.get(evaluations(9999)) { bearer(interviewer) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `취소했거나 노쇼한 면접관은 403`() {
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE id = ?", interviewerReservation)
        submit(interviewer, room, intervieweeA).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("FORBIDDEN") }
        }

        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", interviewerReservation)
        submit(interviewer, room, intervieweeA).andExpect { status { isForbidden() } }
        assertThat(evaluationCount()).isZero()
    }

    @Test
    fun `입장한 면접관(ATTENDED)은 낼 수 있다`() {
        jdbc.update("UPDATE reservation SET status = 'ATTENDED' WHERE id = ?", interviewerReservation)

        submit(interviewer, room, intervieweeA).andExpect { status { isCreated() } }
    }

    // 제출

    @Test
    fun `제출하면 201이고 키워드와 한 줄 평이 저장된다`() {
        submit(interviewer, room, intervieweeA, comment = "사례를 구체적으로 설명했어요.")
            .andExpect {
                status { isCreated() }
                jsonPath("$.submittedCount") { value(1) }
                jsonPath("$.totalCount") { value(2) }
                jsonPath("$.ticketGranted") { value(0) }
            }

        assertThat(
            jdbc.queryForList(
                "SELECT k.code FROM evaluation_keyword k JOIN evaluation e ON e.id = k.evaluation_id " +
                    "WHERE e.interviewee_reservation_id = ? ORDER BY k.code",
                String::class.java,
                intervieweeA,
            ),
        ).containsExactly("CONFIDENT_ATTITUDE", "LACKS_EVIDENCE", "SPECIFIC_EXAMPLE")
        assertThat(commentOf(intervieweeA)).isEqualTo("사례를 구체적으로 설명했어요.")
    }

    @Test
    fun `맡은 평가표를 모두 내면 마지막 제출에서 면접권 1장을 받는다`() {
        assertThat(balance(interviewer)).isEqualTo(2)

        submit(interviewer, room, intervieweeA).andExpect { jsonPath("$.ticketGranted") { value(0) } }
        assertThat(balance(interviewer)).isEqualTo(2)

        submit(interviewer, room, intervieweeB).andExpect {
            status { isCreated() }
            jsonPath("$.submittedCount") { value(2) }
            jsonPath("$.totalCount") { value(2) }
            jsonPath("$.ticketGranted") { value(1) }
        }
        assertThat(balance(interviewer)).isEqualTo(3)
        assertThat(rewardedAt(interviewerReservation)).isNotNull()
    }

    @Test
    fun `일부만 내면 면접권을 주지 않는다`() {
        submit(interviewer, room, intervieweeA).andExpect { status { isCreated() } }

        assertThat(balance(interviewer)).isEqualTo(2)
        assertThat(rewardedAt(interviewerReservation)).isNull()
    }

    @Test
    fun `취소된 예약과 탈퇴한 면접자는 맡은 수에 세지 않는다`() {
        insertReservation(room, insertMember("c@example.com", "취소한 사람"), "INTERVIEWEE", status = "CANCELED")
        insertReservation(room, insertMember("w@example.com", "탈퇴한 사람", status = "WITHDRAWN"), "INTERVIEWEE")
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", intervieweeB)

        submit(interviewer, room, intervieweeA).andExpect {
            status { isCreated() }
            jsonPath("$.totalCount") { value(1) }
            jsonPath("$.ticketGranted") { value(1) }
        }
    }

    @Test
    fun `면접관마다 따로 센다`() {
        val other = signup("other@example.com")
        val otherReservation = insertReservation(room, memberId("other@example.com"), "INTERVIEWER")

        submit(interviewer, room, intervieweeA).andExpect { jsonPath("$.totalCount") { value(2) } }
        submit(interviewer, room, intervieweeB).andExpect { jsonPath("$.ticketGranted") { value(1) } }
        submit(other, room, intervieweeA).andExpect {
            jsonPath("$.submittedCount") { value(1) }
            jsonPath("$.ticketGranted") { value(0) }
        }

        assertThat(rewardedAt(otherReservation)).isNull()
        assertThat(rewardedAt(interviewerReservation)).isNotNull()
        // 다른 면접관이 같은 면접자에게 낸 평가표는 별개다
        assertThat(evaluationCount()).isEqualTo(3)
    }

    @Test
    fun `같은 면접자에게 다시 내면 409 ALREADY_EVALUATED이고 면접권은 한 번만 받는다`() {
        submit(interviewer, room, intervieweeA).andExpect { status { isCreated() } }
        submit(interviewer, room, intervieweeB).andExpect { status { isCreated() } }

        submit(interviewer, room, intervieweeA).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ALREADY_EVALUATED") }
        }
        submit(interviewer, room, intervieweeB).andExpect { status { isConflict() } }

        assertThat(evaluationCount()).isEqualTo(2)
        assertThat(balance(interviewer)).isEqualTo(3)
    }

    @Test
    fun `한 줄 평은 없어도 되고 빈 문자열은 없는 것으로 저장한다`() {
        submit(interviewer, room, intervieweeA).andExpect { status { isCreated() } }
        submit(interviewer, room, intervieweeB, comment = "   ").andExpect { status { isCreated() } }

        assertThat(commentOf(intervieweeA)).isNull()
        assertThat(commentOf(intervieweeB)).isNull()
    }

    @Test
    fun `한 줄 평은 보이는 글자로 100자까지`() {
        // 가족 이모지는 코드 포인트 5개지만 한 글자다. 100글자는 된다
        submit(interviewer, room, intervieweeA, comment = "가".repeat(100)).andExpect { status { isCreated() } }
        submit(interviewer, room, intervieweeB, comment = "👩‍👩‍👧".repeat(100)).andExpect { status { isCreated() } }
    }

    @Test
    fun `한 줄 평이 101자면 400`() {
        submit(interviewer, room, intervieweeA, comment = "가".repeat(101)).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(evaluationCount()).isZero()
    }

    @Test
    fun `키워드는 그룹마다 개수 제한 없이 고를 수 있다`() {
        val allGood = """["SPECIFIC_EXAMPLE","LOGICAL_ANSWER","CLEAR_DELIVERY","CONFIDENT_ATTITUDE","JOB_UNDERSTANDING"]"""
        val allImprove = """["TOO_LONG","LACKS_EVIDENCE","TOO_FAST","LATE_CONCLUSION"]"""

        mockMvc
            .post(evaluations(room)) {
                bearer(interviewer)
                json("""{"intervieweeId":$intervieweeA,"goodKeywords":$allGood,"improvementKeywords":$allImprove}""")
            }.andExpect { status { isCreated() } }

        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM evaluation_keyword k JOIN evaluation e ON e.id = k.evaluation_id WHERE e.interviewee_reservation_id = ?",
                Int::class.java,
                intervieweeA,
            ),
        ).isEqualTo(9)
    }

    @Test
    fun `없어요는 혼자 고르면 제출된다`() {
        mockMvc
            .post(evaluations(room)) {
                bearer(interviewer)
                json("""{"intervieweeId":$intervieweeA,"goodKeywords":["SPECIFIC_EXAMPLE"],"improvementKeywords":["NONE"]}""")
            }.andExpect { status { isCreated() } }
    }

    @Test
    fun `잘못된 요청은 400 INVALID_REQUEST`() {
        val good = """["SPECIFIC_EXAMPLE"]"""
        val improve = """["LACKS_EVIDENCE"]"""
        val bodies =
            listOf(
                "필드 없음" to """{"goodKeywords":$good,"improvementKeywords":$improve}""",
                "좋은 점 없음" to """{"intervieweeId":$intervieweeA,"improvementKeywords":$improve}""",
                "개선점 없음" to """{"intervieweeId":$intervieweeA,"goodKeywords":$good}""",
                "좋은 점 빈 목록" to """{"intervieweeId":$intervieweeA,"goodKeywords":[],"improvementKeywords":$improve}""",
                "개선점 빈 목록" to """{"intervieweeId":$intervieweeA,"goodKeywords":$good,"improvementKeywords":[]}""",
                "없어요와 다른 아쉬운 점을 함께" to
                    """{"intervieweeId":$intervieweeA,"goodKeywords":$good,"improvementKeywords":["NONE","TOO_FAST"]}""",
                "중복" to
                    """{"intervieweeId":$intervieweeA,"goodKeywords":["SPECIFIC_EXAMPLE","SPECIFIC_EXAMPLE"],"improvementKeywords":$improve}""",
                "그룹이 다름" to """{"intervieweeId":$intervieweeA,"goodKeywords":["LACKS_EVIDENCE"],"improvementKeywords":$improve}""",
                "그룹이 다름 2" to """{"intervieweeId":$intervieweeA,"goodKeywords":$good,"improvementKeywords":["SPECIFIC_EXAMPLE"]}""",
                "모르는 코드" to """{"intervieweeId":$intervieweeA,"goodKeywords":["NOPE"],"improvementKeywords":$improve}""",
                "줄바꿈" to """{"intervieweeId":$intervieweeA,"goodKeywords":$good,"improvementKeywords":$improve,"comment":"a\nb"}""",
                "본문 없음" to "",
            )

        bodies.forEach { (name, json) ->
            mockMvc
                .post(evaluations(room)) {
                    bearer(interviewer)
                    json(json)
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("INVALID_REQUEST") }
                }
            assertThat(evaluationCount()).withFailMessage { "$name 요청이 저장됐다" }.isZero()
        }
    }

    @Test
    fun `검증 순서 - 400이 없는 방 404보다 먼저`() {
        mockMvc
            .post(evaluations(9999)) {
                bearer(interviewer)
                json("""{"intervieweeId":1,"goodKeywords":[],"improvementKeywords":[]}""")
            }.andExpect {
                status { isBadRequest() }
            }
    }

    @Test
    fun `검증 순서 - 없는 방 404, 면접관 아님 403, 대상 아님 404, 시간 밖 409, 이미 냄 409`() {
        val interviewee = intervieweeAToken
        val ended = insertRoom(startsAt = daysAgo(2))
        val endedInterviewer = insertReservation(ended, interviewerMemberId, "INTERVIEWER")
        val endedInterviewee = insertReservation(ended, insertMember("e@example.com", "끝난 방"), "INTERVIEWEE")

        submit(interviewer, 9999, intervieweeA).andExpect { status { isNotFound() } }
        // 면접자 토큰은 면접관이 아니라서 대상이 있어도 403
        submit(interviewee, room, intervieweeB).andExpect { status { isForbidden() } }
        // 면접관이지만 대상이 이 방 면접자가 아니면 404. 시간 밖인 방이어도 404가 먼저다
        submit(interviewer, ended, intervieweeA).andExpect { status { isNotFound() } }
        // 대상이 맞고 시간이 지났으면 409 EVALUATION_CLOSED. 이미 냈는지는 그 뒤에 본다
        jdbc.update(
            "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, created_at) VALUES (?, ?, now())",
            endedInterviewer,
            endedInterviewee,
        )
        submit(interviewer, ended, endedInterviewee).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("EVALUATION_CLOSED") }
        }
    }

    @Test
    fun `대상이 이 방의 면접자 예약이 아니면 404`() {
        val otherRoom = insertRoom(startsAt = EvaluationTestTimes.startOfRoomEndedToday())
        val elsewhere = insertReservation(otherRoom, insertMember("x@example.com", "다른 방"), "INTERVIEWEE")
        val canceled = insertReservation(room, insertMember("c@example.com", "취소한 사람"), "INTERVIEWEE", status = "CANCELED")
        val withdrawn = insertReservation(room, insertMember("w@example.com", "탈퇴한 사람", status = "WITHDRAWN"), "INTERVIEWEE")
        val otherInterviewer = insertReservation(room, insertMember("i2@example.com", "면접관2"), "INTERVIEWER")

        listOf(elsewhere, canceled, withdrawn, otherInterviewer, interviewerReservation, 9999L).forEach {
            submit(interviewer, room, it).andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("NOT_FOUND") }
            }
        }
        assertThat(evaluationCount()).isZero()
    }

    @Test
    fun `면접이 끝나기 전과 마감 뒤에는 409 EVALUATION_CLOSED`() {
        val ongoing = insertRoom(startsAt = minutesAgo(10))
        insertReservation(ongoing, interviewerMemberId, "INTERVIEWER")
        val ongoingTarget = insertReservation(ongoing, insertMember("o@example.com", "진행 중"), "INTERVIEWEE")
        val late = insertRoom(startsAt = daysAgo(2))
        insertReservation(late, interviewerMemberId, "INTERVIEWER")
        val lateTarget = insertReservation(late, insertMember("l@example.com", "마감 뒤"), "INTERVIEWEE")

        listOf(ongoing to ongoingTarget, late to lateTarget).forEach { (roomId, target) ->
            submit(interviewer, roomId, target).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("EVALUATION_CLOSED") }
            }
        }
        assertThat(evaluationCount()).isZero()
        assertThat(balance(interviewer)).isEqualTo(2)
    }

    @Test
    fun `취소된 방은 평가할 수 없다`() {
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", room)
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'ROOM_CANCELED' WHERE room_id = ?", room)

        submit(interviewer, room, intervieweeA).andExpect { status { isForbidden() } }
    }

    // 도우미

    private fun submit(
        token: String,
        roomId: Long,
        intervieweeId: Long,
        comment: String? = null,
    ): ResultActionsDsl =
        mockMvc.post(evaluations(roomId)) {
            bearer(token)
            json(body(intervieweeId, comment))
        }

    private fun body(
        intervieweeId: Long,
        comment: String? = null,
    ): String =
        """{"intervieweeId":$intervieweeId,"goodKeywords":["CONFIDENT_ATTITUDE","SPECIFIC_EXAMPLE"],""" +
            """"improvementKeywords":["LACKS_EVIDENCE"]""" +
            (comment?.let { ""","comment":"$it"""" } ?: "") + "}"

    private fun intervieweeIds(
        token: String,
        roomId: Long,
    ): List<Long> {
        val body =
            mockMvc
                .get(evaluations(roomId)) { bearer(token) }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"intervieweeId\":(\\d+)").findAll(body).map { it.groupValues[1].toLong() }.toList()
    }

    private fun evaluations(roomId: Long) = "/api/v1/interview-rooms/$roomId/evaluations"

    private fun evaluationCount(): Int = jdbc.queryForObject("SELECT count(*) FROM evaluation", Int::class.java)!!

    private fun commentOf(intervieweeReservationId: Long): String? =
        jdbc
            .queryForList(
                "SELECT comment FROM evaluation WHERE interviewee_reservation_id = ?",
                String::class.java,
                intervieweeReservationId,
            ).firstOrNull()

    private fun rewardedAt(reservationId: Long): Any? =
        jdbc.queryForList("SELECT rewarded_at FROM reservation WHERE id = ?", reservationId).single()["rewarded_at"]

    private fun balance(token: String): Int {
        val body =
            mockMvc
                .get("/api/v1/members/me") { bearer(token) }
                .andReturn()
                .response.contentAsString
        return Regex("\"ticketBalance\":(-?\\d+)").find(body)!!.groupValues[1].toInt()
    }

    private fun signup(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) })

    private fun credentials(email: String) = loginBody(email)

    private fun tokenOf(result: ResultActionsDsl): String =
        Regex("\"accessToken\":\"([^\"]+)\"").find(result.andReturn().response.contentAsString)!!.groupValues[1]

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun insertMember(
        email: String,
        nickname: String,
        status: String = "ACTIVE",
        avatarId: Int = 1,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, ?, ?, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
            status,
            nickname,
            avatarId,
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

    private fun minutesAgo(minutes: Long): Instant = Instant.now().minus(Duration.ofMinutes(minutes))

    /** 면접 당일 23:59(KST)가 이미 지난 방 */
    private fun daysAgo(days: Long): Instant = Instant.now().minus(Duration.ofDays(days))

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }
}
