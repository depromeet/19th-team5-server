package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.RESULT_NOT_READY
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [ResultController]의 API 문서. 설계: docs/design/evaluation.md */
@Tag(name = "결과", description = "면접자가 면접이 끝난 뒤 받은 평가를 본다. 면접관은 닉네임·아바타로 보이고 키워드는 면접관별로 나뉜다")
interface ResultApi {
    @Operation(
        summary = "내 결과 봉투",
        description =
            "예약한 면접자 본인만 부를 수 있다. 남의 예약, 없는 예약, 면접관 예약, 취소된 예약은 모두 같은 404다. " +
                "그 방에서 맡은 면접관(취소·노쇼·탈퇴 제외) 전원이 평가표를 내면 즉시, 아니면 면접 당일 24시(다음 날 00:00 KST)에 열린다(정책 EVL-03). 그 전에는 409 `RESULT_NOT_READY`다. `resultOpenedAt`은 결과가 열린 시각이고, `room.endedAt`·`room.durationMinutes`는 조기 종료를 반영한 실제 면접 종료 시각과 진행 길이다(종료 통지가 없으면 시작 50분 뒤). " +
                "열린 뒤에는 평가표를 낸 면접관만 `interviewers`에 면접관 번호 순으로 담고, 한 명도 없으면 빈 배열이다. `questions`는 항상 빈 배열이다(개발 임시값). `intervieweeCount`·`interviewerCount`는 끝난 방의 취소·노쇼가 아닌 예약 수를 역할별로 센 값이다(MEM-08)",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, RESULT_NOT_READY)
    fun result(
        jwt: Jwt,
        reservationId: Long,
    ): ResultResponse
}
