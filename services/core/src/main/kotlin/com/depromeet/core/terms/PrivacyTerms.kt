package com.depromeet.core.terms

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component

/**
 * 지금 시행 중인 개인정보 처리방침의 버전과 본문.
 * 본문은 시작할 때 한 번 읽는다. 설정한 버전의 파일이 없으면 서버가 뜨지 않는다. 사용자에게 없는 글에 동의받는 일을 막으려고.
 */
@Component
class PrivacyTerms(
    properties: TermsProperties,
) {
    val version: String = properties.current.also { require(VERSION_FORMAT.matches(it)) { "처리방침 버전은 yyyy-MM-dd 형식이어야 한다: $it" } }

    val content: String = read(version)

    /** 사용자가 본 버전이 지금 버전이 아니면 409. 화면을 연 사이 개정된 경우다 */
    fun requireCurrent(requested: String) {
        if (requested != version) throw BusinessException(ErrorCode.TERMS_VERSION_MISMATCH)
    }

    private fun read(version: String): String {
        val resource = ClassPathResource("terms/privacy/$version.md")
        check(resource.exists()) { "개인정보 처리방침 본문이 없다: terms/privacy/$version.md" }
        return resource.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private companion object {
        /** 파일 경로에 들어가는 값이라 형식을 제한한다 */
        val VERSION_FORMAT = Regex("\\d{4}-\\d{2}-\\d{2}")
    }
}
