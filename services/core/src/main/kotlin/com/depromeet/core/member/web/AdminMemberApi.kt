package com.depromeet.core.member.web

import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.error.ErrorCode.ADMIN_ACTION_CONFLICT
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.global.web.Page
import com.depromeet.core.member.service.AdminMember
import com.depromeet.core.reservation.service.AdminReservation
import com.depromeet.core.reservation.service.AdminTicketTransaction
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [AdminMemberController]의 API 문서 */
@Tag(
    name = "운영자 · 회원",
    description = "액세스 토큰의 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 FORBIDDEN. 없는 회원과 탈퇴한 회원은 404 NOT_FOUND",
)
interface AdminMemberApi {
    @Operation(summary = "회원 검색", description = "가입 최신순 50명씩. 검색어가 접속 기록에 남지 않도록 본문으로 받는다. 탈퇴한 회원은 나오지 않는다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun search(
        jwt: Jwt,
        request: SearchMembersRequest,
    ): Page<AdminMember>

    @Operation(summary = "회원 상세")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND)
    fun detail(
        jwt: Jwt,
        memberId: Long,
    ): AdminMemberDetailResponse

    @Operation(summary = "회원의 예약 이력", description = "면접 시각 최신순 50건씩. 중도 이탈은 `DROPPED_OUT`으로 준다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND)
    fun reservations(
        jwt: Jwt,
        memberId: Long,
        pageToken: String?,
    ): Page<AdminReservation>

    @Operation(summary = "회원의 면접권 내역", description = "최신순 50건씩. `balance`는 그 줄까지 더한 잔액이다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND)
    fun ticketTransactions(
        jwt: Jwt,
        memberId: Long,
        pageToken: String?,
    ): Page<AdminTicketTransaction>

    @Operation(
        summary = "면접권 지급·회수",
        description =
            "회수하면 잔액이 0보다 작아지는 요청은 409 `ADMIN_ACTION_CONFLICT`. " +
                "이미 처리한 `requestId`를 같은 내용으로 다시 보내면 바꾸지 않고 204, 다른 내용이면 409 (OPS-03)",
    )
    @ApiResponse(responseCode = "204", description = "성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun adjustTickets(
        jwt: Jwt,
        memberId: Long,
        request: AdjustTicketsRequest,
    ): ResponseEntity<Void>

    @Operation(
        summary = "노쇼 경고 1회 취소",
        description = "1회 이하가 되면 이용 제한도 풀린다. 경고가 0회면 409 `ADMIN_ACTION_CONFLICT`. `requestId`는 면접권 지급·회수와 같다 (OPS-04)",
    )
    @ApiResponse(responseCode = "204", description = "성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun cancelWarning(
        jwt: Jwt,
        memberId: Long,
        request: CancelWarningRequest,
    ): ResponseEntity<Void>

    @Operation(summary = "이용 제한 해제", description = "경고도 0회가 된다. 이용 제한 중이 아니면 409 `ADMIN_ACTION_CONFLICT` (OPS-05)")
    @ApiResponse(responseCode = "204", description = "성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun liftRestriction(
        jwt: Jwt,
        memberId: Long,
        request: ReasonRequest,
    ): ResponseEntity<Void>
}
