package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [QuestionArchiveController]의 API 문서. 설계: docs/design/question.md 「내 질문 보관함」 */
@Tag(name = "면접 준비", description = "면접관이 면접 전에 같은 방 면접자의 서류를 보고 질문을 준비한다")
interface QuestionArchiveApi {
    @Operation(
        summary = "내 질문 보관함 조회",
        description =
            "내가 면접관으로 쓴 질문을 방·면접자별로 묶어 최근 방부터 준다. `months`(1~12, 기본 3)개월 안에 시작한 방만 보이고, " +
                "아직 열리지 않은 방에서 미리 쓴 질문도 포함한다. 취소된 방, 내가 취소한 예약, 취소하거나 탈퇴한 면접자의 질문은 빠진다. " +
                "면접자는 닉네임 대신 방 안의 순서로 `면접자 A`, `면접자 B`처럼 부른다",
    )
    @ApiErrorCodes(INVALID_REQUEST)
    fun archive(
        jwt: Jwt,
        months: Int,
    ): QuestionArchiveResponse
}
