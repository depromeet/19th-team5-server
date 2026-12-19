package com.depromeet.core.auth

import com.depromeet.core.TEST_PRIVACY_VERSION
import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.email.EmailCodeMailer
import com.depromeet.core.auth.email.EmailVerificationPurpose
import com.depromeet.core.member.service.MemberService
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.util.concurrent.ConcurrentHashMap

/** 메일 대신 코드를 모아 두는 테스트용 발송기. 메일은 커밋 뒤 다른 스레드에서 나가므로 기다려서 읽는다 */
class CapturingMailer : EmailCodeMailer {
    private val sent = ConcurrentHashMap<String, String>()
    private val total = java.util.concurrent.atomic.AtomicInteger()

    override fun send(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    ) {
        sent["$email|$purpose"] = code
        total.incrementAndGet()
    }

    fun clear() {
        sent.clear()
        total.set(0)
    }

    /** 지금까지 나간 메일 수. 메일은 커밋 뒤 다른 스레드에서 나가므로 잠깐 기다려 센다 */
    fun sentCount(): Int {
        Thread.sleep(500)
        return total.get()
    }

    fun codeFor(
        email: String,
        purpose: EmailVerificationPurpose,
    ): String? {
        repeat(40) {
            sent["$email|$purpose"]?.let { return it }
            Thread.sleep(50)
        }
        return null
    }
}

@TestConfiguration(proxyBeanMethods = false)
class CapturingMailerConfig {
    @Bean
    @Primary
    fun capturingMailer(): CapturingMailer = CapturingMailer()
}

/**
 * 이메일 인증코드 규칙(AUTH-04)과 검증 토큰, 가입·비밀번호 재설정 연결 (docs/design/auth.md 「이메일 인증」).
 * 다른 테스트와 달리 쿨타임 60초, 일일 한도 5회, 랜덤 코드를 그대로 쓴다.
 */
@Import(TestcontainersConfiguration::class, CapturingMailerConfig::class)
@SpringBootTest(
    properties = [
        "auth.email.cooldown=PT60S",
        "auth.email.daily-limit=5",
        "auth.email.fixed-code=",
    ],
)
@AutoConfigureMockMvc
class EmailVerificationApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var mailer: CapturingMailer

    @Autowired
    lateinit var memberService: MemberService

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member, email_verification RESTART IDENTITY CASCADE")
        mailer.clear()
    }

    // 발송

    @Test
    fun `코드를 보내면 204이고 메일로 6자리 코드가 가며 DB에는 해시만 저장한다`() {
        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }

        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))
        assertThat(code).matches("\\d{6}")
        val stored = jdbc.queryForObject("SELECT code_hash FROM email_verification", String::class.java)!!
        assertThat(stored).hasSize(64).doesNotContain(code)
    }

    @Test
    fun `이메일은 소문자로 바꿔 다룬다`() {
        send("User@Example.COM", "SIGNUP").andExpect { status { isNoContent() } }

        assertThat(jdbc.queryForObject("SELECT email FROM email_verification", String::class.java)).isEqualTo("user@example.com")
        confirm("USER@example.com", "SIGNUP", checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP)))
            .andExpect { status { isOk() } }
    }

    @Test
    fun `쿨타임 60초 안에 다시 보내면 429 EMAIL_CODE_COOLDOWN과 Retry-After를 준다`() {
        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }

        send("user@example.com", "SIGNUP").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("EMAIL_CODE_COOLDOWN") }
        }
        val retryAfter =
            send("user@example.com", "SIGNUP")
                .andReturn()
                .response
                .getHeader(HttpHeaders.RETRY_AFTER)!!
                .toLong()
        assertThat(retryAfter).isBetween(1L, 60L)
    }

    @Test
    fun `같은 이메일로 동시에 10번 보내도 쿨타임 때문에 한 번만 성공하고 메일도 한 통이다`() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(10)
        val ready = java.util.concurrent.CountDownLatch(10)
        val go = java.util.concurrent.CountDownLatch(1)
        val statuses =
            try {
                val futures =
                    (1..10).map {
                        pool.submit(
                            java.util.concurrent.Callable {
                                ready.countDown()
                                go.await()
                                send("user@example.com", "SIGNUP").andReturn().response.status
                            },
                        )
                    }
                ready.await()
                go.countDown()
                futures.map { it.get() }
            } finally {
                pool.shutdownNow()
            }

        assertThat(statuses.count { it == 204 }).isEqualTo(1)
        assertThat(statuses.count { it == 429 }).isEqualTo(9)
        assertThat(jdbc.queryForObject("SELECT send_count_today FROM email_verification", Int::class.java)).isEqualTo(1)
        assertThat(mailer.sentCount()).isEqualTo(1)
    }

    @Test
    fun `쿨타임이 지나면 다시 보낼 수 있고 이전 코드는 무효가 된다`() {
        send("user@example.com", "SIGNUP")
        val first = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))
        mailer.clear()
        expireCooldown()

        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }
        val second = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))

        if (first != second) {
            confirm("user@example.com", "SIGNUP", first).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("EMAIL_CODE_MISMATCH") }
            }
        }
        confirm("user@example.com", "SIGNUP", second).andExpect { status { isOk() } }
    }

    @Test
    fun `이메일·용도별 하루 5회를 넘기면 429 EMAIL_CODE_DAILY_LIMIT이다`() {
        repeat(5) {
            send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }
            expireCooldown()
        }

        send("user@example.com", "SIGNUP").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("EMAIL_CODE_DAILY_LIMIT") }
        }
        // 용도가 다르면 따로 센다
        send("user@example.com", "PASSWORD_RESET").andExpect { status { isNoContent() } }
    }

    @Test
    fun `날짜가 바뀌면 일일 발송 횟수가 다시 시작한다`() {
        repeat(5) {
            send("user@example.com", "SIGNUP")
            expireCooldown()
        }
        jdbc.update("UPDATE email_verification SET send_day = send_day - 1")

        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }
    }

    @Test
    fun `형식이 틀린 요청은 400 INVALID_REQUEST다`() {
        send("not-an-email", "SIGNUP").andExpect { status { isBadRequest() } }
        send("user@example.com", "UNKNOWN").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        confirm("user@example.com", "SIGNUP", "12345").andExpect { status { isBadRequest() } }
        confirm("user@example.com", "SIGNUP", "abcdef").andExpect { status { isBadRequest() } }
    }

    // 계정 존재 여부

    @Test
    fun `이미 가입한 이메일로 SIGNUP을 보내도 같은 204이고 메일만 가지 않는다`() {
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)

        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }

        assertThat(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP)).isNull()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verification", Int::class.java)).isEqualTo(1)
        // 코드를 받지 못했으므로 쿨타임, 오입력은 가입된 이메일과 똑같이 센다
        send("user@example.com", "SIGNUP").andExpect { status { isTooManyRequests() } }
        confirm("user@example.com", "SIGNUP", "000000").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_MISMATCH") }
        }
    }

    @Test
    fun `가입하지 않은 이메일로 PASSWORD_RESET을 보내도 같은 204이고 메일만 가지 않는다`() {
        send("nobody@example.com", "PASSWORD_RESET").andExpect { status { isNoContent() } }

        assertThat(mailer.codeFor("nobody@example.com", EmailVerificationPurpose.PASSWORD_RESET)).isNull()
        confirm("nobody@example.com", "PASSWORD_RESET", "000000").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_MISMATCH") }
        }
    }

    // 확인

    @Test
    fun `코드가 맞으면 검증 토큰을 주고 DB에는 토큰 해시만 저장한다`() {
        send("user@example.com", "SIGNUP")
        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))

        val body =
            confirm("user@example.com", "SIGNUP", code)
                .andExpect {
                    status { isOk() }
                    jsonPath("$.expiresIn") { value(600) }
                }.andReturn()
                .response.contentAsString
        val token = Regex("\"verificationToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]

        val stored = jdbc.queryForObject("SELECT token_hash FROM email_verification", String::class.java)!!
        assertThat(stored).hasSize(64).isNotEqualTo(token)
        // 같은 코드로 다시 확인할 수 없다
        confirm("user@example.com", "SIGNUP", code).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_EXPIRED") }
        }
    }

    @Test
    fun `보낸 적 없는 이메일과 만료된 코드는 400 EMAIL_CODE_EXPIRED다`() {
        confirm("user@example.com", "SIGNUP", "123456").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_EXPIRED") }
        }

        send("user@example.com", "SIGNUP")
        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))
        jdbc.update("UPDATE email_verification SET code_expires_at = now() - interval '1 second'")

        confirm("user@example.com", "SIGNUP", code).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_EXPIRED") }
        }
    }

    @Test
    fun `5번 틀리면 그 코드는 무효라 맞는 코드도 거절하고 다시 보내야 한다`() {
        send("user@example.com", "SIGNUP")
        val code = checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP))
        val wrong = if (code == "000000") "000001" else "000000"

        repeat(5) {
            confirm("user@example.com", "SIGNUP", wrong).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("EMAIL_CODE_MISMATCH") }
            }
        }
        assertThat(jdbc.queryForObject("SELECT failed_attempts FROM email_verification", Int::class.java)).isEqualTo(5)

        confirm("user@example.com", "SIGNUP", code).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("EMAIL_CODE_EXPIRED") }
        }

        // 다시 보내면 횟수가 0으로 돌아가 새 코드로 인증할 수 있다
        mailer.clear()
        expireCooldown()
        send("user@example.com", "SIGNUP").andExpect { status { isNoContent() } }
        assertThat(jdbc.queryForObject("SELECT failed_attempts FROM email_verification", Int::class.java)).isZero()
        confirm("user@example.com", "SIGNUP", checkNotNull(mailer.codeFor("user@example.com", EmailVerificationPurpose.SIGNUP)))
            .andExpect { status { isOk() } }
    }

    // 가입

    @Test
    fun `검증 토큰으로 가입하면 201이고 같은 토큰은 다시 쓸 수 없다`() {
        val token = verified("user@example.com", "SIGNUP")

        signup("user@example.com", "abcd1234!", token).andExpect { status { isCreated() } }

        signup("other@example.com", "abcd1234!", token).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
        assertThat(jdbc.queryForObject("SELECT token_hash FROM email_verification", String::class.java)).isNull()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `토큰이 없거나 다른 이메일의 토큰이면 가입할 수 없고 토큰은 소비되지 않는다`() {
        val token = verified("user@example.com", "SIGNUP")

        signup("other@example.com", "abcd1234!", token).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
        signup("user@example.com", "abcd1234!", "never-issued-token").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)).isZero()

        signup("user@example.com", "abcd1234!", token).andExpect { status { isCreated() } }
    }

    @Test
    fun `토큰이 없는 가입 요청은 400 INVALID_REQUEST다`() {
        mockMvc
            .post("/api/v1/auth/signup") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"email":"user@example.com","password":"abcd1234!","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
                jsonPath("$.invalidParams[0].name") { value("verificationToken") }
            }
    }

    @Test
    fun `용도가 다른 토큰이나 만료된 토큰으로는 가입할 수 없다`() {
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)
        val reset = verified("user@example.com", "PASSWORD_RESET")
        signup("user@example.com", "abcd1234!", reset).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }

        val token = verified("other@example.com", "SIGNUP")
        jdbc.update("UPDATE email_verification SET token_expires_at = now() - interval '1 second' WHERE email = 'other@example.com'")
        signup("other@example.com", "abcd1234!", token).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
    }

    @Test
    fun `비밀번호 규칙을 어기면 400 INVALID_PASSWORD_FORMAT이고 토큰은 소비되지 않는다`() {
        val token = verified("user@example.com", "SIGNUP")

        signup("user@example.com", "abcdefgh", token).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_PASSWORD_FORMAT") }
        }

        signup("user@example.com", "abcd1234!", token).andExpect { status { isCreated() } }
    }

    @Test
    fun `이미 가입된 이메일이면 409 DUPLICATE_EMAIL이고 토큰은 소비되지 않는다`() {
        val token = verified("user@example.com", "SIGNUP")
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)

        signup("user@example.com", "abcd1234!", token).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DUPLICATE_EMAIL") }
        }

        assertThat(jdbc.queryForObject("SELECT token_hash FROM email_verification", String::class.java)).isNotNull()
    }

    // 비밀번호 재설정

    @Test
    fun `재설정하면 새 비밀번호로 로그인되고 모든 기기가 로그아웃되며 새 토큰은 주지 않는다`() {
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)
        login("user@example.com", "abcd1234!").andExpect { status { isOk() } }
        login("user@example.com", "abcd1234!").andExpect { status { isOk() } }
        val before = jdbc.queryForObject("SELECT count(*) FROM refresh_token", Int::class.java)
        val token = verified("user@example.com", "PASSWORD_RESET")

        reset(token, "newpass123").andExpect {
            status { isNoContent() }
            header { string(HttpHeaders.SET_COOKIE, containsString("refresh_token=;")) }
            header { string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")) }
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token", Int::class.java)).isEqualTo(before)
        assertThat(
            jdbc.queryForList("SELECT revoke_reason FROM refresh_token WHERE revoked_at IS NOT NULL", String::class.java),
        ).hasSize(before!!).allMatch { it == "PASSWORD_CHANGED" }
        login("user@example.com", "newpass123").andExpect { status { isOk() } }
        login("user@example.com", "abcd1234!").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("INVALID_CREDENTIALS") }
        }
        // 토큰은 한 번만 쓴다
        reset(token, "another123").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
    }

    @Test
    fun `재설정의 새 비밀번호가 규칙을 어기면 400이고 토큰은 소비되지 않는다`() {
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)
        val token = verified("user@example.com", "PASSWORD_RESET")

        reset(token, "short1").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_PASSWORD_FORMAT") }
        }

        reset(token, "newpass123").andExpect { status { isNoContent() } }
    }

    @Test
    fun `가입 용도 토큰으로는 재설정할 수 없다`() {
        val token = verified("user@example.com", "SIGNUP")
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)

        reset(token, "newpass123").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VERIFICATION_TOKEN_INVALID") }
        }
        login("user@example.com", "abcd1234!").andExpect { status { isOk() } }
    }

    @Test
    fun `인증 뒤 탈퇴한 회원의 재설정 토큰은 아무것도 바꾸지 않고 같은 204다`() {
        // 인증을 마친 뒤 재설정 전에 탈퇴한 경우다
        memberService.signup("user@example.com", "abcd1234!", TEST_PRIVACY_VERSION)
        val token = verified("user@example.com", "PASSWORD_RESET")
        jdbc.update("UPDATE member SET email = NULL, password_hash = NULL, status = 'WITHDRAWN'")

        reset(token, "newpass123").andExpect { status { isNoContent() } }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM member WHERE password_hash IS NOT NULL", Int::class.java)).isZero()
    }

    // 도구

    private fun send(
        email: String,
        purpose: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/email-verifications") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","purpose":"$purpose"}"""
        }

    private fun confirm(
        email: String,
        purpose: String,
        code: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/email-verifications/confirm") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","purpose":"$purpose","code":"$code"}"""
        }

    /**
     * 발송 → 메일로 간 코드 → 확인까지 해서 검증 토큰을 받는다.
     * 메일은 용도와 가입 여부가 맞을 때만 간다. SIGNUP은 가입 전, PASSWORD_RESET은 가입 뒤에 불러야 한다.
     */
    private fun verified(
        email: String,
        purpose: String,
    ): String {
        expireCooldown()
        send(email, purpose).andExpect { status { isNoContent() } }
        val code = checkNotNull(mailer.codeFor(email, EmailVerificationPurpose.valueOf(purpose))) { "메일이 오지 않았다: $email $purpose" }
        val body =
            confirm(email, purpose, code)
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"verificationToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun signup(
        email: String,
        password: String,
        token: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/signup") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","password":"$password","verificationToken":"$token","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}"""
        }

    private fun reset(
        token: String,
        newPassword: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/password-reset") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"verificationToken":"$token","newPassword":"$newPassword"}"""
        }

    private fun login(
        email: String,
        password: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/login") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","password":"$password"}"""
        }

    /** 쿨타임이 지난 것으로 만든다 */
    private fun expireCooldown() {
        jdbc.update("UPDATE email_verification SET last_sent_at = last_sent_at - interval '61 seconds'")
    }
}
