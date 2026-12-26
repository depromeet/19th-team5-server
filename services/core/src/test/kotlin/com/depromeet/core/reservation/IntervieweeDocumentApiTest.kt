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
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 설계: docs/design/evaluation.md 「서류 열람」. 방은 30분 뒤에 시작해 열람 구간(시작 1시간 전~평가 마감) 안에 있다.
 * 정확한 경계는 시각을 고정한 IntervieweeDocumentBoundaryTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class IntervieweeDocumentApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var entityManagerFactory: jakarta.persistence.EntityManagerFactory

    private lateinit var interviewerToken: String
    private lateinit var intervieweeToken: String
    private var room = 0L
    private var interviewee1 = 0L
    private var interviewee2 = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE portfolio, cover_letter, experience, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        interviewerToken = signup("interviewer@example.com")
        intervieweeToken = signup("a@example.com")
        room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        insertReservation(room, memberId("interviewer@example.com"), "INTERVIEWER")
        interviewee1 = insertReservation(room, onboard("a@example.com", "차분한 수달", "UNDER_1Y"), "INTERVIEWEE")
        interviewee2 = insertReservation(room, insertMember("b@example.com", "조용한 고래", "Y1_TO_3"), "INTERVIEWEE")
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.get(path(room)).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `면접관은 면접자마다 닉네임과 경력과 경험과 자소서를 예약 ID 순으로 본다`() {
        experience(memberId("a@example.com"), "좌석 예약 리디자인", "디자이너", "맡은 일", "2025-03-01", "2025-08-01")
        experience(memberId("a@example.com"), "최근 프로젝트", "개발", "재직 중", "2025-09-01", null)
        coverLetter(memberId("a@example.com"), "자유 형식 내용")

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].intervieweeId") { value(interviewee1.toInt()) }
                jsonPath("$.items[0].nickname") { value("차분한 수달") }
                jsonPath("$.items[0].avatarId") { value(1) }
                jsonPath("$.items[0].careerLevel") { value("UNDER_1Y") }
                jsonPath("$.items[0].experiences.length()") { value(2) }
                jsonPath("$.items[0].experiences[0].title") { value("좌석 예약 리디자인") }
                jsonPath("$.items[0].experiences[0].startMonth") { value("2025-03") }
                jsonPath("$.items[0].experiences[0].endMonth") { value("2025-08") }
                jsonPath("$.items[0].experiences[1].title") { value("최근 프로젝트") }
                jsonPath("$.items[0].experiences[1].endMonth") { value(null) }
                jsonPath("$.items[0].coverLetters[0].title") { doesNotExist() }
                jsonPath("$.items[0].coverLetters[0].content") { value("자유 형식 내용") }
                jsonPath("$.items[0].portfolios.length()") { value(0) }
                jsonPath("$.items[1].intervieweeId") { value(interviewee2.toInt()) }
                jsonPath("$.items[1].avatarId") { value(2) }
                jsonPath("$.items[1].experiences.length()") { value(0) }
                jsonPath("$.items[1].coverLetters.length()") { value(0) }
            }
    }

    @Test
    fun `완료된 포트폴리오만 나중에 올린 것 먼저 파일 이름과 크기와 읽기 링크로 나온다`() {
        val a = memberId("a@example.com")
        portfolio(a, "old.pdf", 100, "COMPLETE", Instant.now().minus(Duration.ofDays(2)))
        portfolio(a, "new.pdf", 200, "COMPLETE", Instant.now().minus(Duration.ofDays(1)))
        portfolio(a, "uploading.pdf", 300, "PENDING", null)

        val body =
            mockMvc
                .get(path(room)) { bearer(interviewerToken) }
                .andExpect {
                    status { isOk() }
                    header { string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")) }
                    jsonPath("$.items[0].portfolios.length()") { value(2) }
                    jsonPath("$.items[0].portfolios[0].fileName") { value("new.pdf") }
                    jsonPath("$.items[0].portfolios[0].sizeBytes") { value(200) }
                    jsonPath("$.items[0].portfolios[0].url") { isNotEmpty() }
                    jsonPath("$.items[0].portfolios[0].expiresAt") { isNotEmpty() }
                    jsonPath("$.items[0].portfolios[0].id") { doesNotExist() }
                    jsonPath("$.items[0].portfolios[1].fileName") { value("old.pdf") }
                    // 포트폴리오가 없는 면접자는 빈 배열이다
                    jsonPath("$.items[1].portfolios.length()") { value(0) }
                }.andReturn()
                .response.contentAsString

        assertThat(body).doesNotContain("uploading.pdf", "portfolios/$a/")
    }

    @Test
    fun `면접자 두 명이 모두 포트폴리오를 가져도 각자 자기 것만 나온다`() {
        portfolio(memberId("a@example.com"), "a1.pdf", 1, "COMPLETE", Instant.now().minus(Duration.ofHours(2)))
        portfolio(memberId("a@example.com"), "a2.pdf", 2, "COMPLETE", Instant.now().minus(Duration.ofHours(1)))
        portfolio(memberId("b@example.com"), "b1.pdf", 3, "COMPLETE", Instant.now().minus(Duration.ofHours(3)))

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                jsonPath("$.items[0].intervieweeId") { value(interviewee1.toInt()) }
                jsonPath("$.items[0].portfolios.length()") { value(2) }
                jsonPath("$.items[0].portfolios[0].fileName") { value("a2.pdf") }
                jsonPath("$.items[0].portfolios[1].fileName") { value("a1.pdf") }
                jsonPath("$.items[1].intervieweeId") { value(interviewee2.toInt()) }
                jsonPath("$.items[1].portfolios.length()") { value(1) }
                jsonPath("$.items[1].portfolios[0].fileName") { value("b1.pdf") }
                jsonPath("$.items[1].portfolios[0].sizeBytes") { value(3) }
            }
    }

    @Test
    fun `포트폴리오는 면접자 수와 상관없이 쿼리 한 번으로 읽는다`() {
        portfolio(memberId("a@example.com"), "a.pdf", 1, "COMPLETE", Instant.now())
        portfolio(memberId("b@example.com"), "b.pdf", 1, "COMPLETE", Instant.now())
        val statistics = entityManagerFactory.unwrap(org.hibernate.SessionFactory::class.java).statistics
        statistics.isStatisticsEnabled = true
        try {
            statistics.clear()
            mockMvc.get(path(room)) { bearer(interviewerToken) }.andExpect { status { isOk() } }

            val hql =
                "select p from Portfolio p where p.memberId in :memberIds and p.status = 'COMPLETE' order by p.completedAt desc, p.id desc"
            assertThat(statistics.getQueryStatistics(hql).executionCount).isEqualTo(1L)
        } finally {
            statistics.isStatisticsEnabled = false
        }
    }

    @Test
    fun `업로드 중인 포트폴리오만 있으면 빈 배열이다`() {
        portfolio(memberId("a@example.com"), "uploading.pdf", 300, "PENDING", null)

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect { jsonPath("$.items[0].portfolios.length()") { value(0) } }
    }

    @Test
    fun `서류가 하나도 없어도 면접자는 빈 배열로 나온다`() {
        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].experiences.length()") { value(0) }
            }
    }

    @Test
    fun `응답에 회원 ID와 이메일이 없다`() {
        val body =
            mockMvc
                .get(path(room)) { bearer(interviewerToken) }
                .andReturn()
                .response.contentAsString

        assertThat(body).doesNotContain("a@example.com", "b@example.com", "memberId")
    }

    @Test
    fun `면접자마다 면접자 참여 횟수와 면접관 참여 횟수를 역할별로 주고 activityLevel은 없다`() {
        // setUp의 방은 5분 전에 시작해 아직 끝나지 않았다. a는 끝난 방에서 면접자 1번, 면접관 1번 참여했다
        val a = memberId("a@example.com")
        insertReservation(insertRoom(startsAt = Instant.now().minus(Duration.ofHours(3))), a, "INTERVIEWEE")
        insertReservation(insertRoom(startsAt = Instant.now().minus(Duration.ofHours(4))), a, "INTERVIEWER")
        jdbc.update("UPDATE reservation SET status = 'ATTENDED' WHERE member_id = ? AND room_id <> ?", a, room)

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                jsonPath("$.items[0].intervieweeCount") { value(1) }
                jsonPath("$.items[0].interviewerCount") { value(1) }
                jsonPath("$.items[1].intervieweeCount") { value(0) }
                jsonPath("$.items[1].interviewerCount") { value(0) }
                jsonPath("$.items[0].activityLevel") { doesNotExist() }
            }
    }

    @Test
    fun `취소된 면접자와 탈퇴한 면접자는 빠진다`() {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", interviewee1)
        jdbc.update(
            "UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL, career_level = NULL, email = NULL, password_hash = NULL WHERE email = 'b@example.com'",
        )

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    @Test
    fun `다른 방 면접자의 서류는 섞이지 않는다`() {
        val other = insertRoom(Instant.now().minus(Duration.ofMinutes(5)))
        insertReservation(other, insertMember("c@example.com", "다른 방 면접자", "OVER_3Y"), "INTERVIEWEE")

        val body =
            mockMvc
                .get(path(room)) { bearer(interviewerToken) }
                .andReturn()
                .response.contentAsString

        assertThat(body).doesNotContain("다른 방 면접자")
    }

    @Test
    fun `면접자와 이 방과 상관없는 회원은 403이다`() {
        val stranger = signup("stranger@example.com")

        mockMvc.get(path(room)) { bearer(intervieweeToken) }.andExpect { status { isForbidden() } }
        mockMvc.get(path(room)) { bearer(stranger) }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `취소된 면접관 예약은 403이다`() {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE role = 'INTERVIEWER'")

        mockMvc.get(path(room)) { bearer(interviewerToken) }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `없는 방은 404다`() {
        mockMvc.get(path(9999)) { bearer(interviewerToken) }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `대기실 오픈(예약 시각) 전이면 409 DOCUMENTS_NOT_OPEN`() {
        jdbc.update(
            "UPDATE interview_room SET starts_at = ? WHERE id = ?",
            Timestamp.from(Instant.now().plus(Duration.ofMinutes(10))),
            room,
        )

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("DOCUMENTS_NOT_OPEN") }
            }
    }

    @Test
    fun `평가 마감이 지나면 409 DOCUMENTS_NOT_OPEN`() {
        jdbc.update(
            "UPDATE interview_room SET starts_at = ?, opens_at = ? WHERE id = ?",
            Timestamp.from(Instant.now().minus(Duration.ofDays(2))),
            Timestamp.from(Instant.now().minus(Duration.ofDays(3))),
            room,
        )

        mockMvc
            .get(path(room)) { bearer(interviewerToken) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("DOCUMENTS_NOT_OPEN") }
            }
    }

    @Test
    fun `이 방 면접관이 아니면 시간이 밖이어도 403이 먼저다`() {
        jdbc.update("UPDATE interview_room SET starts_at = ? WHERE id = ?", Timestamp.from(Instant.now().plus(Duration.ofDays(1))), room)

        mockMvc.get(path(room)) { bearer(intervieweeToken) }.andExpect { status { isForbidden() } }
    }

    private fun path(roomId: Long) = "/api/v1/interview-rooms/$roomId/interviewees"

    private fun experience(
        memberId: Long,
        title: String,
        role: String,
        description: String,
        start: String,
        end: String?,
    ) {
        jdbc.update(
            "INSERT INTO experience (member_id, title, role, description, start_month, end_month, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?::date, ?::date, now(), now())",
            memberId,
            title,
            role,
            description,
            start,
            end,
        )
    }

    private fun portfolio(
        memberId: Long,
        fileName: String,
        sizeBytes: Long,
        status: String,
        completedAt: Instant?,
    ) {
        jdbc.update(
            "INSERT INTO portfolio (member_id, file_name, size_bytes, object_key, status, expires_at, created_at, completed_at) " +
                "VALUES (?, ?, ?, ?, ?, now() + interval '1 day', now(), ?)",
            memberId,
            fileName,
            sizeBytes,
            "portfolios/${java.util.UUID.randomUUID()}.pdf",
            status,
            completedAt?.let { Timestamp.from(it) },
        )
    }

    private fun coverLetter(
        memberId: Long,
        content: String,
    ) {
        jdbc.update(
            "INSERT INTO cover_letter (member_id, content, created_at, updated_at) VALUES (?, ?, now(), now())",
            memberId,
            content,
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

    /** 가입한 회원에게 닉네임과 경력 구분을 채운다 */
    private fun onboard(
        email: String,
        nickname: String,
        careerLevel: String,
    ): Long {
        jdbc.update("UPDATE member SET nickname = ?, avatar_id = 1, career_level = ? WHERE email = ?", nickname, careerLevel, email)
        return memberId(email)
    }

    private fun insertMember(
        email: String,
        nickname: String,
        careerLevel: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 2, ?, now(), now()) RETURNING id",
            Long::class.java,
            email,
            nickname,
            careerLevel,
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
