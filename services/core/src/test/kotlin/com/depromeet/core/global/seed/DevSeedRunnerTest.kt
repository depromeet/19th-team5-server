package com.depromeet.core.global.seed

import com.depromeet.core.TestcontainersConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 시험 데이터가 제약을 어기지 않고 들어가고, 다시 돌려도 같은 결과인지 본다 (docs/design/dev-seed.md) */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class DevSeedRunnerTest {
    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var passwordEncoder: PasswordEncoder

    @Autowired lateinit var clock: Clock

    @Autowired lateinit var transactionTemplate: TransactionTemplate

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, interview_question, room_request, reservation, interview_room, " +
                "experience, cover_letter, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
    }

    private fun runner() = DevSeedRunner(jdbc, passwordEncoder, clock, transactionTemplate, PASSWORD)

    private fun count(table: String) = jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java)!!

    @Test
    fun `운영자 2명과 회원 3명이 들어간다`() {
        runner().seed()

        assertThat(jdbc.queryForList("SELECT email FROM member WHERE role = 'ADMIN' ORDER BY email", String::class.java))
            .containsExactly("admin1@moing.test", "admin2@moing.test")
        assertThat(jdbc.queryForList("SELECT email FROM member WHERE role = 'MEMBER' ORDER BY email", String::class.java))
            .containsExactly("user1@moing.test", "user2@moing.test", "user3@moing.test")
        val hash = jdbc.queryForObject("SELECT password_hash FROM member WHERE email = 'user1@moing.test'", String::class.java)!!
        assertThat(passwordEncoder.matches(PASSWORD, hash)).isTrue()
    }

    @Test
    fun `다시 돌려도 계정과 데이터가 늘지 않는다`() {
        runner().seed()
        val memberIds = jdbc.queryForList("SELECT id FROM member ORDER BY id", Long::class.java)
        val tables =
            listOf(
                "member",
                "interview_room",
                "reservation",
                "evaluation",
                "interview_question",
                "room_request",
                "experience",
                "cover_letter",
            )
        val before = tables.associateWith(::count)

        runner().seed()

        assertThat(tables.associateWith(::count)).isEqualTo(before)
        assertThat(jdbc.queryForList("SELECT id FROM member ORDER BY id", Long::class.java)).isEqualTo(memberIds)
    }

    @Test
    fun `시험 예약에 알림이 생긴 뒤에도 다시 돌릴 수 있다`() {
        runner().seed()
        jdbc.update(
            "INSERT INTO notification (member_id, type, room_id, reservation_id, created_at) " +
                "SELECT member_id, 'RESULT_ARRIVED', room_id, id, now() FROM reservation",
        )

        runner().seed()

        assertThat(count("notification")).isZero()
    }

    @Test
    fun `면접권 잔액이 음수가 되지 않는다`() {
        runner().seed()

        jdbc.queryForList("SELECT id FROM member WHERE role = 'MEMBER'", Long::class.java).forEach { id ->
            val used =
                jdbc.queryForObject(
                    "SELECT count(*) FROM reservation WHERE member_id = ? AND role = 'INTERVIEWEE' AND status <> 'CANCELED'",
                    Int::class.java,
                    id,
                )!!
            val rewarded =
                jdbc.queryForObject(
                    "SELECT count(*) FROM reservation WHERE member_id = ? AND rewarded_at IS NOT NULL",
                    Int::class.java,
                    id,
                )!!
            assertThat(2 - used + rewarded).isGreaterThanOrEqualTo(1)
        }
    }

    @Test
    fun `공개 전 방은 하나뿐이고 나머지는 바로 보인다`() {
        runner().seed()

        val hidden = jdbc.queryForList("SELECT title FROM interview_room WHERE opens_at > now()", String::class.java)
        assertThat(hidden).containsExactly("[시험] 공개 전 인성면접")
    }

    @Test
    fun `비밀번호 설정이 비어 있으면 아무것도 넣지 않는다`() {
        DevSeedRunner(jdbc, passwordEncoder, clock, transactionTemplate, "").run(DefaultApplicationArguments())

        assertThat(count("member")).isZero()
    }

    @Test
    fun `이미 있는 계정도 바뀐 비밀번호로 맞춘다`() {
        DevSeedRunner(jdbc, passwordEncoder, clock, transactionTemplate, "1234").seed()
        runner().seed()

        val hash = jdbc.queryForObject("SELECT password_hash FROM member WHERE email = 'user1@moing.test'", String::class.java)!!
        assertThat(passwordEncoder.matches(PASSWORD, hash)).isTrue()
        assertThat(passwordEncoder.matches("1234", hash)).isFalse()
    }

    private companion object {
        const val PASSWORD = "test-password-1"
    }
}
