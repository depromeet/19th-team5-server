package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.reservation.repository.InterviewerLikeRepository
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

/**
 * 설계: docs/design/like.md. 방은 이틀 전에 시작해 평가 마감이 지난 것으로 둔다(결과가 시간으로 열려 있다).
 * 면접관 1은 나에게 평가표를 냈고, 면접관 2는 내지 않았다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LikeApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var likeRepository: InterviewerLikeRepository

    private lateinit var token: String
    private var room = 0L
    private var interviewee = 0L
    private var otherInterviewee = 0L
    private var interviewer1 = 0L
    private var interviewer2 = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE interviewer_like, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        token = signup("me@example.com")
        jdbc.update("UPDATE member SET nickname = '차분한 수달', avatar_id = 1, career_level = 'UNDER_1Y' WHERE email = 'me@example.com'")
        room = insertRoom(Instant.now().minus(Duration.ofDays(2)))
        interviewee = insertReservation(room, memberId("me@example.com"), "INTERVIEWEE")
        otherInterviewee = insertReservation(room, insertMember("other@example.com", "조용한 고래"), "INTERVIEWEE")
        interviewer1 = insertReservation(room, insertMember("i1@example.com", "첫째 면접관"), "INTERVIEWER")
        interviewer2 = insertReservation(room, insertMember("i2@example.com", "둘째 면접관"), "INTERVIEWER")
        evaluate(interviewer1, interviewee)
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.put(likePath(interviewee, interviewer1)).andExpect { status { isUnauthorized() } }
        mockMvc.delete(likePath(interviewee, interviewer1)).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `보내면 204이고 결과 봉투의 liked가 true이다`() {
        mockMvc.get(result(interviewee)) { bearer(token) }.andExpect {
            jsonPath("$.interviewers[0].interviewerId") { value(interviewer1) }
            jsonPath("$.interviewers[0].liked") { value(false) }
        }

        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }

        mockMvc.get(result(interviewee)) { bearer(token) }.andExpect {
            jsonPath("$.interviewers[0].liked") { value(true) }
        }
        assertThat(likeRows()).isEqualTo(1)
    }

    @Test
    fun `이미 보낸 좋아요를 다시 보내도 204이고 행은 하나다`() {
        repeat(3) {
            mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }
        }

        assertThat(likeRows()).isEqualTo(1)
    }

    @Test
    fun `거두면 liked가 false이고 없는 좋아요를 거둬도 204이며 다시 보낼 수 있다`() {
        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }

        mockMvc.delete(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }
        assertThat(likeRows()).isEqualTo(0)
        mockMvc.get(result(interviewee)) { bearer(token) }.andExpect { jsonPath("$.interviewers[0].liked") { value(false) } }

        mockMvc.delete(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }

        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }
        assertThat(likeRows()).isEqualTo(1)
    }

    @Test
    fun `같은 요청을 동시에 보내도 행은 하나다`() {
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(8)
        try {
            val futures =
                (1..8).map {
                    pool.submit<Int> {
                        mockMvc
                            .put(likePath(interviewee, interviewer1)) { bearer(token) }
                            .andReturn()
                            .response.status
                    }
                }
            assertThat(futures.map { it.get() }).allMatch { it == 204 }
        } finally {
            pool.shutdown()
        }

        assertThat(likeRows()).isEqualTo(1)
    }

    @Test
    fun `대상이 아닌 경우는 구분하지 않고 같은 404다`() {
        val otherRoom = insertRoom(Instant.now().minus(Duration.ofDays(3)))
        val otherRoomInterviewer = insertReservation(otherRoom, memberId("i1@example.com"), "INTERVIEWER")
        evaluate(otherRoomInterviewer, interviewee)
        val canceledInterviewer = insertReservation(room, insertMember("c@example.com", "취소한 면접관"), "INTERVIEWER")
        evaluate(canceledInterviewer, interviewee)
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", canceledInterviewer)
        val noShowInterviewer = insertReservation(room, insertMember("n@example.com", "노쇼 면접관"), "INTERVIEWER")
        evaluate(noShowInterviewer, interviewee)
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE id = ?", noShowInterviewer)
        val withdrawnInterviewer = insertReservation(room, insertMember("w@example.com", "탈퇴할 면접관"), "INTERVIEWER")
        evaluate(withdrawnInterviewer, interviewee)
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL WHERE email = 'w@example.com'")

        val cases =
            listOf(
                likePath(otherInterviewee, interviewer1), // 남의 예약
                likePath(9999L, interviewer1), // 없는 예약
                likePath(interviewer1, interviewer1), // 면접관 예약으로 부름
                likePath(interviewee, 9999L), // 없는 면접관
                likePath(interviewee, otherInterviewee), // 면접자 예약을 면접관으로 지정
                likePath(interviewee, interviewer2), // 평가표를 내지 않은 면접관
                likePath(interviewee, otherRoomInterviewer), // 다른 방의 면접관
                likePath(interviewee, canceledInterviewer),
                likePath(interviewee, noShowInterviewer),
                likePath(interviewee, withdrawnInterviewer),
            )

        val bodies =
            cases.map { path ->
                mockMvc
                    .put(path) { bearer(token) }
                    .andExpect {
                        status { isNotFound() }
                        jsonPath("$.code") { value("NOT_FOUND") }
                    }.andReturn()
                    .response.contentAsString
            }
        mockMvc.delete(cases[5]) { bearer(token) }.andExpect { status { isNotFound() } }

        assertThat(bodies.map { it.replace(Regex("\"instance\":\"[^\"]*\""), "") }.toSet()).hasSize(1)
        assertThat(likeRows()).isEqualTo(0)
    }

    @Test
    fun `내 예약이 취소됐으면 404다`() {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", interviewee)

        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `결과가 아직 열리지 않았으면 보내기도 거두기도 409 RESULT_NOT_READY다`() {
        // 면접관 2명 중 1명만 냈고 오늘 끝난 방이라 전원 제출도, 당일 24시도 아니다
        jdbc.update(
            "UPDATE interview_room SET starts_at = ? WHERE id = ?",
            Timestamp.from(EvaluationTestTimes.startOfRoomEndedToday()),
            room,
        )

        mockMvc
            .put(likePath(interviewee, interviewer1)) { bearer(token) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("RESULT_NOT_READY") }
            }
        mockMvc
            .delete(likePath(interviewee, interviewer1)) { bearer(token) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("RESULT_NOT_READY") }
            }
        assertThat(likeRows()).isEqualTo(0)
    }

    @Test
    fun `면접관 전원이 평가표를 냈으면 당일에도 보낼 수 있다`() {
        jdbc.update(
            "UPDATE interview_room SET starts_at = ? WHERE id = ?",
            Timestamp.from(EvaluationTestTimes.startOfRoomEndedToday()),
            room,
        )
        evaluate(interviewer2, interviewee)

        mockMvc.put(likePath(interviewee, interviewer2)) { bearer(token) }.andExpect { status { isNoContent() } }
    }

    @Test
    fun `받은 수는 방이 달라도 같은 면접관 회원의 것을 합치고 다른 면접관은 세지 않는다`() {
        val i1Member = memberId("i1@example.com")
        val secondRoom = insertRoom(Instant.now().minus(Duration.ofDays(5)))
        val i1InSecondRoom = insertReservation(secondRoom, i1Member, "INTERVIEWER")
        val intervieweeInSecondRoom = insertReservation(secondRoom, insertMember("s@example.com", "다른 방 면접자"), "INTERVIEWEE")

        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }
        insertLike(otherInterviewee, interviewer1)
        insertLike(intervieweeInSecondRoom, i1InSecondRoom)
        insertLike(interviewee, interviewer2)

        assertThat(likeRepository.countReceived(i1Member)).isEqualTo(3)
        assertThat(likeRepository.countReceived(memberId("i2@example.com"))).isEqualTo(1)
        assertThat(likeRepository.countReceived(memberId("me@example.com"))).isEqualTo(0)
    }

    @Test
    fun `탈퇴한 면접자가 보낸 좋아요는 받은 수에 세지 않는다`() {
        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }.andExpect { status { isNoContent() } }
        insertLike(otherInterviewee, interviewer1)
        assertThat(likeRepository.countReceived(memberId("i1@example.com"))).isEqualTo(2)

        jdbc.update("UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL WHERE email = 'me@example.com'")

        assertThat(likeRepository.countReceived(memberId("i1@example.com"))).isEqualTo(1)
    }

    @Test
    fun `결과 봉투에 회원 ID와 이메일은 나가지 않는다`() {
        mockMvc.put(likePath(interviewee, interviewer1)) { bearer(token) }

        val body =
            mockMvc
                .get(result(interviewee)) { bearer(token) }
                .andReturn()
                .response.contentAsString

        assertThat(body).contains("interviewerId", "liked").doesNotContain("i1@example.com", "memberId", "reservationId")
    }

    private fun likeRows(): Int = jdbc.queryForObject("SELECT count(*) FROM interviewer_like", Int::class.java)!!

    private fun likePath(
        reservationId: Long,
        interviewerId: Long,
    ) = "/api/v1/reservations/$reservationId/likes/$interviewerId"

    private fun result(reservationId: Long) = "/api/v1/reservations/$reservationId/result"

    private fun insertLike(
        intervieweeReservation: Long,
        interviewerReservation: Long,
    ) {
        jdbc.update(
            "INSERT INTO interviewer_like (interviewee_reservation_id, interviewer_reservation_id, created_at) VALUES (?, ?, now())",
            intervieweeReservation,
            interviewerReservation,
        )
    }

    private fun evaluate(
        interviewerReservation: Long,
        intervieweeReservation: Long,
    ) {
        val id =
            jdbc.queryForObject(
                "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, comment, created_at) " +
                    "VALUES (?, ?, NULL, now()) RETURNING id",
                Long::class.java,
                interviewerReservation,
                intervieweeReservation,
            )!!
        jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, 'SPECIFIC_EXAMPLE')", id)
        jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, 'TOO_FAST')", id)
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
