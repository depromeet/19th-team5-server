package com.depromeet.core.global.error

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * 에러 코드가 명세와 같은지 확인한다. 코드를 바꾸면 명세도 같이 바꿔야 이 테스트가 통과한다.
 * 명세: API 명세서 > 공통 에러 코드, 인증/인가 API 명세 > 에러 코드, 이메일 인증은 docs/design/auth.md
 */
class ErrorCodeSpecTest {
    private val spec =
        mapOf(
            "INVALID_REQUEST" to 400,
            "INVALID_PASSWORD_FORMAT" to 400,
            "INVALID_TOKEN" to 401,
            "TOKEN_EXPIRED" to 401,
            "FORBIDDEN" to 403,
            // 명세 공통 표에 추가를 제안한 코드
            "NOT_FOUND" to 404,
            "INTERNAL_ERROR" to 500,
            // 인증
            "INVALID_CREDENTIALS" to 401,
            "DUPLICATE_EMAIL" to 409,
            "REFRESH_TOKEN_INVALID" to 401,
            "REFRESH_IN_PROGRESS" to 409,
            // 이메일 인증 (docs/design/auth.md 「이메일 인증」)
            "EMAIL_CODE_MISMATCH" to 400,
            "EMAIL_CODE_EXPIRED" to 400,
            "VERIFICATION_TOKEN_INVALID" to 400,
            "EMAIL_CODE_COOLDOWN" to 429,
            "EMAIL_CODE_DAILY_LIMIT" to 429,
            // 요청 제한 (ADR-0011, ADR-0066)
            "TOO_MANY_REQUESTS" to 429,
            // 가입 동의 (docs/design/auth.md 「가입 동의」)
            "TERMS_VERSION_MISMATCH" to 409,
            // 회원 (docs/design/member.md 「API」)
            "PASSWORD_MISMATCH" to 400,
            "ALREADY_ONBOARDED" to 409,
            "DUPLICATE_NICKNAME" to 409,
            "NOT_ONBOARDED" to 409,
            // 면접방 (노션 운영자 API 명세 「면접방 취소」, docs/design/reservation.md 「API」)
            "RESERVATION_LOCKED" to 409,
            // 예약 (노션 예약 API 명세 「에러 코드」, docs/design/reservation.md 「API」)
            "ROOM_FULL" to 409,
            "ALREADY_RESERVED" to 409,
            "NOT_ENOUGH_TICKETS" to 409,
            "PROFILE_INCOMPLETE" to 409,
            "EVALUATION_CLOSED" to 409,
            "QUESTION_NOT_OPEN" to 409,
            "QUESTION_CLOSED" to 409,
            "ALREADY_EVALUATED" to 409,
            "RESULT_NOT_READY" to 409,
            "DOCUMENTS_NOT_OPEN" to 409,
            // 서비스 평가 (docs/design/service-review.md 「API」)
            "SERVICE_REVIEW_NOT_DUE" to 409,
            // 개설 요청 (노션 면접방 API 명세 「면접방 개설 요청」, docs/design/reservation.md 「개설 요청」)
            "MEMBER_RESTRICTED" to 403,
            "ROOM_REQUEST_LIMIT_EXCEEDED" to 409,
            "ROOM_REQUEST_ALREADY_OPENED" to 409,
            // 운영자 (docs/design/admin.md)
            "ADMIN_ACTION_CONFLICT" to 409,
            // 포트폴리오 (노션 멤버 API 명세 「포트폴리오」, docs/design/resume.md 「포트폴리오」)
            "INVALID_FILE_TYPE" to 400,
            "PORTFOLIO_TOO_LARGE" to 413,
            "PORTFOLIO_LIMIT_REACHED" to 409,
            "PORTFOLIO_UPLOAD_INCOMPLETE" to 409,
            // 답변 녹음 (docs/design/answer-recording.md, docs/api/recording.md)
            "INVALID_RECORDING_TYPE" to 400,
            "RECORDING_TOO_LARGE" to 413,
            "RECORDING_ALREADY_UPLOADED" to 409,
            "RECORDING_UPLOAD_CLOSED" to 409,
            "RECORDING_UPLOAD_INCOMPLETE" to 409,
        )

    @Test
    fun `에러 코드 이름과 상태가 명세와 같다`() {
        assertThat(ErrorCode.entries.associate { it.name to it.status.value() }).isEqualTo(spec)
    }
}
