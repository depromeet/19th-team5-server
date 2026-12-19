package com.depromeet.core.auth

import com.depromeet.core.TEST_PRIVACY_VERSION
import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.email.EmailVerificationPurpose
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 같은 이메일의 요청이 동시에 와도 AUTH-04 규칙과 토큰 1회 사용이 지켜지는지 본다 (ADR-0056).
 * 쿨타임은 끄고(0초) 일일 한도 5회와 오입력 5회를 그대로 둔다. 쿨타임의 동시 요청은 [EmailVerificationApiTest]에서 본다.
 */
@Import(TestcontainersConfiguration::class, CapturingMailerConfig::class)
@SpringBootTest(properties = ["auth.email.cooldown=PT0S", "auth.email.daily-limit=5", "auth.email.fixed-code="])
@AutoConfigureMockMvc
class EmailVerificationConcurrencyTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var dataSource: javax.sql.DataSource

    @Autowired
    lateinit var mailer: CapturingMailer

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member, email_verification RESTART IDENTITY CASCADE")
        mailer.clear()
    }

    @Test
    fun `같은 이메일로 동시에 20번 보내도 일일 한도 5회만 성공하고 나머지는 429다`() {
        val statuses = concurrently(20) { post("/api/v1/auth/email-verifications", """{"email":"user@example.com","purpose":"SIGNUP"}""") }

        assertThat(statuses.count { it == 204 }).isEqualTo(5)
        assertThat(statuses.count { it == 429 }).isEqualTo(15)
        assertThat(jdbc.queryForObject("SELECT send_count_today FROM email_verification", Int::class.java)).isEqualTo(5)
        assertThat(mailer.sentCount()).isEqualTo(5)
    }

    @Test
    fun `서로 다른 이메일의 처음 발송이 동시에 와도 행은 이메일마다 하나다`() {
        val emails = (1..10).map { "u$it@example.com" }
        val statuses =
            concurrently(emails.size * 3) {
                post("/api/v1/auth/email-verifications", """{"email":"${emails[it % emails.size]}","purpose":"SIGNUP"}""")
            }

        assertThat(statuses).allMatch { it == 204 }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verification", Int::class.java)).isEqualTo(emails.size)
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT email) FROM email_verification", Int::class.java)).isEqualTo(emails.size)
    }

    @Test
    fun `틀린 코드를 동시에 20번 보내도 5번만 틀림으로 세고 나머지는 무효다`() {
        send("user@example.com")
        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))
        val wrong = if (code == "000000") "000001" else "000000"

        val codes = concurrentlyCodes(20) { confirm("user@example.com", wrong) }

        assertThat(codes.count { it == "EMAIL_CODE_MISMATCH" }).isEqualTo(5)
        assertThat(codes.count { it == "EMAIL_CODE_EXPIRED" }).isEqualTo(15)
        assertThat(jdbc.queryForObject("SELECT failed_attempts FROM email_verification", Int::class.java)).isEqualTo(5)
        // 한도를 넘긴 코드는 맞는 코드도 거절한다
        assertThat(confirm("user@example.com", code)).isEqualTo("EMAIL_CODE_EXPIRED")
    }

    @Test
    fun `맞는 코드를 동시에 10번 보내도 검증 토큰은 하나만 나온다`() {
        send("user@example.com")
        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))

        val results = concurrentlyCodes(10) { confirm("user@example.com", code) }

        assertThat(results.count { it == "OK" }).isEqualTo(1)
        assertThat(results.count { it == "EMAIL_CODE_EXPIRED" }).isEqualTo(9)
    }

    @Test
    fun `같은 검증 토큰으로 동시에 10번 가입해도 한 번만 가입된다`() {
        val token = verified("user@example.com")

        val statuses =
            concurrently(10) {
                post("/api/v1/auth/signup", """{"email":"user@example.com","password":"abcd1234!","verificationToken":"$token","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}""")
            }

        assertThat(statuses.count { it == 201 }).isEqualTo(1)
        assertThat(statuses.count { it == 400 }).isEqualTo(9)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT token_hash FROM email_verification", String::class.java)).isNull()
    }

    @Test
    fun `같은 검증 토큰으로 동시에 10번 재설정해도 한 번만 바뀐다`() {
        signupDirectly("user@example.com")
        val token = verified("user@example.com", "PASSWORD_RESET")

        val statuses =
            concurrently(10) { post("/api/v1/auth/password-reset", """{"verificationToken":"$token","newPassword":"newpass123"}""") }

        assertThat(statuses.count { it == 204 }).isEqualTo(1)
        assertThat(statuses.count { it == 400 }).isEqualTo(9)
    }

    @Test
    fun `재설정이 회원 행을 기다리는 사이 탈퇴가 커밋되면 탈퇴 상태와 지운 이메일을 되살리지 않는다`() {
        signupDirectly("user@example.com")
        val token = verified("user@example.com", "PASSWORD_RESET")
        val pool = Executors.newSingleThreadExecutor()

        dataSource.connection.use { withdrawing ->
            withdrawing.autoCommit = false
            withdrawing.createStatement().use { it.execute("SELECT id FROM member WHERE email = 'user@example.com' FOR UPDATE") }

            val reset =
                pool.submit(
                    Callable { post("/api/v1/auth/password-reset", """{"verificationToken":"$token","newPassword":"newpass123"}""") },
                )
            Thread.sleep(1_500) // 재설정이 잠금을 기다리는 상태가 되도록 한다
            withdrawing.createStatement().use {
                it.execute("UPDATE member SET email = NULL, password_hash = NULL, status = 'WITHDRAWN'")
            }
            withdrawing.commit()

            assertThat(reset.get(30, TimeUnit.SECONDS)).isEqualTo(204)
        }
        pool.shutdownNow()

        assertThat(jdbc.queryForObject("SELECT status FROM member", String::class.java)).isEqualTo("WITHDRAWN")
        assertThat(jdbc.queryForObject("SELECT email FROM member", String::class.java)).isNull()
        assertThat(jdbc.queryForObject("SELECT password_hash FROM member", String::class.java)).isNull()
    }

    // 도구

    private fun send(
        email: String,
        purpose: String = "SIGNUP",
    ) = post("/api/v1/auth/email-verifications", """{"email":"$email","purpose":"$purpose"}""")

    /** 성공이면 "OK", 아니면 응답의 에러 코드 */
    private fun confirm(
        email: String,
        code: String,
        purpose: String = "SIGNUP",
    ): String {
        val result =
            mockMvc
                .post("/api/v1/auth/email-verifications/confirm") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"email":"$email","purpose":"$purpose","code":"$code"}"""
                }.andReturn()
        if (result.response.status == 200) return "OK"
        return Regex("\"code\":\"([A-Z_]+)\"").find(result.response.contentAsString)!!.groupValues[1]
    }

    private fun verified(
        email: String,
        purpose: String = "SIGNUP",
    ): String {
        send(email, purpose)
        val code = checkNotNull(mailer.codeFor(email, EmailVerificationPurpose.valueOf(purpose)))
        val body =
            mockMvc
                .post("/api/v1/auth/email-verifications/confirm") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"email":"$email","purpose":"$purpose","code":"$code"}"""
                }.andReturn()
                .response.contentAsString
        return Regex("\"verificationToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun signupDirectly(email: String) {
        val token = verified(email)
        post("/api/v1/auth/signup", """{"email":"$email","password":"abcd1234!","verificationToken":"$token","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}""")
        jdbc.update("UPDATE email_verification SET last_sent_at = last_sent_at - interval '1 minute'")
    }

    private fun post(
        url: String,
        body: String,
    ): Int =
        mockMvc
            .post(url) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andReturn()
            .response.status

    /** 모든 스레드가 준비된 뒤 한꺼번에 시작해 요청이 실제로 겹치게 한다 */
    private fun <T> run(
        times: Int,
        call: (Int) -> T,
    ): List<T> {
        val pool = Executors.newFixedThreadPool(times)
        val ready = CountDownLatch(times)
        val go = CountDownLatch(1)
        try {
            val futures =
                (0 until times).map { i ->
                    pool.submit(
                        Callable {
                            ready.countDown()
                            go.await()
                            call(i)
                        },
                    )
                }
            ready.await(10, TimeUnit.SECONDS)
            go.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun concurrently(
        times: Int,
        call: (Int) -> Int,
    ): List<Int> = run(times, call)

    private fun concurrentlyCodes(
        times: Int,
        call: (Int) -> String,
    ): List<String> = run(times, call)
}
