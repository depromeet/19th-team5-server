package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.DOCUMENTS_NOT_OPEN
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [IntervieweeDocumentController]의 API 문서. 명세: 노션 면접방 API 명세 「면접자 서류 목록」, 설계: docs/design/evaluation.md */
@Tag(name = "면접 준비", description = "면접관이 면접 전에 같은 방 면접자의 서류를 본다")
interface IntervieweeDocumentApi {
    @Operation(
        summary = "면접자 서류 목록",
        description =
            "이 방의 면접관 예약자만 부를 수 있다. 방 시작부터 평가 마감(면접이 끝난 날 23:59:59 KST) 정각까지만 열린다. " +
                "맡은 면접자(취소되지 않았고 탈퇴하지 않은 면접자 예약)를 예약 ID 순으로 준다. " +
                "`portfolios`는 면접자가 올린 완료된 포트폴리오(파일 이름·크기와 평가 마감까지 최대 5분간 유효한 읽기 링크)다. 업로드 중인 것은 나오지 않고, 링크는 로그에 남기지 않는다. " +
                "`intervieweeCount`·`interviewerCount`는 끝난 방의 취소·노쇼가 아닌 예약 수를 역할별로 센 값이다(MEM-08). 면접자 닉네임·경력·경험·자기소개서는 개인정보라 다른 곳에 남기지 않는다",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, DOCUMENTS_NOT_OPEN)
    fun list(
        jwt: Jwt,
        roomId: Long,
    ): IntervieweeDocumentListResponse
}
