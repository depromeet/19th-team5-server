package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.RESULT_NOT_READY
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [LikeController]의 API 문서. 설계: docs/design/like.md */
@Tag(name = "좋아요", description = "면접자가 결과 봉투에 나온 면접관에게 좋아요를 보내고 거둔다. 같은 요청을 다시 보내도 오류 없이 같은 결과다")
interface LikeApi {
    @Operation(
        summary = "면접관에게 좋아요 보내기",
        description =
            "`reservationId`는 내 면접자 예약, `interviewerId`는 결과 봉투의 `interviewers[].interviewerId`(면접관 예약 ID)다. 이미 보냈으면 아무것도 바꾸지 않는다. " +
                "내 예약이 아니거나, 같은 방의 면접관이 아니거나, 취소·노쇼·탈퇴했거나, 이 면접자에게 평가표를 내지 않은 면접관은 모두 같은 404다. " +
                "결과 봉투가 아직 열리지 않았으면 409 `RESULT_NOT_READY`다",
    )
    @ApiResponse(responseCode = "204", description = "보냈거나 이미 보낸 상태")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, RESULT_NOT_READY)
    fun give(
        jwt: Jwt,
        reservationId: Long,
        interviewerId: Long,
    ): ResponseEntity<Void>

    @Operation(
        summary = "면접관에게 보낸 좋아요 거두기",
        description = "검증은 보내기와 같다. 보내지 않은 좋아요를 거둬도 204다. 거두면 받은 수가 바로 줄고, 다시 보낼 수 있다",
    )
    @ApiResponse(responseCode = "204", description = "거뒀거나 이미 없는 상태")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, RESULT_NOT_READY)
    fun withdraw(
        jwt: Jwt,
        reservationId: Long,
        interviewerId: Long,
    ): ResponseEntity<Void>
}
