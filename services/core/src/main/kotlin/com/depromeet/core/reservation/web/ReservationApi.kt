package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.ALREADY_RESERVED
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.MEMBER_RESTRICTED
import com.depromeet.core.global.error.ErrorCode.NOT_ENOUGH_TICKETS
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.NOT_ONBOARDED
import com.depromeet.core.global.error.ErrorCode.PROFILE_INCOMPLETE
import com.depromeet.core.global.error.ErrorCode.RESERVATION_LOCKED
import com.depromeet.core.global.error.ErrorCode.ROOM_FULL
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.reservation.domain.ReservationStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [ReservationController]의 API 문서. 명세: 노션 예약 API 명세, 설계: docs/design/reservation.md */
@Tag(name = "예약", description = "회원이 면접방에 면접자나 면접관으로 자리를 잡는다. 남은 면접권은 `GET /api/v1/members/me`의 `ticketBalance`")
interface ReservationApi {
    @Operation(
        summary = "예약",
        description =
            "면접자는 면접권 1장을 바로 쓴다. 면접관은 쓰지 않는다. 시작 1시간 전 정각부터는 예약할 수 없다. " +
                "여러 조건이 겹치면 먼저 나온 오류 하나만 준다: 400 → `NOT_ONBOARDED` → `MEMBER_RESTRICTED` → 404 → " +
                "`RESERVATION_LOCKED` → `ALREADY_RESERVED` → `ROOM_FULL` → `PROFILE_INCOMPLETE`(면접자만) → `NOT_ENOUGH_TICKETS`(면접자만). " +
                "`PROFILE_INCOMPLETE`는 응답에 `requiredOneOf`(등록할 수 있는 서류)를 더한다",
    )
    @ApiResponse(responseCode = "201", description = "예약 성공. `Location`은 `/api/v1/reservations/{id}`이고 본문은 예약 상세")
    @ApiErrorCodes(
        INVALID_REQUEST,
        FORBIDDEN,
        NOT_ONBOARDED,
        MEMBER_RESTRICTED,
        NOT_FOUND,
        RESERVATION_LOCKED,
        ALREADY_RESERVED,
        ROOM_FULL,
        PROFILE_INCOMPLETE,
        NOT_ENOUGH_TICKETS,
    )
    fun create(
        jwt: Jwt,
        request: CreateReservationRequest,
    ): ResponseEntity<ReservationResponse>

    @Operation(
        summary = "내 예약 목록",
        description = "방 시작 시각 순, 같으면 예약 id 순. 페이지는 나누지 않는다. 없으면 `items: []`. 응답에 다른 회원 정보는 없다",
    )
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun list(
        jwt: Jwt,
        @Parameter(description = "`RESERVED`, `CANCELED`, `ATTENDED`, `NO_SHOW` 중 하나로 거른다. 없으면 모든 상태") status: ReservationStatus?,
    ): ReservationListResponse

    @Operation(summary = "내 예약 상세 (면접 출입증)", description = "남의 예약과 없는 예약은 같은 404다")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND)
    fun detail(
        jwt: Jwt,
        reservationId: Long,
    ): ReservationResponse

    @Operation(
        summary = "예약 취소",
        description =
            "면접자 예약을 취소하면 면접권 1장이 돌아온다. 이미 취소된 예약도 204(운영자가 방을 먼저 취소한 경우 포함, 환불은 한 번뿐). " +
                "시작 1시간 전 정각부터는 409 `RESERVATION_LOCKED`. 같은 방을 다시 예약하면 새 예약 ID가 생긴다",
    )
    @ApiResponse(responseCode = "204", description = "취소 성공")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, RESERVATION_LOCKED)
    fun cancel(
        jwt: Jwt,
        reservationId: Long,
    ): ResponseEntity<Void>
}
