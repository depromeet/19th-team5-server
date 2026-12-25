package com.depromeet.core.auth.email

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.task.TaskExecutor
import org.springframework.scheduling.annotation.Async
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

/** 코드를 저장한 트랜잭션이 커밋된 뒤 보낼 메일. 코드 원문은 이 메모리 객체에만 있다 */
data class EmailCodeIssued(
    val email: String,
    val purpose: EmailVerificationPurpose,
    val code: String,
)

/**
 * 메일은 응답과 분리해서 커밋 뒤에 따로 보낸다 (ADR-0057).
 * 메일을 보낸 경우와 보내지 않은 경우(용도와 가입 여부가 맞지 않을 때)의 응답 시간이 같아야 계정 존재 여부가 드러나지 않는다.
 * 발송이 실패해도 응답은 이미 나갔으므로 로그만 남긴다.
 */
@Component
class EmailCodeMailDispatcher(
    private val mailer: EmailCodeMailer,
) {
    @Async(EMAIL_EXECUTOR)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun send(event: EmailCodeIssued) {
        runCatching { mailer.send(event.email, event.purpose, event.code) }
            .onFailure { log.error("인증 메일 발송에 실패했다: purpose={}, 원인={}", event.purpose, reasonOf(it, event.email)) }
    }

    /**
     * SMTP 서버의 응답에는 받는 주소가 들어 있을 수 있어, 주소를 가린 뒤 로그에 남긴다.
     * 주소에는 따옴표 같은 문자도 올 수 있어 정규식보다 먼저 받는 주소를 그대로 찾아 지운다.
     */
    private fun reasonOf(
        failure: Throwable,
        recipient: String,
    ): String =
        generateSequence(failure) { it.cause }
            .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
            .replace(recipient, "<이메일>", ignoreCase = true)
            .replace(EMAIL_ADDRESS, "<이메일>")

    private companion object {
        val log = LoggerFactory.getLogger(EmailCodeMailDispatcher::class.java)
        val EMAIL_ADDRESS = Regex("[^\\s<>:;,\"'()]+@[^\\s<>:;,\"'()]+")
    }
}

const val EMAIL_EXECUTOR = "emailExecutor"

@Configuration
@EnableAsync
class EmailAsyncConfig {
    @Bean(EMAIL_EXECUTOR)
    fun emailExecutor(): TaskExecutor =
        ThreadPoolTaskExecutor().apply {
            corePoolSize = 2
            maxPoolSize = 4
            queueCapacity = 100
            setThreadNamePrefix("email-")
        }
}
