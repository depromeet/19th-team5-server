package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.service.InterviewRoomService
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/** 면접방 목록·상세. 설계: docs/design/reservation.md */
@RestController
@RequestMapping("/api/v1/interview-rooms")
class InterviewRoomController(
    private val service: InterviewRoomService,
    private val authorizationService: AuthorizationService,
) : InterviewRoomApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam role: ReservationRole,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate?,
    ): InterviewRoomListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.ROOM_LIST, AuthorizationContext(memberId, jwt.memberRoles()))
        return InterviewRoomListResponse(service.list(memberId, role, date).map(InterviewRoomResponse::from))
    }

    @GetMapping("/{roomId}")
    override fun detail(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): InterviewRoomResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.ROOM_READ, AuthorizationContext(memberId, jwt.memberRoles()))
        return InterviewRoomResponse.from(service.detail(memberId, roomId))
    }
}
