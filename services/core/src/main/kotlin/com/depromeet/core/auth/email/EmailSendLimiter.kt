package com.depromeet.core.auth.email

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.error.GlobalExceptionHandler
import com.depromeet.core.global.web.RateLimit
import com.depromeet.core.global.web.WindowRateLimiter
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/** 인증코드 발송의 요청 제한 값 (ADR-0066). 정책에 없는 개발 임시값이다 */
@ConfigurationProperties("auth.email.send-limit")
data class EmailSendLimitProperties(
    val callerBurst: Int = 20,
    val callerBurstWindow: Duration = Duration.ofMinutes(10),
    val callerDaily: Int = 60,
    val globalHourly: Int = 100,
    val globalDaily: Int = 500,
)

/**
 * 이메일 주소와 무관한 발송 제한. 이메일별 쿨타임과 일일 한도는 주소를 바꿔 가며 부르면 피할 수 있다.
 * 호출자별 한도는 모든 발송 요청을 세고, 전체 한도는 코드를 만들기로 한 요청만 센다.
 */
@Component
@EnableConfigurationProperties(EmailSendLimitProperties::class)
class EmailSendLimiter(
    properties: EmailSendLimitProperties,
    clock: Clock,
) {
    private val callers =
        WindowRateLimiter(
            clock,
            listOf(
                RateLimit(properties.callerBurst, properties.callerBurstWindow),
                RateLimit(properties.callerDaily, DAY),
            ),
        )
    private val total =
        WindowRateLimiter(
            clock,
            listOf(RateLimit(properties.globalHourly, HOUR), RateLimit(properties.globalDaily, DAY)),
        )

    fun acquireForCaller(callerKey: String) {
        callers.tryAcquire(callerKey)?.let { throw tooMany(it) }
    }

    /** 가입 여부가 드러나지 않도록 메일이 실제로 나가는지와 상관없이 부른다 */
    fun acquireForAll() {
        total.tryAcquire(ALL)?.let {
            log.warn("인증코드 발송의 전체 한도를 넘었다")
            throw tooMany(it)
        }
    }

    fun reset() {
        callers.reset()
        total.reset()
    }

    private fun tooMany(wait: Duration) =
        BusinessException(
            ErrorCode.TOO_MANY_REQUESTS,
            properties = mapOf(GlobalExceptionHandler.RETRY_AFTER_SECONDS to wait.seconds + 1),
        )

    private companion object {
        val log = LoggerFactory.getLogger(EmailSendLimiter::class.java)
        val HOUR: Duration = Duration.ofHours(1)
        val DAY: Duration = Duration.ofDays(1)
        const val ALL = "all"
    }
}
