package com.depromeet.core.auth

import com.depromeet.core.auth.email.EmailCodeMailerConfig
import com.depromeet.core.auth.email.EmailVerificationProperties
import com.depromeet.core.auth.email.NoopEmailCodeMailer
import com.depromeet.core.auth.email.Smtp
import com.depromeet.core.auth.email.SmtpEmailCodeMailer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class EmailCodeMailerConfigTest {
    private val config = EmailCodeMailerConfig()
    private val smtp = Smtp(host = "smtp.example.com", username = "user", password = "secret")

    @Test
    fun `SMTP 호스트가 없으면 보내지 않고 있으면 SMTP로 보낸다`() {
        assertThat(config.emailCodeMailer(EmailVerificationProperties())).isInstanceOf(NoopEmailCodeMailer::class.java)
        assertThat(config.emailCodeMailer(EmailVerificationProperties(smtp = smtp, from = "no-reply@moing.example")))
            .isInstanceOf(SmtpEmailCodeMailer::class.java)
    }

    @Test
    fun `587 포트에 STARTTLS를 요구하고 타임아웃을 건다`() {
        val sender = config.sender(smtp)

        assertThat(sender.host).isEqualTo("smtp.example.com")
        assertThat(sender.port).isEqualTo(587)
        assertThat(sender.defaultEncoding).isEqualTo("UTF-8")
        assertThat(sender.javaMailProperties)
            .containsEntry("mail.smtp.auth", "true")
            .containsEntry("mail.smtp.starttls.enable", "true")
            .containsEntry("mail.smtp.starttls.required", "true")
            .containsEntry("mail.smtp.connectiontimeout", "5000")
            .containsEntry("mail.smtp.timeout", "10000")
            .containsEntry("mail.smtp.writetimeout", "10000")
    }
}
