package com.depromeet.core.global.error

/**
 * [properties]는 Problem Details에 더하는 도메인 확장 필드다. 예: `PROFILE_INCOMPLETE`의 `requiredOneOf`.
 */
class BusinessException(
    val errorCode: ErrorCode,
    detail: String = errorCode.message,
    val properties: Map<String, Any> = emptyMap(),
) : RuntimeException(detail)
