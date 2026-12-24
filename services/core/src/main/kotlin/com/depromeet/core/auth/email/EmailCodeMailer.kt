package com.depromeet.core.auth.email

import org.slf4j.LoggerFactory

/** 인증코드 메일을 보낸다. 구현은 [EmailCodeMailerConfig]가 SMTP 설정 유무로 고른다 */
fun interface EmailCodeMailer {
    fun send(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    )
}

/**
 * SMTP 호스트가 설정돼 있지 않을 때의 구현. 메일을 보내지 않는다. 코드와 이메일은 로그에 남기지 않는다.
 * 개발 서버와 로컬은 `auth.email.fixed-code`로 코드를 고정해서 쓴다.
 */
class NoopEmailCodeMailer : EmailCodeMailer {
    override fun send(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    ) {
        log.info("인증 메일 발송 수단이 설정되지 않아 보내지 않았다: purpose={}", purpose)
    }

    private companion object {
        val log = LoggerFactory.getLogger(NoopEmailCodeMailer::class.java)
    }
}
