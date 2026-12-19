package com.depromeet.core.member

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

/** V2 제약을 DB에 직접 넣어 확인한다. 설계: docs/design/member.md 「데이터」 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class MemberSchemaTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @Test
    fun `닉네임과 아바타는 함께 있거나 함께 없다`() {
        assertThatThrownBy { insert(nickname = "노을") }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insert(avatarId = 1) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { insert(email = "a@example.com", nickname = "노을", avatarId = 1, careerLevel = "UNDER_1Y") }
            .doesNotThrowAnyException()
    }

    @Test
    fun `경력 구분은 비워 둔 채 닉네임과 아바타만 저장할 수 있다`() {
        assertThatCode { insert(email = "b@example.com", nickname = "노을", avatarId = 1, careerLevel = null) }
            .doesNotThrowAnyException()
    }

    @Test
    fun `경력과 아바타는 정해진 값만 들어간다`() {
        assertThatThrownBy { insert(nickname = "노을", avatarId = 1, careerLevel = "SENIOR") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insert(nickname = "노을", avatarId = 3, careerLevel = "UNDER_1Y") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `경고 횟수는 음수가 될 수 없다`() {
        insert()
        assertThatThrownBy { jdbc.update("UPDATE member SET warning_count = -1") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `탈퇴가 아니면 이메일과 비밀번호 해시가 있어야 한다`() {
        assertThatThrownBy { insert(email = null) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatThrownBy { insert(passwordHash = null) }.isInstanceOf(DataIntegrityViolationException::class.java)
        assertThatCode { insert(email = null, passwordHash = null, status = "WITHDRAWN") }.doesNotThrowAnyException()
    }

    @Test
    fun `탈퇴 회원 여럿의 이메일이 NULL이어도 된다`() {
        insert(email = null, passwordHash = null, status = "WITHDRAWN")
        assertThatCode { insert(email = null, passwordHash = null, status = "WITHDRAWN") }.doesNotThrowAnyException()
    }

    @Test
    fun `닉네임은 코드 포인트 61개부터 저장되지 않는다`() {
        assertThatCode { insert(email = "a@example.com", nickname = "가".repeat(60), avatarId = 1, careerLevel = "UNDER_1Y") }
            .doesNotThrowAnyException()
        assertThatThrownBy { insert(email = "b@example.com", nickname = "가".repeat(61), avatarId = 1, careerLevel = "UNDER_1Y") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    private fun insert(
        email: String? = "user@example.com",
        passwordHash: String? = "{bcrypt}hash",
        status: String = "ACTIVE",
        nickname: String? = null,
        avatarId: Int? = null,
        careerLevel: String? = null,
    ) {
        jdbc.update(
            """
            INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at)
            VALUES (?, ?, 'MEMBER', ?, ?, ?, ?, now(), now())
            """,
            email,
            passwordHash,
            status,
            nickname,
            avatarId,
            careerLevel,
        )
    }
}
