package com.depromeet.core.global.error

import org.springframework.http.HttpStatus

/**
 * 응답의 `code` 값. 프론트는 HTTP 상태가 아니라 이 값으로 분기한다.
 * 기준은 노션 API 명세(공통 규칙의 "공통 에러 코드"와 도메인별 에러 코드)다. 명세에 먼저 추가하고 여기에 옮긴다.
 * NOT_FOUND, INTERNAL_ERROR는 명세 공통 표에 추가를 제안한 코드다.
 */
enum class ErrorCode(
    val status: HttpStatus,
    val message: String,
) {
    // 공통
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않습니다."),
    INVALID_PASSWORD_FORMAT(HttpStatus.BAD_REQUEST, "비밀번호는 8~64자(한글은 23자까지)이고 영문과 숫자를 포함해야 합니다."),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "액세스 토큰이 없거나 올바르지 않습니다."),
    TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "액세스 토큰이 만료되었습니다."),
    FORBIDDEN(HttpStatus.FORBIDDEN, "권한이 없습니다."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "찾을 수 없습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다."),

    // 요청 제한 (ADR-0011, ADR-0066)
    TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "요청이 너무 많습니다. 잠시 뒤에 다시 시도해 주세요."),

    // 인증
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),
    DUPLICATE_EMAIL(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
    REFRESH_TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."),
    REFRESH_IN_PROGRESS(HttpStatus.CONFLICT, "다른 탭에서 방금 재발급했습니다. 다시 시도해 주세요."),
    TERMS_VERSION_MISMATCH(HttpStatus.CONFLICT, "개인정보 처리방침이 개정되었습니다. 최신 내용을 확인하고 다시 동의해 주세요."),

    // 이메일 인증 (docs/design/auth.md 「이메일 인증」)
    EMAIL_CODE_MISMATCH(HttpStatus.BAD_REQUEST, "인증코드가 올바르지 않습니다."),
    EMAIL_CODE_EXPIRED(HttpStatus.BAD_REQUEST, "인증코드가 만료되었거나 더 쓸 수 없습니다. 인증코드를 다시 받아 주세요."),
    VERIFICATION_TOKEN_INVALID(HttpStatus.BAD_REQUEST, "이메일 인증이 만료되었거나 올바르지 않습니다. 인증을 다시 해 주세요."),
    EMAIL_CODE_COOLDOWN(HttpStatus.TOO_MANY_REQUESTS, "인증코드를 너무 자주 요청했습니다. 잠시 뒤에 다시 시도해 주세요."),
    EMAIL_CODE_DAILY_LIMIT(HttpStatus.TOO_MANY_REQUESTS, "오늘 인증코드를 받을 수 있는 횟수를 모두 썼습니다."),

    // 회원 (docs/design/member.md 「API」)
    PASSWORD_MISMATCH(HttpStatus.BAD_REQUEST, "현재 비밀번호가 올바르지 않습니다."),
    ALREADY_ONBOARDED(HttpStatus.CONFLICT, "이미 프로필을 정했습니다."),
    DUPLICATE_NICKNAME(HttpStatus.CONFLICT, "이미 사용 중인 닉네임입니다."),
    NOT_ONBOARDED(HttpStatus.CONFLICT, "먼저 프로필을 정해 주세요."),

    // 면접방·예약 (docs/design/reservation.md)
    RESERVATION_LOCKED(HttpStatus.CONFLICT, "이미 시작한 면접방은 바꿀 수 없습니다."),
    MEMBER_RESTRICTED(HttpStatus.FORBIDDEN, "이용이 제한된 회원입니다."),
    ROOM_FULL(HttpStatus.CONFLICT, "고른 역할의 자리가 모두 찼습니다."),
    ALREADY_RESERVED(HttpStatus.CONFLICT, "이 방이나 시간이 겹치는 방에 이미 예약했습니다."),
    NOT_ENOUGH_TICKETS(HttpStatus.CONFLICT, "면접권이 부족합니다."),
    PROFILE_INCOMPLETE(HttpStatus.CONFLICT, "면접자 예약 전에 경험·자소서·포트폴리오 중 하나를 등록해 주세요."),
    QUESTION_NOT_OPEN(HttpStatus.CONFLICT, "대기실이 열린 뒤에 질문을 쓸 수 있습니다."),
    QUESTION_CLOSED(HttpStatus.CONFLICT, "면접이 시작되어 질문을 고칠 수 없습니다."),
    EVALUATION_CLOSED(HttpStatus.CONFLICT, "평가표를 낼 수 있는 시간이 아닙니다."),
    ALREADY_EVALUATED(HttpStatus.CONFLICT, "이미 평가표를 낸 면접자입니다."),
    RESULT_NOT_READY(HttpStatus.CONFLICT, "아직 결과가 공개되지 않았습니다."),
    DOCUMENTS_NOT_OPEN(HttpStatus.CONFLICT, "아직 서류를 볼 수 없거나 열람 기간이 지났습니다."),
    SERVICE_REVIEW_NOT_DUE(HttpStatus.CONFLICT, "지금은 서비스 평가를 낼 수 없습니다."),
    ROOM_REQUEST_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "이번 주 면접방 개설 요청 횟수를 모두 썼습니다."),
    ROOM_REQUEST_ALREADY_OPENED(HttpStatus.CONFLICT, "이미 방이 열린 개설 요청입니다."),

    // 운영자 (docs/design/admin.md). 이유는 detail로만 구분한다
    ADMIN_ACTION_CONFLICT(HttpStatus.CONFLICT, "지금 상태에서는 할 수 없는 작업입니다."),

    // 포트폴리오 (docs/design/resume.md 「포트폴리오」)
    INVALID_FILE_TYPE(HttpStatus.BAD_REQUEST, "PDF 파일만 올릴 수 있습니다."),
    PORTFOLIO_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "파일이 너무 큽니다."),
    PORTFOLIO_LIMIT_REACHED(HttpStatus.CONFLICT, "포트폴리오를 더 올릴 수 없습니다. 기존 파일을 지워 주세요."),
    PORTFOLIO_UPLOAD_INCOMPLETE(HttpStatus.CONFLICT, "파일이 아직 올라오지 않았습니다. 업로드가 끝난 뒤 다시 시도해 주세요."),

    // 답변 녹음 (docs/design/answer-recording.md)
    INVALID_RECORDING_TYPE(HttpStatus.BAD_REQUEST, "webm 또는 mp4 음성만 올릴 수 있습니다."),
    RECORDING_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "녹음 파일이 너무 큽니다."),
    RECORDING_ALREADY_UPLOADED(HttpStatus.CONFLICT, "이미 녹음을 올린 질문입니다."),
    RECORDING_UPLOAD_CLOSED(HttpStatus.CONFLICT, "녹음을 올릴 수 있는 시간이 지났습니다."),
    RECORDING_UPLOAD_INCOMPLETE(HttpStatus.CONFLICT, "녹음이 아직 올라오지 않았습니다. 업로드가 끝난 뒤 다시 시도해 주세요."),
}
