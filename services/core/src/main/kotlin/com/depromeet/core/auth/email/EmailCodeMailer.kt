package com.depromeet.core.auth.email

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** 인증코드 메일을 보낸다. 실제 발송 수단(SMTP 등)은 정해지면 이 인터페이스를 구현해 바꾼다 */
interface EmailCodeMailer {
    fun send(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    )
}

/**
 * 발송 수단이 정해지기 전의 구현. 메일을 보내지 않는다. 코드와 이메일은 로그에 남기지 않는다.
 * 개발 서버와 로컬은 `auth.email.fixed-code`로 코드를 고정해서 쓴다.
 */
@Component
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
