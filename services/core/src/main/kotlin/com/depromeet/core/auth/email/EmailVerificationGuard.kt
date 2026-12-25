package com.depromeet.core.auth.email

import org.springframework.beans.factory.InitializingBean
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 이메일 인증 설정이 안전하지 않으면 `local` 밖에서 켜지는 것을 막는다 (ADR-0056).
 *
 * - 코드 HMAC 비밀값이 비어 있거나 공개 레포의 로컬 기본값이면 거부한다. 알려진 값이면 DB만 읽어도 코드를 복원할 수 있다
 * - 고정 코드(`auth.email.fixed-code`)는 `dev` 프로필에서만 허용한다. 운영에 남아 있으면 누구나 인증을 통과한다
 * - 메일(SMTP)과 고정 코드 중 정확히 하나가 있어야 한다. 둘 다 있으면 고정 코드가 실제 메일로 나가 누구나 통과하고,
 *   둘 다 없으면 아무도 코드를 알 수 없다 (ADR-0062)
 * - SMTP 호스트가 있으면 계정, 비밀번호, 보내는 주소도 있어야 한다. 빠지면 발송만 실패하고 응답은 204라 알아채기 어렵다
 * - 로그에는 항목 이름만 적고 값은 적지 않는다
 */
@Component
@Profile("!local")
class EmailVerificationGuard(
    private val properties: EmailVerificationProperties,
    private val environment: Environment,
) : InitializingBean {
    override fun afterPropertiesSet() {
        val problems =
            buildList {
                if (properties.codeSecret.isBlank() || properties.codeSecret == WEAK_CODE_SECRET) add("AUTH_EMAIL_CODE_SECRET")
                if (properties.fixedCode.isNotBlank() && "dev" !in environment.activeProfiles) add("AUTH_EMAIL_FIXED_CODE(dev 프로필에서만 허용)")
                addAll(mailProblems())
            }
        check(problems.isEmpty()) {
            "이메일 인증 설정이 안전하지 않아 core를 켜지 않습니다: ${problems.joinToString(", ")}. 서버 .env를 확인하세요 (DEPLOY.md)."
        }
    }

    private fun mailProblems(): List<String> {
        val smtp = properties.smtp
        if (smtp.host.isBlank()) {
            return if (properties.fixedCode.isBlank()) listOf("AUTH_EMAIL_SMTP_HOST(고정 코드가 없으면 필요)") else emptyList()
        }
        return buildList {
            if (properties.fixedCode.isNotBlank()) add("AUTH_EMAIL_FIXED_CODE(SMTP를 켜면 비워야 함)")
            if (smtp.username.isBlank()) add("AUTH_EMAIL_SMTP_USERNAME")
            if (smtp.password.isBlank()) add("AUTH_EMAIL_SMTP_PASSWORD")
            if (properties.from.isBlank()) add("AUTH_EMAIL_FROM")
        }
    }

    companion object {
        /** application.yml의 local 블록에 적힌 기본값 */
        const val WEAK_CODE_SECRET = "local-dev-email-code-secret"
    }
}
