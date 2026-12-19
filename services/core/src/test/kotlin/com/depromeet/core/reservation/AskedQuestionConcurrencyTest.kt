package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.reservation.service.AskedQuestionService
import com.depromeet.core.reservation.service.CreateQuestionResult
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 같은 request_id로 동시에 여러 번 CreateInterviewQuestion이 들어와도 한 건만 저장되고
 * 모든 호출이 같은 question_id를 받는다 (AIP-155).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class AskedQuestionConcurrencyTest {
    @Autowired
    lateinit var askedQuestionService: AskedQuestionService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Test
    fun `같은 request_id의 동시 요청은 한 건만 저장되고 모두 같은 ID를 받는다`() {
        jdbc.execute(
            "TRUNCATE asked_question, interview_question, evaluation_keyword, evaluation, reservation, interview_room, " +
                "refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))),
                Timestamp.from(Instant.now().minus(Duration.ofDays(1))),
            )!!
        val interviewer = insertMember("interviewer@example.com", "면접관")
        val interviewee = insertMember("interviewee@example.com", "면접자")
        reserve(room, interviewer, "INTERVIEWER")
        reserve(room, interviewee, "INTERVIEWEE")

        val requestId = UUID.randomUUID()
        val askTime = Instant.parse("2026-12-19T10:25:00Z")
        val threads = 8
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results =
            (0 until threads)
                .map {
                    pool.submit<CreateQuestionResult> {
                        ready.countDown()
                        start.await()
                        askedQuestionService.create(room, interviewer, interviewee, "동시 재시도 질문", askTime, requestId)
                    }
                }.also {
                    ready.await()
                    start.countDown()
                }.map { it.get() }
        pool.shutdown()

        assertThat(results).allMatch { it is CreateQuestionResult.Saved }
        val ids = results.map { (it as CreateQuestionResult.Saved).question.id }.toSet()
        assertThat(ids).hasSize(1)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM asked_question", Long::class.java)).isEqualTo(1L)
    }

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

    private fun reserve(
        roomId: Long,
        memberId: Long,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) VALUES (?, ?, ?, 'ATTENDED', now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
        )!!
}
