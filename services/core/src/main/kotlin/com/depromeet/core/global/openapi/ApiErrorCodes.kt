package com.depromeet.core.global.openapi

import com.depromeet.core.global.error.ErrorCode

/**
 * API 문서에 이 API가 줄 수 있는 에러 코드를 적는다. 상태별로 묶어 응답 예시를 만든다 ([ErrorResponses]).
 * 토큰 에러(401 TOKEN_EXPIRED, INVALID_TOKEN)는 액세스 토큰이 필요한 API에 자동으로 붙으므로 적지 않는다.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ApiErrorCodes(
    vararg val value: ErrorCode,
)
