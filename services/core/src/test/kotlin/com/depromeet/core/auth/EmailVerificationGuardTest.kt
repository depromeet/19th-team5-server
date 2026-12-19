package com.depromeet.core.auth

import com.depromeet.core.auth.email.EmailVerificationGuard
import com.depromeet.core.auth.email.EmailVerificationProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment

/** `local`이 아닌 프로필에서 이메일 인증 설정이 안전하지 않으면 core가 켜지지 않는다 (ADR-0056) */
class EmailVerificationGuardTest {
    private fun guard(
        profile: String,
        secret: String,
        fixedCode: String = "",
    ) = EmailVerificationGuard(
        EmailVerificationProperties(codeSecret = secret, fixedCode = fixedCode),
        MockEnvironment().apply { setActiveProfiles(profile) },
    )

    @Test
    fun `새 비밀값이면 통과한다`() {
        assertThatCode { guard("prod", "a-new-random-secret").afterPropertiesSet() }.doesNotThrowAnyException()
    }

    @Test
    fun `비밀값이 비어 있거나 로컬 기본값이면 거부한다`() {
        assertThatThrownBy { guard("dev", "").afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("AUTH_EMAIL_CODE_SECRET")
        assertThatThrownBy { guard("dev", EmailVerificationGuard.WEAK_CODE_SECRET).afterPropertiesSet() }
            .hasMessageContaining("AUTH_EMAIL_CODE_SECRET")
    }

    @Test
    fun `고정 코드는 dev에서만 허용한다`() {
        assertThatCode { guard("dev", "a-new-random-secret", "111111").afterPropertiesSet() }.doesNotThrowAnyException()
        assertThatThrownBy { guard("prod", "a-new-random-secret", "111111").afterPropertiesSet() }
            .hasMessageContaining("AUTH_EMAIL_FIXED_CODE")
    }

    @Test
    fun `오류 메시지에 비밀값과 고정 코드의 값은 나오지 않는다`() {
        val message = runCatching { guard("prod", "weak-but-set", "999999").afterPropertiesSet() }.exceptionOrNull()?.message.orEmpty()

        assertThat(message).doesNotContain("999999").doesNotContain("weak-but-set")
    }
}
