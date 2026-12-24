package com.depromeet.core.auth.email

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mail.javamail.JavaMailSenderImpl

/**
 * SMTP 호스트가 있으면 실제로 보내고, 없으면 보내지 않는다.
 * `spring.mail.*`는 쓰지 않는다. 호스트가 빈 문자열이어도 자동 설정이 켜지고 헬스 체크에 메일 검사가 붙기 때문이다.
 */
@Configuration
class EmailCodeMailerConfig {
    @Bean
    fun emailCodeMailer(properties: EmailVerificationProperties): EmailCodeMailer =
        if (properties.smtp.host.isBlank()) {
            NoopEmailCodeMailer()
        } else {
            SmtpEmailCodeMailer(sender(properties.smtp), properties.from, properties.codeTtl)
        }

    /** 타임아웃의 기본값은 무제한이라, 서버가 응답하지 않으면 발송 스레드가 모두 묶인다 */
    fun sender(smtp: Smtp): JavaMailSenderImpl =
        JavaMailSenderImpl().apply {
            host = smtp.host
            port = smtp.port
            username = smtp.username
            password = smtp.password
            defaultEncoding = Charsets.UTF_8.name()
            javaMailProperties.putAll(
                mapOf(
                    "mail.smtp.auth" to "true",
                    "mail.smtp.starttls.enable" to "true",
                    "mail.smtp.starttls.required" to "true",
                    "mail.smtp.connectiontimeout" to "5000",
                    "mail.smtp.timeout" to "10000",
                    "mail.smtp.writetimeout" to "10000",
                ),
            )
        }
}
