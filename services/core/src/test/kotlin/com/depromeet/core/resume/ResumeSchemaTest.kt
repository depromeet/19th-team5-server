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

/** V3·V8·V11 제약을 DB에 직접 넣어 확인한다. 설계: docs/design/resume.md 「테스트 · 스키마」 */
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
    fun `자소서 본문은 코드 포인트 15001개부터 저장되지 않는다`() {
        assertThatCode { insertCoverLetter(content = "가".repeat(15000)) }.doesNotThrowAnyException()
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

    @Test
    fun `포트폴리오 상태는 PENDING과 COMPLETE만 된다`() {
        assertThatCode { insertPortfolio(status = "PENDING") }.doesNotThrowAnyException()
        assertThatCode { insertPortfolio(status = "COMPLETE", completedAt = "now()") }.doesNotThrowAnyException()
        assertThatThrownBy { insertPortfolio(status = "DONE") }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `포트폴리오 완료 시각은 COMPLETE일 때만 있다`() {
        assertThatThrownBy { insertPortfolio(status = "COMPLETE", completedAt = null) }
            .isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insertPortfolio(status = "PENDING", completedAt = "now()") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `포트폴리오 객체 키는 겹칠 수 없다`() {
        insertPortfolio(objectKey = "portfolios/1/same.pdf")
        assertThatThrownBy { insertPortfolio(objectKey = "portfolios/1/same.pdf") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `없는 회원의 포트폴리오는 저장되지 않는다`() {
        assertThatThrownBy { insertPortfolio(owner = memberId + 100) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `포트폴리오 파일 이름은 255자까지 저장된다`() {
        assertThatCode { insertPortfolio(fileName = "가".repeat(255)) }.doesNotThrowAnyException()
        assertThatThrownBy { insertPortfolio(fileName = "가".repeat(256)) }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    private fun insertPortfolio(
        owner: Long = memberId,
        fileName: String = "이력.pdf",
        status: String = "PENDING",
        completedAt: String? = if (status == "COMPLETE") "now()" else null,
        objectKey: String = "portfolios/$owner/${java.util.UUID.randomUUID()}.pdf",
    ) {
        // completedAt은 SQL 식(now())이나 null만 받는 테스트 전용 인자다
        jdbc.update(
            """
            INSERT INTO portfolio (member_id, file_name, size_bytes, object_key, status, expires_at, created_at, completed_at)
            VALUES (?, ?, 1024, ?, ?, now() + interval '15 minutes', now(), ${completedAt ?: "NULL"})
            """,
            owner,
            fileName,
            objectKey,
            status,
        )
    }

    private fun insertCoverLetter(
        owner: Long = memberId,
        content: String = "본문",
    ) {
        jdbc.update(
            "INSERT INTO cover_letter (member_id, content, created_at, updated_at) VALUES (?, ?, now(), now())",
            owner,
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
