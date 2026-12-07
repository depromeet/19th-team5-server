package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.InterviewRoomService
import com.depromeet.core.reservation.service.NewRoom
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * 운영자 면접방 등록·취소. 설계: docs/design/reservation.md.
 * 보안 설정이 `/api/v1/admin` 아래 경로는 `ADMIN`만 통과시킨다. 아래 권한 확인은 같은 규칙을 한 번 더 본다
 */
@RestController
@RequestMapping("/api/v1/admin/interview-rooms")
class AdminInterviewRoomController(
    private val service: InterviewRoomService,
    private val authorizationService: AuthorizationService,
) : AdminInterviewRoomApi {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateInterviewRoomRequest,
    ): InterviewRoomResponse {
        val adminId = jwt.memberId()
        authorizationService.check(Permission.ROOM_CREATE, AuthorizationContext(adminId, jwt.memberRoles()))
        val room =
            NewRoom(
                title = request.title!!,
                roomType = request.roomType!!,
                startsAt = request.startsAt!!,
                opensAt = request.opensAt,
                intervieweeSeats = request.intervieweeSeats!!,
                interviewerSeats = request.interviewerSeats!!,
                roomRequestId = request.roomRequestId,
            )
        return InterviewRoomResponse.from(service.create(adminId, room))
    }

    @DeleteMapping("/{roomId}")
    override fun cancel(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): ResponseEntity<Void> {
        val adminId = jwt.memberId()
        authorizationService.check(Permission.ROOM_CANCEL, AuthorizationContext(adminId, jwt.memberRoles()))
        service.cancel(adminId, roomId)
        return ResponseEntity.noContent().build()
    }
}
