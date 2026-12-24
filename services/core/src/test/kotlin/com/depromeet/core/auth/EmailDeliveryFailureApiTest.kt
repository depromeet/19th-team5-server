package com.depromeet.core.auth

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.email.EmailCodeMailer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 막아 두었다가 실패하는 발송기. 실패 메시지에는 SMTP 서버의 응답처럼 받는 주소가 들어 있다 */
class FailingMailerConfig {
    val release = CountDownLatch(1)

    @Bean
    @Primary
    fun failingMailer() =
        EmailCodeMailer { email, _, _ ->
            release.await(30, TimeUnit.SECONDS)
            error("550 rejected: <$email>")
        }
}

/** 메일을 보내지 못해도 발송 API의 응답은 같다 (ADR-0057, ADR-0062) */
@Import(TestcontainersConfiguration::class, FailingMailerConfig::class)
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension::class)
class EmailDeliveryFailureApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var config: FailingMailerConfig

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE email_verification RESTART IDENTITY")
    }

    @Test
    fun `대기열이 가득 차고 발송이 실패해도 204이고 로그에 이메일을 남기지 않는다`(output: CapturedOutput) {
        // 발송 스레드 최대 4개와 대기열 100개를 넘겨 보낸다
        val statuses =
            (1..110).map { index ->
                mockMvc
                    .post("/api/v1/auth/email-verifications") {
                        contentType = MediaType.APPLICATION_JSON
                        content = """{"email":"user$index@naver.com","purpose":"SIGNUP"}"""
                    }.andReturn()
                    .response.status
            }
        config.release.countDown()
        Thread.sleep(1_000)

        assertThat(statuses).containsOnly(204)
        assertThat(output.all).contains("인증 메일 발송에 실패했다").doesNotContain("@naver.com")
    }

    @Test
    fun `따옴표나 작은따옴표가 든 주소도 로그에 남기지 않는다`(output: CapturedOutput) {
        config.release.countDown()
        listOf("o'brien@naver.com", "\\\"quoted\\\"@naver.com").forEach { email ->
            mockMvc
                .post("/api/v1/auth/email-verifications") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"email":"$email","purpose":"SIGNUP"}"""
                }.andExpect { status { isNoContent() } }
        }
        Thread.sleep(1_000)

        val failures = output.all.lines().filter { "인증 메일 발송에 실패했다" in it }
        assertThat(failures).hasSizeGreaterThanOrEqualTo(2)
        assertThat(failures.joinToString("\n")).doesNotContain("o'").doesNotContain("quoted")
    }
}
