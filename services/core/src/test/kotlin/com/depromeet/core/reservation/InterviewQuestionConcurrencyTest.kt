package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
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
import org.springframework.test.web.servlet.put
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 같은 면접관이 두 탭에서 동시에 저장해도 목록이 뒤섞이지 않는다. 내 면접관 예약 행을 잠그고 지웠다 넣기 때문에
 * 끝난 뒤에는 둘 중 나중에 들어간 저장 한 벌만 남는다 (docs/design/question.md 「동시 저장」).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class InterviewQuestionConcurrencyTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Test
    fun `같은 면접관의 동시 저장은 한 벌만 남고 순서에 빈틈이 없다`() {
        jdbc.execute(
            "TRUNCATE interview_question, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        val token = signup("interviewer@example.com", "abcd1234!")
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                Timestamp.from(Instant.now().plus(Duration.ofMinutes(30))),
                Timestamp.from(Instant.now().minus(Duration.ofDays(1))),
            )!!
        val interviewerMember = jdbc.queryForObject("SELECT id FROM member WHERE email = 'interviewer@example.com'", Long::class.java)!!
        reserve(room, interviewerMember, "INTERVIEWER")
        val intervieweeMember =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                    "VALUES ('a@example.com', '{bcrypt}h', 'MEMBER', 'ACTIVE', '차분한 수달', 1, 'UNDER_1Y', now(), now()) RETURNING id",
                Long::class.java,
            )!!
        val target = reserve(room, intervieweeMember, "INTERVIEWEE")

        val threads = 8
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val statuses =
            (0 until threads)
                .map { worker ->
                    pool.submit<Int> {
                        ready.countDown()
                        start.await()
                        val items = (0..2).joinToString(",") { """{"question":"작업$worker-$it","intent":"의도"}""" }
                        mockMvc
                            .put("/api/v1/interview-rooms/$room/interviewees/$target/questions") {
                                header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                                contentType = MediaType.APPLICATION_JSON
                                content = """{"items":[$items]}"""
                            }.andReturn()
                            .response.status
                    }
                }.also {
                    ready.await()
                    start.countDown()
                }.map { it.get() }
        pool.shutdown()

        assertThat(statuses).allMatch { it == 200 }
        val rows = jdbc.queryForList("SELECT position, question FROM interview_question ORDER BY position")
        assertThat(rows.map { it["position"] }).containsExactly(0, 1, 2)
        // 세 질문이 모두 같은 저장 작업에서 나왔다
        assertThat(rows.map { (it["question"] as String).substringBefore("-") }.toSet()).hasSize(1)
    }

    private fun reserve(
        roomId: Long,
        memberId: Long,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) VALUES (?, ?, ?, 'RESERVED', now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
        )!!

    private fun signup(
        email: String,
        password: String,
    ): String {
        val response =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email, password)
                }.andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(response)!!.groupValues[1]
    }
}
