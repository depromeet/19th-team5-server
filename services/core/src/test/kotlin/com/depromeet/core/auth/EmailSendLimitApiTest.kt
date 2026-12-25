package com.depromeet.core.auth

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.email.EmailSendLimiter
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post

/** 인증코드 발송의 호출자별·전체 요청 제한 (docs/design/auth.md 「이메일 인증」, ADR-0066) */
@Import(TestcontainersConfiguration::class, CapturingMailerConfig::class)
@SpringBootTest(
    properties = [
        "auth.email.cooldown=PT60S",
        "auth.email.send-limit.caller-burst=3",
        "auth.email.send-limit.caller-daily=100",
        "auth.email.send-limit.global-hourly=8",
        "auth.email.send-limit.global-daily=100",
        "auth.client-ip.origin-secret=test-origin-secret",
    ],
)
@AutoConfigureMockMvc
class EmailSendLimitApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var limiter: EmailSendLimiter

    private var emailSequence = 0

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE email_verification")
        limiter.reset()
    }

    @Test
    fun `한 호출자가 주소를 바꿔 가며 불러도 한도를 넘으면 429 TOO_MANY_REQUESTS와 Retry-After를 준다`() {
        repeat(3) { send().andExpect { status { isNoContent() } } }

        val response =
            send()
                .andExpect {
                    status { isTooManyRequests() }
                    jsonPath("$.code") { value("TOO_MANY_REQUESTS") }
                }.andReturn()
                .response

        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)!!.toLong()).isBetween(1L, 600L)
        assertThat(rows()).isEqualTo(3)
    }

    @Test
    fun `Caddy 뒤에서는 X-Forwarded-For의 마지막 주소로 호출자를 나눈다`() {
        repeat(3) { send(forwardedFor = "203.0.113.1").andExpect { status { isNoContent() } } }

        send(forwardedFor = "203.0.113.1").andExpect { status { isTooManyRequests() } }
        // 앞쪽 값은 클라이언트가 넣을 수 있으므로 보지 않는다
        send(forwardedFor = "198.51.100.9, 203.0.113.1").andExpect { status { isTooManyRequests() } }
        send(forwardedFor = "203.0.113.2").andExpect { status { isNoContent() } }
    }

    @Test
    fun `직접 연결한 상대가 공인 주소면 X-Forwarded-For를 믿지 않는다`() {
        repeat(3) { send(remoteAddr = "198.51.100.7", forwardedFor = "203.0.113.$it") }

        send(remoteAddr = "198.51.100.7", forwardedFor = "203.0.113.99").andExpect { status { isTooManyRequests() } }
    }

    @Test
    fun `비밀 헤더가 맞으면 x-real-ip로 호출자를 나눈다`() {
        repeat(3) { send(forwardedFor = VERCEL, realIp = "203.0.113.1", secret = SECRET) }

        send(forwardedFor = VERCEL, realIp = "203.0.113.1", secret = SECRET).andExpect { status { isTooManyRequests() } }
        send(forwardedFor = VERCEL, realIp = "203.0.113.2", secret = SECRET).andExpect { status { isNoContent() } }
    }

    @Test
    fun `비밀 헤더가 없거나 틀리면 x-real-ip를 바꿔도 한도를 피하지 못한다`() {
        repeat(3) { send(forwardedFor = VERCEL, realIp = "203.0.113.$it") }

        send(forwardedFor = VERCEL, realIp = "203.0.113.50").andExpect { status { isTooManyRequests() } }
        send(forwardedFor = VERCEL, realIp = "203.0.113.51", secret = "wrong").andExpect { status { isTooManyRequests() } }
    }

    @Test
    fun `IPv6는 64비트 단위로 센다`() {
        repeat(3) { send(forwardedFor = "2001:db8:1:2::${it + 1}") }

        send(forwardedFor = "2001:db8:1:2:ffff::9").andExpect { status { isTooManyRequests() } }
        send(forwardedFor = "2001:db8:1:3::1").andExpect { status { isNoContent() } }
    }

    @Test
    fun `호출자를 바꿔 가며 불러도 전체 한도를 넘으면 429이고 코드를 만들지 않는다`() {
        repeat(8) { send(forwardedFor = "203.0.113.$it").andExpect { status { isNoContent() } } }

        send(forwardedFor = "203.0.113.100").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("TOO_MANY_REQUESTS") }
        }
        assertThat(rows()).isEqualTo(8)
    }

    @Test
    fun `쿨타임으로 거절한 요청은 전체 한도를 쓰지 않는다`() {
        send(email = "same@example.com", forwardedFor = "203.0.113.200")
        repeat(10) {
            send(email = "same@example.com", forwardedFor = "203.0.113.$it").andExpect {
                jsonPath("$.code") { value("EMAIL_CODE_COOLDOWN") }
            }
        }

        repeat(7) { send(forwardedFor = "198.51.100.$it").andExpect { status { isNoContent() } } }
        send(forwardedFor = "198.51.100.100").andExpect { status { isTooManyRequests() } }
    }

    private fun rows() = jdbc.queryForObject("SELECT count(*) FROM email_verification", Int::class.java)

    /** 메일이 나가지 않는 요청(가입되지 않은 이메일의 PASSWORD_RESET)도 똑같이 세야 가입 여부가 드러나지 않는다 */
    private fun send(
        email: String = "limit-${emailSequence++}@example.com",
        remoteAddr: String = "172.18.0.1",
        forwardedFor: String? = null,
        realIp: String? = null,
        secret: String? = null,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/email-verifications") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","purpose":"PASSWORD_RESET"}"""
            with { request -> request.apply { this.remoteAddr = remoteAddr } }
            forwardedFor?.let { header("X-Forwarded-For", it) }
            realIp?.let { header("x-real-ip", it) }
            secret?.let { header("X-Origin-Secret", it) }
        }

    private companion object {
        const val SECRET = "test-origin-secret"
        const val VERCEL = "192.0.2.10"
    }
}
