package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.RESULT_NOT_READY
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [ResultController]의 API 문서. 명세: 노션 피드백 API 명세, 설계: docs/design/evaluation.md */
@Tag(name = "결과", description = "면접자가 면접이 끝난 뒤 받은 평가를 본다. 면접관은 닉네임 없이 번호로만 보인다")
interface ResultApi {
    @Operation(
        summary = "내 결과 봉투",
        description =
            "예약한 면접자 본인만 부를 수 있다. 남의 예약, 없는 예약, 면접관 예약, 취소된 예약은 모두 같은 404다. " +
                "면접관이 평가표를 낸 즉시 그 평가부터 보인다(정책 EVL-03). 평가표가 하나도 없고 평가 마감(면접 당일 23:59:59 KST) 전이면 409 `RESULT_NOT_READY`다. " +
                "마감이 지나도 평가가 하나도 없으면 200에 빈 `keywords`·`comments`다. `questions`는 항상 빈 배열이다(개발 임시값). `intervieweeCount`·`interviewerCount`는 끝난 방의 취소·노쇼가 아닌 예약 수를 역할별로 센 값이다(MEM-08)",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, RESULT_NOT_READY)
    fun result(
        jwt: Jwt,
        reservationId: Long,
    ): ResultResponse
}
