package com.depromeet.core.resume

import com.depromeet.core.TestcontainersConfiguration
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate

/** V3·V8 제약을 DB에 직접 넣어 확인한다. 설계: docs/design/resume.md 「테스트 · 스키마」 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ResumeSchemaTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    private var memberId: Long = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        memberId =
            jdbc.queryForObject(
                """
                INSERT INTO member (email, password_hash, role, status, created_at, updated_at)
                VALUES ('user@example.com', '{bcrypt}hash', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id
                """,
                Long::class.java,
            )!!
    }

    @Test
    fun `시작 월은 1일이어야 한다`() {
        assertThatThrownBy { insert(start = "2024-03-15") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `종료 월은 시작 월보다 앞일 수 없고 같은 달은 된다`() {
        assertThatThrownBy { insert(start = "2024-03-01", end = "2024-02-01") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insert(start = "2024-03-01", end = "2024-04-15") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { insert(start = "2024-03-01", end = "2024-03-01") }.doesNotThrowAnyException()
    }

    @Test
    fun `내용은 코드 포인트 7001개부터 저장되지 않는다`() {
        assertThatCode { insert(description = "가".repeat(7000)) }.doesNotThrowAnyException()
        assertThatThrownBy { insert(description = "가".repeat(7001)) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `없는 회원의 경험은 저장되지 않는다`() {
        assertThatThrownBy { insert(owner = memberId + 100) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `자소서 제목은 코드 포인트 501개부터, 본문은 15001개부터 저장되지 않는다`() {
        assertThatCode { insertCoverLetter(title = "가".repeat(500), content = "가".repeat(15000)) }.doesNotThrowAnyException()
        assertThatThrownBy { insertCoverLetter(title = "가".repeat(501)) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertCoverLetter(content = "가".repeat(15001)) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `없는 회원의 자소서는 저장되지 않는다`() {
        assertThatThrownBy { insertCoverLetter(owner = memberId + 100) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `한 회원이 자소서를 여러 개 가질 수 있다`() {
        assertThatCode {
            repeat(4) { insertCoverLetter() }
        }.doesNotThrowAnyException()
    }

    private fun insertCoverLetter(
        owner: Long = memberId,
        title: String = "제목",
        content: String = "본문",
    ) {
        jdbc.update(
            "INSERT INTO cover_letter (member_id, title, content, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
            owner,
            title,
            content,
        )
    }

    private fun insert(
        owner: Long = memberId,
        description: String = "내용",
        start: String = "2024-03-01",
        end: String? = null,
    ) {
        jdbc.update(
            """
            INSERT INTO experience (member_id, title, role, description, start_month, end_month, created_at, updated_at)
            VALUES (?, '제목', '역할', ?, CAST(? AS DATE), CAST(? AS DATE), now(), now())
            """,
            owner,
            description,
            start,
            end,
        )
    }
}
