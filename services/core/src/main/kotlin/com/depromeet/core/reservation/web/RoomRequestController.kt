package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.NewRoomRequest
import com.depromeet.core.reservation.service.RoomRequestService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 회원 개설 요청과 이번 주 남은 횟수. 설계: docs/design/reservation.md */
@RestController
@RequestMapping("/api/v1/room-requests")
class RoomRequestController(
    private val service: RoomRequestService,
    private val authorizationService: AuthorizationService,
) : RoomRequestApi {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateRoomRequestRequest,
    ): CreateRoomRequestResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.ROOM_REQUEST_CREATE, AuthorizationContext(memberId, jwt.memberRoles()))
        val input = NewRoomRequest(request.title!!, request.startsAt!!, request.reason!!)
        return CreateRoomRequestResponse.from(service.submit(memberId, input))
    }

    @GetMapping("/quota")
    override fun quota(
        @AuthenticationPrincipal jwt: Jwt,
    ): RoomRequestQuotaResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.ROOM_REQUEST_CREATE, AuthorizationContext(memberId, jwt.memberRoles()))
        return RoomRequestQuotaResponse.from(service.quota(memberId))
    }
}

/**
 * 운영자 개설 요청 목록·검토 시작.
 * 보안 설정이 `/api/v1/admin` 아래 경로는 `ADMIN`만 통과시킨다. 아래 권한 확인은 같은 규칙을 한 번 더 본다
 */
@RestController
@RequestMapping("/api/v1/admin/room-requests")
class AdminRoomRequestController(
    private val service: RoomRequestService,
    private val authorizationService: AuthorizationService,
) : AdminRoomRequestApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): AdminRoomRequestListResponse {
        val adminId = jwt.memberId()
        authorizationService.check(Permission.ROOM_REQUEST_LIST, AuthorizationContext(adminId, jwt.memberRoles()))
        return AdminRoomRequestListResponse(service.list(adminId).map(AdminRoomRequestResponse::from))
    }

    @PatchMapping("/{requestId}")
    override fun review(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable requestId: Long,
        @Valid @RequestBody request: ReviewRoomRequestRequest,
    ): ReviewRoomRequestResponse {
        val adminId = jwt.memberId()
        authorizationService.check(Permission.ROOM_REQUEST_REVIEW, AuthorizationContext(adminId, jwt.memberRoles()))
        return ReviewRoomRequestResponse.from(service.startReview(adminId, requestId, request.status!!))
    }
}
