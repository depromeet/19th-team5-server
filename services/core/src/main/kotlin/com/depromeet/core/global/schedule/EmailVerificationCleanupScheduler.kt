package com.depromeet.core.global.schedule

import com.depromeet.core.auth.email.EmailVerificationService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** 오래된 이메일 인증 행 정리 (docs/design/auth.md 「이메일 인증」). `email-verification-cleanup.enabled=false`면 켜지지 않는다 */
@Component
@ConditionalOnProperty("email-verification-cleanup.enabled", havingValue = "true", matchIfMissing = true)
class EmailVerificationCleanupScheduler(
    private val service: EmailVerificationService,
) {
    @Scheduled(
        fixedDelayString = "\${email-verification-cleanup.interval:PT1H}",
        initialDelayString = "\${email-verification-cleanup.initial-delay:PT5M}",
    )
    fun run() {
        val deleted = service.deleteStale()
        if (deleted > 0) log.info("오래된 이메일 인증 행 {}개를 지웠다", deleted)
    }

    private companion object {
        val log = LoggerFactory.getLogger(EmailVerificationCleanupScheduler::class.java)
    }
}
