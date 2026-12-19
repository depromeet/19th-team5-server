package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.ALREADY_EVALUATED
import com.depromeet.core.global.error.ErrorCode.EVALUATION_CLOSED
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [EvaluationController]의 API 문서. 명세: 노션 피드백 API 명세, 설계: docs/design/evaluation.md */
@Tag(name = "평가", description = "면접관이 면접이 끝난 날 23:59:59(KST)까지 면접자마다 키워드 평가표를 낸다. 맡은 평가표를 모두 내면 면접권 1장을 받는다")
interface EvaluationApi {
    @Operation(
        summary = "내 평가 제출 현황과 마감",
        description = "이 방의 면접관 예약자만 부를 수 있다. 맡은 면접자(취소되지 않았고 탈퇴하지 않은 면접자 예약)를 예약 ID 순으로 준다. 시간 제한은 없다",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND)
    fun status(
        jwt: Jwt,
        roomId: Long,
    ): EvaluationStatusResponse

    @Operation(
        summary = "면접자 평가표 제출",
        description =
            "면접자마다 한 장이고 낸 뒤에는 고칠 수 없다. 낼 수 있는 시간은 면접 종료부터 면접이 끝난 날 23:59:59(KST) 정각까지다. " +
                "여러 조건이 겹치면 먼저 나온 오류 하나만 준다: 400 → 404(방) → 403 → 404(면접자) → `EVALUATION_CLOSED` → `ALREADY_EVALUATED`. " +
                "키워드는 그룹마다 1개 이상(개수 제한 없음)이고, 좋았던 점과 아쉬운 점 그룹을 섞거나 `NONE`을 다른 아쉬운 점과 함께 보내면 400이다",
    )
    @ApiResponse(responseCode = "201", description = "제출 성공. 맡은 평가표를 모두 냈으면 `ticketGranted`가 1이다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, EVALUATION_CLOSED, ALREADY_EVALUATED)
    fun submit(
        jwt: Jwt,
        roomId: Long,
        request: SubmitEvaluationRequest,
    ): ResponseEntity<SubmitEvaluationResponse>
}
