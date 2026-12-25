package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.resume.storage.FakePortfolioStorage
import com.depromeet.core.resume.storage.FakePortfolioStorageConfig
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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 읽기 링크를 만들지 못한 포트폴리오는 목록에서만 빠지고 나머지 서류는 그대로 나온다.
 * 저장소를 가짜로 바꿔 특정 파일의 링크 발급만 실패시킨다. 설계: docs/design/evaluation.md 「서류 열람」.
 */
@Import(TestcontainersConfiguration::class, FakePortfolioStorageConfig::class)
@SpringBootTest
@AutoConfigureMockMvc
class IntervieweeDocumentPortfolioLinkTest {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var storage: FakePortfolioStorage

    private lateinit var interviewerToken: String
    private var room = 0L
    private var intervieweeId = 0L

    @BeforeEach
    fun setUp() {
        storage.reset()
        jdbc.execute(
            "TRUNCATE portfolio, cover_letter, experience, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        interviewerToken = signup("interviewer@example.com")
        val startsAt = Instant.now().minus(Duration.ofMinutes(5))
        room = insertRoom(startsAt)
        insertReservation(room, memberId("interviewer@example.com"), "INTERVIEWER")
        val member = insertMember("a@example.com")
        intervieweeId = insertReservation(room, member, "INTERVIEWEE")
        jdbc.update(
            "INSERT INTO cover_letter (member_id, content, created_at, updated_at) VALUES (?, '자기소개서', now(), now())",
            member,
        )
    }

    @Test
    fun `링크를 만들지 못한 포트폴리오만 빠지고 나머지 포트폴리오와 서류는 그대로 나온다`() {
        val member = memberId("a@example.com")
        storage.put("portfolios/$member/ok.pdf", "%PDF-".toByteArray())
        portfolio(member, "ok.pdf", "portfolios/$member/ok.pdf", Instant.now().minus(Duration.ofHours(2)))
        portfolio(member, "broken.pdf", "portfolios/broken.pdf", Instant.now().minus(Duration.ofHours(1)))
        storage.failingDownloadKeys += "portfolios/broken.pdf"

        val body =
            mockMvc
                .get("/api/v1/interview-rooms/$room/interviewees") { header(HttpHeaders.AUTHORIZATION, "Bearer $interviewerToken") }
                .andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].intervieweeId") { value(intervieweeId.toInt()) }
                    jsonPath("$.items[0].coverLetters[0].content") { value("자기소개서") }
                    jsonPath("$.items[0].portfolios.length()") { value(1) }
                    jsonPath("$.items[0].portfolios[0].fileName") { value("ok.pdf") }
                    jsonPath("$.items[0].portfolios[0].url") { isNotEmpty() }
                }.andReturn()
                .response.contentAsString

        assertThat(body).doesNotContain("broken.pdf", "portfolios/$member/")
        assertThat(storage.objects).doesNotContainKey("portfolios/$member/ok.pdf")
        assertThat(storage.objects).hasSize(1)
    }

    @Test
    fun `시작 전 자유방은 마감이 없어도 읽기 링크를 준다`() {
        jdbc.update("UPDATE interview_room SET schedule_type = 'ON_DEMAND', starts_at = NULL WHERE id = ?", room)
        portfolio(memberId("a@example.com"), "포트폴리오.pdf", "portfolios/on-demand.pdf", Instant.now())

        mockMvc
            .get("/api/v1/interview-rooms/$room/interviewees") { header(HttpHeaders.AUTHORIZATION, "Bearer $interviewerToken") }
            .andExpect { jsonPath("$.items[0].portfolios.length()") { value(1) } }
    }

    private fun portfolio(
        memberId: Long,
        fileName: String,
        objectKey: String,
        completedAt: Instant,
    ) {
        jdbc.update(
            "INSERT INTO portfolio (member_id, file_name, size_bytes, object_key, status, expires_at, created_at, completed_at) " +
                "VALUES (?, ?, 100, ?, 'COMPLETE', now() + interval '1 day', now(), ?)",
            memberId,
            fileName,
            objectKey,
            Timestamp.from(completedAt),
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
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', '차분한 수달', 1, 'UNDER_1Y', now(), now()) RETURNING id",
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
}
