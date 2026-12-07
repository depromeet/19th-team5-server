package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.MEMBER_RESTRICTED
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.NOT_ONBOARDED
import com.depromeet.core.global.error.ErrorCode.ROOM_REQUEST_LIMIT_EXCEEDED
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [RoomRequestController]의 API 문서. 명세: 노션 면접방 API 명세, 설계: docs/design/reservation.md */
@Tag(name = "면접방 개설 요청", description = "회원이 면접방 개설을 요청하면 운영자가 검토한 뒤 방을 등록한다. 요청 즉시 예약 가능한 방이 만들어지지는 않는다")
interface RoomRequestApi {
    @Operation(
        summary = "면접방 개설 요청",
        description =
            "주 2회, 한국 시각 월요일 0시에 초기화한다. 성공적으로 접수된 요청만 한도에 포함한다. " +
                "검사 순서는 400 → 409 `NOT_ONBOARDED` → 403 `MEMBER_RESTRICTED` → 409 `ROOM_REQUEST_LIMIT_EXCEEDED`. 직군은 받지 않는다(보내도 무시한다)",
    )
    @ApiResponse(responseCode = "201", description = "접수 성공. 접수 뒤의 한도를 함께 준다")
    @ApiErrorCodes(INVALID_REQUEST, NOT_ONBOARDED, MEMBER_RESTRICTED, ROOM_REQUEST_LIMIT_EXCEEDED, FORBIDDEN)
    fun create(
        jwt: Jwt,
        request: CreateRoomRequestRequest,
    ): CreateRoomRequestResponse

    @Operation(
        summary = "이번 주 남은 개설 요청 횟수",
        description = "온보딩 전·이용 제한 회원도 볼 수 있다. `resetsAt`은 다음 월요일 0시(한국 시각)",
    )
    @ApiErrorCodes(FORBIDDEN)
    fun quota(jwt: Jwt): RoomRequestQuotaResponse
}

/** [AdminRoomRequestController]의 API 문서. `ADMIN` 역할이 아니면 403 */
@Tag(name = "운영자 · 개설 요청", description = "액세스 토큰의 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 FORBIDDEN")
interface AdminRoomRequestApi {
    @Operation(
        summary = "개설 요청 목록",
        description = "오래된 요청부터 준다(`createdAt` 오름차순, 같으면 `id` 순). 페이지는 나누지 않는다. 없으면 `items: []`",
    )
    @ApiErrorCodes(FORBIDDEN)
    fun list(jwt: Jwt): AdminRoomRequestListResponse

    @Operation(
        summary = "요청 검토 시작",
        description =
            "`RECEIVED`를 `IN_REVIEW`로 바꾼다. 이미 `IN_REVIEW`나 `OPENED`면 바꾸지 않고 현재 상태를 돌려준다. " +
                "`status`는 `IN_REVIEW`만 받는다(다른 값은 400). 개설 완료는 방 등록에 `roomRequestId`를 붙여 정한다",
    )
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND)
    fun review(
        jwt: Jwt,
        requestId: Long,
        request: ReviewRoomRequestRequest,
    ): ReviewRoomRequestResponse
}
