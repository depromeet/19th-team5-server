package com.depromeet.core.auth.email

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * 정책 `AUTH-04`의 값과 설정. 검증 토큰 수명은 정책에 없는 개발 임시값이다.
 *
 * @property codeTtl 인증코드 유효 시간
 * @property tokenTtl 검증 토큰 유효 시간 (개발 임시값)
 * @property cooldown 재발송 쿨타임
 * @property dailyLimit 이메일·용도별 하루 발송 한도 (KST 날짜 기준)
 * @property maxFailedAttempts 코드 하나에서 틀려도 되는 횟수. 이 횟수만큼 틀린 뒤에는 코드가 무효다
 * @property codeSecret 코드 HMAC 키 (AUTH_EMAIL_CODE_SECRET). `local`이 아니면 [EmailVerificationGuard]가 비어 있거나 기본값이면 기동을 거부한다
 * @property fixedCode 값이 있으면 코드를 항상 이 값으로 만든다 (개발 서버·로컬 전용). `local`, `dev`가 아니면 기동을 거부한다
 * @property from 인증코드 메일의 보내는 주소 (AUTH_EMAIL_FROM)
 * @property smtp 메일을 보낼 SMTP 서버. 호스트가 비어 있으면 메일을 보내지 않는다 (ADR-0062)
 */
@ConfigurationProperties("auth.email")
data class EmailVerificationProperties(
    val codeTtl: Duration = Duration.ofMinutes(5),
    val tokenTtl: Duration = Duration.ofMinutes(10),
    val cooldown: Duration = Duration.ofSeconds(60),
    val dailyLimit: Int = 5,
    val maxFailedAttempts: Int = 5,
    val codeSecret: String = "",
    val fixedCode: String = "",
    val from: String = "",
    val smtp: Smtp = Smtp(),
)

data class Smtp(
    val host: String = "",
    val port: Int = 587,
    val username: String = "",
    val password: String = "",
)
