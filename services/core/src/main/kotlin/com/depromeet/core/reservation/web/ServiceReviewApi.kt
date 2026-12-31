package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.SERVICE_REVIEW_NOT_DUE
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [ServiceReviewController]의 API 문서. 설계: docs/design/service-review.md */
@Tag(name = "서비스 평가", description = "면접을 3·6·9회째 마치면 별점과 한 줄 평을 받는다. 평가 창을 띄울 시점은 프론트가 판단한다")
interface ServiceReviewApi {
    @Operation(
        summary = "서비스 평가 제출",
        description =
            "면접자·면접관 참여를 합친 횟수를 3으로 나눈 몫이 구간이다. 구간마다 한 번만 낼 수 있다. " +
                "3회 전이거나 지금 구간 이상의 평가를 이미 냈으면 409 `SERVICE_REVIEW_NOT_DUE`다. 건너뛰기는 호출하지 않는다",
    )
    @ApiResponse(responseCode = "201", description = "제출 성공. 본문 없음")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, SERVICE_REVIEW_NOT_DUE)
    fun submit(
        jwt: Jwt,
        request: SubmitServiceReviewRequest,
    ): ResponseEntity<Void>
}
