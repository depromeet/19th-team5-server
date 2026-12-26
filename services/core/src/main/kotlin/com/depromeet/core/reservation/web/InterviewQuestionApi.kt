package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.QUESTION_CLOSED
import com.depromeet.core.global.error.ErrorCode.QUESTION_NOT_OPEN
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [InterviewQuestionController]의 API 문서. 명세: 노션 면접방 API 명세 「면접자별 준비 질문」, 설계: docs/design/question.md */
@Tag(name = "면접 준비", description = "면접관이 면접 전에 같은 방 면접자의 서류를 보고 질문을 준비한다")
interface InterviewQuestionApi {
    @Operation(
        summary = "면접자별 준비 질문 조회",
        description =
            "이 방의 면접관 예약자만 부를 수 있다. `intervieweeId`는 면접자 서류 목록에서 받은 면접자 예약 ID다. " +
                "내가 이 면접자를 위해 저장한 질문을 화면 순서대로 준다(다른 면접관의 질문은 섞이지 않는다). 저장한 적이 없으면 빈 배열이다. " +
                "시간 제한은 없다. 취소된 방, 내가 맡은 면접자가 아닌 ID는 404다",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND)
    fun list(
        jwt: Jwt,
        roomId: Long,
        intervieweeId: Long,
    ): QuestionListResponse

    @Operation(
        summary = "면접자별 준비 질문 저장",
        description =
            "질문 목록 전체를 받아 통째로 바꾼다. 같은 내용을 다시 보내도 결과가 같고, 빈 배열은 목록을 비운다. " +
                "질문과 의도는 필수(각 200글자), 모범 답변 방향은 선택(500글자)이다. 면접자당 3개까지다. " +
                "두 탭이 같은 목록을 고치면 나중에 도착한 저장이 이긴다. 저장된 목록을 그대로 돌려준다. " +
                "정규방은 대기실이 열리기 전(시작 시각 전)이나 면접이 시작된 뒤(시작 시각 + 20분부터), 자유방은 운영자가 시작한 뒤 409",
    )
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, QUESTION_NOT_OPEN, QUESTION_CLOSED)
    fun save(
        jwt: Jwt,
        roomId: Long,
        intervieweeId: Long,
        request: SaveQuestionsRequest,
    ): QuestionListResponse
}
