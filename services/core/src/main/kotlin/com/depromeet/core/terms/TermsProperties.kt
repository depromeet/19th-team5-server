package com.depromeet.core.terms

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * @property current 지금 시행 중인 개인정보 처리방침 버전(시행일). `terms/privacy/<버전>.md`가 있어야 한다.
 *   개정하면 새 파일을 추가하고 이 값을 바꾼다. 옛 파일은 지우지 않는다 (docs/design/auth.md 「가입 동의」)
 */
@ConfigurationProperties("terms.privacy")
data class TermsProperties(
    val current: String,
)

@Configuration
@EnableConfigurationProperties(TermsProperties::class)
class TermsConfig
