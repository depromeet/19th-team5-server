package com.depromeet.core.terms

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag

/** [TermsController]의 API 문서 */
@Tag(name = "약관", description = "가입 화면에서 보여 주는 약관 본문. 액세스 토큰 없이 부른다")
interface TermsApi {
    @Operation(
        summary = "개인정보 처리방침 본문",
        description =
            "지금 시행 중인 처리방침의 버전과 마크다운 본문. 가입할 때 받은 `version`을 " +
                "`privacyConsent.version`에 그대로 보낸다. 그 사이 개정되면 가입이 409 TERMS_VERSION_MISMATCH가 된다",
    )
    fun privacy(): PrivacyTermsResponse
}

data class PrivacyTermsResponse(
    /** 시행일. 예: `2026-12-19` */
    val version: String,
    /** 마크다운 본문 */
    val content: String,
)
